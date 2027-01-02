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

const (
	dnsFreshTTL = 5 * time.Minute
	dnsStaleTTL = 30 * time.Minute
)

var (
	dnsMu      sync.RWMutex
	dnsServers []string
	dnsRR      atomic.Uint64

	dnsCacheMu      sync.RWMutex
	dnsCache        = map[string]dnsCacheEntry{}
	dnsRefreshingMu sync.Mutex
	dnsRefreshing   = map[string]bool{}

	dohClient = &http.Client{
		Timeout: 3 * time.Second,
		Transport: &http.Transport{
			TLSClientConfig:     &tls.Config{MinVersion: tls.VersionTLS12},
			MaxIdleConns:        8,
			MaxIdleConnsPerHost: 4,
			IdleConnTimeout:     60 * time.Second,
		},
	}
)

type dnsCacheEntry struct {
	ips        []string
	freshUntil time.Time
	staleUntil time.Time
}

// initAndroidDNS configures net.DefaultResolver to use clean public DNS servers
// plus $HOME/etc/resolv.conf (written by CoreService), rotating across servers
// on each dial so Go's resolver never gets stuck on a single unreachable UDP
// nameserver on weak Wi-Fi.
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
			proto := "udp4"
			if strings.HasPrefix(network, "tcp") {
				proto = "tcp4"
			}
			if ip := net.ParseIP(srv); ip != nil && ip.To4() == nil {
				if strings.HasPrefix(network, "tcp") {
					proto = "tcp"
				} else {
					proto = "udp"
				}
			}
			d := &net.Dialer{Timeout: 1800 * time.Millisecond}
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
	// Clean fast public IPv4 resolvers first, then system DNS from resolv.conf.
	for _, pub := range []string{"1.1.1.1", "8.8.8.8", "9.9.9.9", "94.140.14.14", "1.0.0.1"} {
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

func putDNSCache(host string, ips []string) {
	if host == "" || len(ips) == 0 {
		return
	}
	key := strings.ToLower(strings.TrimSpace(host))
	cp := append([]string(nil), ips...)
	now := time.Now()
	dnsCacheMu.Lock()
	dnsCache[key] = dnsCacheEntry{
		ips:        cp,
		freshUntil: now.Add(dnsFreshTTL),
		staleUntil: now.Add(dnsStaleTTL),
	}
	dnsCacheMu.Unlock()
}

// resolveCachedIPv4 resolves host to IPv4 addresses with an in-memory
// stale-while-revalidate cache and parallel UDP DNS race + DoH fallback.
// On weak/lossy Wi-Fi this eliminates multi-second UDP DNS packet-loss stalls.
func resolveCachedIPv4(ctx context.Context, host string) []string {
	host = strings.TrimSpace(strings.Trim(host, "[]"))
	if host == "" {
		return nil
	}
	if ip := net.ParseIP(host); ip != nil {
		return []string{host}
	}
	key := strings.ToLower(host)
	now := time.Now()

	dnsCacheMu.RLock()
	ent, ok := dnsCache[key]
	dnsCacheMu.RUnlock()
	if ok && len(ent.ips) > 0 {
		if now.Before(ent.freshUntil) {
			return ent.ips
		}
		if now.Before(ent.staleUntil) {
			// Return stale entry immediately (0ms latency) and refresh in background.
			triggerAsyncDNSRefresh(key)
			return ent.ips
		}
	}

	ips := lookupIPv4Race(ctx, key)
	if len(ips) > 0 {
		putDNSCache(key, ips)
		return ips
	}
	// If lookup failed but we still have an expired cached IP, prefer it over failing.
	if ok && len(ent.ips) > 0 {
		return ent.ips
	}
	return nil
}

func triggerAsyncDNSRefresh(host string) {
	dnsRefreshingMu.Lock()
	if dnsRefreshing[host] {
		dnsRefreshingMu.Unlock()
		return
	}
	dnsRefreshing[host] = true
	dnsRefreshingMu.Unlock()

	go func() {
		defer func() {
			dnsRefreshingMu.Lock()
			delete(dnsRefreshing, host)
			dnsRefreshingMu.Unlock()
		}()
		rctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
		defer cancel()
		if ips := lookupIPv4Race(rctx, host); len(ips) > 0 {
			putDNSCache(host, ips)
		}
	}()
}

// lookupIPv4Race queries two distinct DNS servers in parallel over UDP to
// survive packet loss on weak Wi-Fi, falling back to parallel DoH on failure.
func lookupIPv4Race(ctx context.Context, host string) []string {
	servers := getDNSServers()
	var targets []string
	for _, s := range servers {
		if ip := net.ParseIP(s); ip != nil && ip.To4() != nil {
			targets = append(targets, s)
			if len(targets) >= 2 {
				break
			}
		}
	}
	if len(targets) == 0 {
		targets = []string{"1.1.1.1", "8.8.8.8"}
	}

	rctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()

	ch := make(chan []string, len(targets))
	var wg sync.WaitGroup
	for _, srv := range targets {
		wg.Add(1)
		go func(dnsSrv string) {
			defer wg.Done()
			res := &net.Resolver{
				PreferGo: true,
				Dial: func(dctx context.Context, network, address string) (net.Conn, error) {
					d := &net.Dialer{Timeout: 1500 * time.Millisecond}
					return d.DialContext(dctx, "udp4", net.JoinHostPort(dnsSrv, "53"))
				},
			}
			addrs, err := res.LookupIP(rctx, "ip4", host)
			if err != nil || len(addrs) == 0 {
				return
			}
			var ips []string
			for _, a := range addrs {
				if v4 := a.To4(); v4 != nil {
					ips = append(ips, v4.String())
				}
			}
			if len(ips) > 0 {
				select {
				case ch <- ips:
				default:
				}
			}
		}(srv)
	}
	go func() {
		wg.Wait()
		close(ch)
	}()

	if ips, ok := <-ch; ok && len(ips) > 0 {
		cancel()
		return ips
	}
	return resolveDoH(ctx, host)
}

// resolveDoH resolves host A-records by racing Cloudflare and Google DoH
// endpoints concurrently as a fallback when ISP UDP:53 is lossy or poisoned.
func resolveDoH(ctx context.Context, host string) []string {
	if net.ParseIP(host) != nil {
		return []string{host}
	}
	key := strings.ToLower(strings.TrimSpace(host))
	dnsCacheMu.RLock()
	if ent, ok := dnsCache[key]; ok && len(ent.ips) > 0 && time.Now().Before(ent.freshUntil) {
		dnsCacheMu.RUnlock()
		return ent.ips
	}
	dnsCacheMu.RUnlock()

	endpoints := []string{
		"https://1.1.1.1/dns-query?name=" + key + "&type=A",
		"https://dns.google/resolve?name=" + key + "&type=A",
	}
	dctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()

	ch := make(chan []string, len(endpoints))
	var wg sync.WaitGroup
	for _, u := range endpoints {
		wg.Add(1)
		go func(endpoint string) {
			defer wg.Done()
			req, err := http.NewRequestWithContext(dctx, http.MethodGet, endpoint, nil)
			if err != nil {
				return
			}
			req.Header.Set("Accept", "application/dns-json")
			resp, err := dohClient.Do(req)
			if err != nil {
				return
			}
			b, _ := io.ReadAll(io.LimitReader(resp.Body, 16384))
			_ = resp.Body.Close()
			var parsed struct {
				Answer []struct {
					Type int    `json:"type"`
					Data string `json:"data"`
				} `json:"Answer"`
			}
			if json.Unmarshal(b, &parsed) != nil {
				return
			}
			var ips []string
			for _, a := range parsed.Answer {
				if a.Type == 1 && net.ParseIP(a.Data) != nil {
					ips = append(ips, a.Data)
				}
			}
			if len(ips) > 0 {
				select {
				case ch <- ips:
				default:
				}
			}
		}(u)
	}
	go func() {
		wg.Wait()
		close(ch)
	}()

	if ips, ok := <-ch; ok && len(ips) > 0 {
		cancel()
		putDNSCache(key, ips)
		return ips
	}
	return nil
}
