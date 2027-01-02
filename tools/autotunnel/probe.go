package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

type DialFunc func(ctx context.Context, network, addr string) (net.Conn, error)

type ProbeResult struct {
	OK        bool   `json:"ok"`
	GeoBlock  bool   `json:"geoBlock"`
	Country   string `json:"country"`
	IP        string `json:"ip"`
	LatencyMs int    `json:"latencyMs"`
	Error     string `json:"error,omitempty"`
}

// Countries where Google Gemini / Antigravity Cloud Code API is geo-restricted.
var restrictedCountries = map[string]bool{
	"RU": true, "BY": true, "CN": true, "HK": true, "MO": true,
	"IR": true, "KP": true, "SY": true, "CU": true,
}

func tuneTCPConn(c net.Conn) net.Conn {
	if tc, ok := c.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
		_ = tc.SetKeepAlive(true)
		_ = tc.SetKeepAlivePeriod(20 * time.Second)
	}
	return c
}

// directDial prefers cached IPv4 addresses (tcp4) to avoid broken IPv6
// blackholes and UDP DNS stalls on weak Wi-Fi routers, with automatic fallback
// to the standard network dialer.
func directDial(ctx context.Context, network, addr string) (net.Conn, error) {
	d := &net.Dialer{Timeout: 6 * time.Second, KeepAlive: 20 * time.Second}
	host, port, splitErr := net.SplitHostPort(addr)
	if splitErr == nil && net.ParseIP(host) == nil {
		if ips := resolveCachedIPv4(ctx, host); len(ips) > 0 {
			for i := 0; i < len(ips) && i < 2; i++ {
				if conn, err := d.DialContext(ctx, "tcp4", net.JoinHostPort(ips[i], port)); err == nil {
					return tuneTCPConn(conn), nil
				}
			}
		}
	}
	conn, err := d.DialContext(ctx, network, addr)
	if err == nil {
		return tuneTCPConn(conn), nil
	}
	// Last-resort DoH fallback if system DNS failed
	if splitErr == nil && net.ParseIP(host) == nil {
		if ips := resolveDoH(ctx, host); len(ips) > 0 {
			for i := 0; i < len(ips) && i < 2; i++ {
				if c2, err2 := d.DialContext(ctx, "tcp4", net.JoinHostPort(ips[i], port)); err2 == nil {
					return tuneTCPConn(c2), nil
				}
			}
		}
	}
	return nil, err
}

func isGeoBlockedBody(bodyLower string) bool {
	return strings.Contains(bodyLower, "location is not supported") ||
		strings.Contains(bodyLower, "unsupported_location") ||
		strings.Contains(bodyLower, "region_not_supported") ||
		strings.Contains(bodyLower, "not available in your country") ||
		strings.Contains(bodyLower, "not available in your location")
}

