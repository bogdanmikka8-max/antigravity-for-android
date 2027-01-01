package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var (
	dnsMu      sync.RWMutex
	dnsServers []string
	dnsRR      atomic.Uint64
)

// initAndroidDNS configures net.DefaultResolver to use DNS servers from
// $HOME/etc/resolv.conf (written by CoreService) plus clean public fallbacks,
// rotating across servers on each dial so Go's resolver never gets stuck on a
// single unreachable/poisoned UDP nameserver.
func initAndroidDNS() {
	refreshAndroidDNS()
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			servers := getDNSServers()
			if len(servers) == 0 {
				servers = []string{"1.1.1.1", "8.8.8.8", "9.9.9.9"}
			}
			idx := int(dnsRR.Add(1)-1) % len(servers)
			srv := servers[idx]
			proto := "udp"
			if strings.HasPrefix(network, "tcp") {
				proto = "tcp"
			}
			d := &net.Dialer{Timeout: 2500 * time.Millisecond}
			return d.DialContext(ctx, proto, net.JoinHostPort(srv, "53"))
		},
	}
}

func refreshAndroidDNS() {
	var found []string
	seen := map[string]bool{}
	add := func(ip string) {
		ip = strings.TrimSpace(ip)
		if ip == "" || seen[ip] || ip == "127.0.0.1" || ip == "::1" {
			return
		}
		if net.ParseIP(ip) == nil {
			return
		}
		seen[ip] = true
		found = append(found, ip)
	}
	// Put clean public DNS first, then system DNS from resolv.conf as fallback.
	for _, pub := range []string{"1.1.1.1", "8.8.8.8", "9.9.9.9", "94.140.14.14"} {
		add(pub)
	}
	home := os.Getenv("HOME")
	candidates := []string{
		filepath.Join(home, "etc", "resolv.conf"),
		"/etc/resolv.conf",
	}
	for _, p := range candidates {
		f, err := os.Open(p)
		if err != nil {
			continue
		}
		sc := bufio.NewScanner(f)
		for sc.Scan() {
			line := strings.TrimSpace(sc.Text())
			if strings.HasPrefix(line, "nameserver") {
				fields := strings.Fields(line)
				if len(fields) >= 2 {
					add(fields[1])
				}
			}
		}
		_ = f.Close()
		break
	}
	dnsMu.Lock()
	dnsServers = found
	dnsMu.Unlock()
}

func getDNSServers() []string {
	dnsMu.RLock()
	defer dnsMu.RUnlock()
	if len(dnsServers) == 0 {
		return []string{"1.1.1.1", "8.8.8.8", "9.9.9.9"}
	}
	out := make([]string, len(dnsServers))
	copy(out, dnsServers)
	return out
}

var (
	dohMu    sync.RWMutex
	dohCache = map[string]dohEntry{}
)

type dohEntry struct {
	ips     []string
	expires time.Time
}

// resolveDoH resolves host A-records via HTTPS DoH (1.1.1.1 / dns.google) as a
// fallback when ISP UDP:53 is poisoned or blocked.
func resolveDoH(ctx context.Context, host string) []string {
	if net.ParseIP(host) != nil {
		return []string{host}
	}
	dohMu.RLock()
	if ent, ok := dohCache[host]; ok && time.Now().Before(ent.expires) {
		dohMu.RUnlock()
		return ent.ips
	}
	dohMu.RUnlock()

	client := &http.Client{
		Timeout: 3 * time.Second,
		Transport: &http.Transport{
			TLSClientConfig:   &tls.Config{MinVersion: tls.VersionTLS12},
			DisableKeepAlives: true,
		},
	}
	endpoints := []string{
		"https://1.1.1.1/dns-query?name=" + host + "&type=A",
		"https://dns.google/resolve?name=" + host + "&type=A",
	}
	var ips []string
	for _, u := range endpoints {
		tctx, cancel := context.WithTimeout(ctx, 3*time.Second)
		req, err := http.NewRequestWithContext(tctx, http.MethodGet, u, nil)
		if err != nil {
			cancel()
			continue
		}
		req.Header.Set("Accept", "application/dns-json")
		resp, err := client.Do(req)
		cancel()
		if err != nil {
			continue
		}
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 16384))
		_ = resp.Body.Close()
		var parsed struct {
			Answer []struct {
				Type int    `json:"type"`
				Data string `json:"data"`
			} `json:"Answer"`
		}
		if json.Unmarshal(b, &parsed) == nil {
			for _, a := range parsed.Answer {
				if a.Type == 1 && net.ParseIP(a.Data) != nil {
					ips = append(ips, a.Data)
				}
			}
		}
		if len(ips) > 0 {
			break
		}
	}
	if len(ips) > 0 {
		dohMu.Lock()
		dohCache[host] = dohEntry{ips: ips, expires: time.Now().Add(3 * time.Minute)}
		dohMu.Unlock()
	}
	return ips
}