// ProbeGoogleAI verifies real end-to-end TLS connectivity to both Google AI
// (generativelanguage.googleapis.com) and Antigravity Cloud Code
// (daily-cloudcode-pa.googleapis.com) IN PARALLEL over a shared transport,
// cutting probe wall-clock time by 2-3x on weak Wi-Fi networks.
func ProbeGoogleAI(ctx context.Context, dialFn DialFunc) ProbeResult {
	t0 := time.Now()
	tr := &http.Transport{
		DialContext:         dialFn,
		MaxIdleConns:        6,
		MaxIdleConnsPerHost: 3,
		TLSHandshakeTimeout: 6 * time.Second,
		TLSClientConfig: &tls.Config{
			MinVersion: tls.VersionTLS12,
		},
	}
	defer tr.CloseIdleConnections()

	client := &http.Client{
		Timeout:   8 * time.Second,
		Transport: tr,
	}

	type checkOut struct {
		ok        bool
		geoBlock  bool
		latencyMs int
		errMsg    string
	}

	var (
		gemRes   checkOut
		ccRes    checkOut
		country  string
		ip       string
		wg       sync.WaitGroup
	)

	wg.Add(3)

	// 1) Gemini API geo check
	go func() {
		defer wg.Done()
		st := time.Now()
		req, err := http.NewRequestWithContext(ctx, http.MethodGet,
			"https://generativelanguage.googleapis.com/v1beta/models?key=probe", nil)
		if err != nil {
			gemRes = checkOut{errMsg: err.Error()}
			return
		}
		resp, err := client.Do(req)
		if err != nil {
			gemRes = checkOut{latencyMs: int(time.Since(st).Milliseconds()), errMsg: err.Error()}
			return
		}
		bodyBytes, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
		_ = resp.Body.Close()
		ms := int(time.Since(st).Milliseconds())
		bodyLower := strings.ToLower(string(bodyBytes))
		if isGeoBlockedBody(bodyLower) {
			gemRes = checkOut{geoBlock: true, latencyMs: ms, errMsg: "User location is not supported"}
			return
		}
		isGoogleKeyCheck := strings.Contains(bodyLower, "api_key_invalid") ||
			strings.Contains(bodyLower, "api key not valid") ||
			strings.Contains(bodyLower, "invalid_argument")
		if !isGoogleKeyCheck {
			gemRes = checkOut{latencyMs: ms, errMsg: fmt.Sprintf("unexpected HTTP %d", resp.StatusCode)}
			return
		}
		gemRes = checkOut{ok: true, latencyMs: ms}
	}()

	// 2) Cloud Code endpoint check
	go func() {
		defer wg.Done()
		st := time.Now()
		ccReq, err := http.NewRequestWithContext(ctx, http.MethodPost,
			"https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
			bytes.NewReader([]byte("{}")))
		if err != nil {
			ccRes = checkOut{errMsg: err.Error()}
			return
		}
		ccReq.Header.Set("Content-Type", "application/json")
		ccResp, err := client.Do(ccReq)
		if err != nil {
			ccRes = checkOut{latencyMs: int(time.Since(st).Milliseconds()), errMsg: "cloudcode unreachable: " + err.Error()}
			return
		}
		ccBodyBytes, _ := io.ReadAll(io.LimitReader(ccResp.Body, 8192))
		_ = ccResp.Body.Close()
		ms := int(time.Since(st).Milliseconds())
		ccLower := strings.ToLower(string(ccBodyBytes))
		if isGeoBlockedBody(ccLower) {
			ccRes = checkOut{geoBlock: true, latencyMs: ms, errMsg: "Cloud Code geo blocked"}
			return
		}
		isCloudCodeAuthGate := ccResp.StatusCode == http.StatusUnauthorized ||
			strings.Contains(ccLower, "unauthenticated") ||
			strings.Contains(ccLower, "credentials_missing") ||
			strings.Contains(ccLower, "cloudcode-pa.googleapis.com")
		if !isCloudCodeAuthGate {
			ccRes = checkOut{latencyMs: ms, errMsg: fmt.Sprintf("cloudcode unexpected HTTP %d", ccResp.StatusCode)}
			return
		}
		ccRes = checkOut{ok: true, latencyMs: ms}
	}()

	// 3) Parallel best-effort egress country/IP check
	go func() {
		defer wg.Done()
		country, ip = probeTrace(ctx, dialFn)
	}()

	wg.Wait()

	latency := gemRes.latencyMs
	if ccRes.latencyMs > 0 && (latency == 0 || ccRes.latencyMs < latency) {
		latency = ccRes.latencyMs
	}
	if latency == 0 {
		latency = int(time.Since(t0).Milliseconds())
	}

	if gemRes.geoBlock {
		return ProbeResult{OK: false, GeoBlock: true, Country: country, IP: ip, LatencyMs: latency, Error: gemRes.errMsg}
	}
	if ccRes.geoBlock {
		return ProbeResult{OK: false, GeoBlock: true, Country: country, IP: ip, LatencyMs: latency, Error: ccRes.errMsg}
	}
	if !gemRes.ok {
		return ProbeResult{OK: false, Country: country, IP: ip, LatencyMs: latency, Error: gemRes.errMsg}
	}
	if !ccRes.ok {
		return ProbeResult{OK: false, Country: country, IP: ip, LatencyMs: latency, Error: ccRes.errMsg}
	}
	if country != "" && restrictedCountries[country] {
		return ProbeResult{
			OK:        false,
			GeoBlock:  true,
			Country:   country,
			IP:        ip,
			LatencyMs: latency,
			Error:     "restricted country: " + country,
		}
	}
	return ProbeResult{
		OK:        true,
		Country:   country,
		IP:        ip,
		LatencyMs: latency,
	}
}

// ProbeFastKeepAlive performs a single lightweight TLS health check against
// Cloud Code (daily-cloudcode-pa.googleapis.com). Designed for the background
// watchdog and warm-standby verification on weak Wi-Fi so a single packet drop
// does not cause a 3-handshake cascade timeout.
func ProbeFastKeepAlive(ctx context.Context, dialFn DialFunc) ProbeResult {
	t0 := time.Now()
	tr := &http.Transport{
		DialContext:         dialFn,
		TLSHandshakeTimeout: 7 * time.Second,
		TLSClientConfig:     &tls.Config{MinVersion: tls.VersionTLS12},
		DisableKeepAlives:   true,
	}
	defer tr.CloseIdleConnections()
	client := &http.Client{
		Timeout:   9 * time.Second,
		Transport: tr,
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost,
		"https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
		bytes.NewReader([]byte("{}")))
	if err != nil {
		return ProbeResult{Error: err.Error()}
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := client.Do(req)
	if err != nil {
		return ProbeResult{LatencyMs: int(time.Since(t0).Milliseconds()), Error: "keepalive failed: " + err.Error()}
	}
	bodyBytes, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
	_ = resp.Body.Close()
	ms := int(time.Since(t0).Milliseconds())
	low := strings.ToLower(string(bodyBytes))
	if isGeoBlockedBody(low) {
		return ProbeResult{OK: false, GeoBlock: true, LatencyMs: ms, Error: "Cloud Code geo blocked"}
	}
	ok := resp.StatusCode == http.StatusUnauthorized ||
		strings.Contains(low, "unauthenticated") ||
		strings.Contains(low, "credentials_missing") ||
		strings.Contains(low, "cloudcode-pa.googleapis.com")
	if !ok {
		return ProbeResult{OK: false, LatencyMs: ms, Error: fmt.Sprintf("unexpected HTTP %d", resp.StatusCode)}
	}
	return ProbeResult{OK: true, LatencyMs: ms}
}

func probeTrace(ctx context.Context, dialFn DialFunc) (country, ip string) {
	tctx, cancel := context.WithTimeout(ctx, 4500*time.Millisecond)
	defer cancel()
	tr := &http.Transport{
		DialContext:       dialFn,
		TLSClientConfig:   &tls.Config{MinVersion: tls.VersionTLS12},
		DisableKeepAlives: true,
	}
	defer tr.CloseIdleConnections()
	client := &http.Client{
		Timeout:   4 * time.Second,
		Transport: tr,
	}
	for _, traceURL := range []string{
		"https://1.1.1.1/cdn-cgi/trace",
		"https://www.cloudflare.com/cdn-cgi/trace",
	} {
		req, err := http.NewRequestWithContext(tctx, http.MethodGet, traceURL, nil)
		if err != nil {
			continue
		}
		resp, err := client.Do(req)
		if err != nil {
			continue
		}
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		_ = resp.Body.Close()
		for _, line := range strings.Split(string(b), "\n") {
			if strings.HasPrefix(line, "loc=") {
				country = strings.TrimSpace(strings.TrimPrefix(line, "loc="))
			} else if strings.HasPrefix(line, "ip=") {
				ip = strings.TrimSpace(strings.TrimPrefix(line, "ip="))
			}
		}
		if country != "" {
			return strings.ToUpper(country), ip
		}
	}
	req, err := http.NewRequestWithContext(tctx, http.MethodGet, "https://ipinfo.io/country", nil)
	if err == nil {
		if resp, err := client.Do(req); err == nil {
			b, _ := io.ReadAll(io.LimitReader(resp.Body, 64))
			_ = resp.Body.Close()
			c := strings.TrimSpace(string(b))
			if len(c) == 2 {
				country = strings.ToUpper(c)
			}
		}
	}
	return country, ip
}

// ProbeGitHub checks connectivity to api.github.com through dialFn.
func ProbeGitHub(ctx context.Context, dialFn DialFunc) (bool, int, string) {
	t0 := time.Now()
	tr := &http.Transport{
		DialContext:       dialFn,
		TLSClientConfig:   &tls.Config{MinVersion: tls.VersionTLS12},
		DisableKeepAlives: true,
	}
	defer tr.CloseIdleConnections()
	client := &http.Client{
		Timeout:   6 * time.Second,
		Transport: tr,
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "https://api.github.com/zen", nil)
	if err != nil {
		return false, 0, err.Error()
	}
	resp, err := client.Do(req)
	if err != nil {
		return false, int(time.Since(t0).Milliseconds()), err.Error()
	}
	_ = resp.Body.Close()
	return resp.StatusCode >= 200 && resp.StatusCode < 500, int(time.Since(t0).Milliseconds()), ""
}
