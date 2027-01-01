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

func directDial(ctx context.Context, network, addr string) (net.Conn, error) {
	d := &net.Dialer{Timeout: 5 * time.Second, KeepAlive: 30 * time.Second}
	conn, err := d.DialContext(ctx, network, addr)
	if err == nil {
		return conn, nil
	}
	// DoH fallback if system/UDP DNS failed or timed out
	host, port, splitErr := net.SplitHostPort(addr)
	if splitErr == nil && net.ParseIP(host) == nil {
		if ips := resolveDoH(ctx, host); len(ips) > 0 {
			for _, ip := range ips {
				if c2, err2 := d.DialContext(ctx, network, net.JoinHostPort(ip, port)); err2 == nil {
					return c2, nil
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
// (daily-cloudcode-pa.googleapis.com) with strict TLS verification, confirming
// the egress IP is NOT geo-restricted.
func ProbeGoogleAI(ctx context.Context, dialFn DialFunc) ProbeResult {
	t0 := time.Now()
	client := &http.Client{
		Timeout: 6 * time.Second,
		Transport: &http.Transport{
			DialContext: dialFn,
			TLSClientConfig: &tls.Config{
				MinVersion: tls.VersionTLS12,
			},
			DisableKeepAlives: true,
		},
	}

	// 1) Gemini API geo check: supported region answers HTTP 400 API_KEY_INVALID;
	// restricted region answers HTTP 400 "User location is not supported".
	req, err := http.NewRequestWithContext(ctx, http.MethodGet,
		"https://generativelanguage.googleapis.com/v1beta/models?key=probe", nil)
	if err != nil {
		return ProbeResult{Error: err.Error()}
	}
	resp, err := client.Do(req)
	if err != nil {
		return ProbeResult{Error: err.Error()}
	}
	bodyBytes, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
	_ = resp.Body.Close()
	latency := int(time.Since(t0).Milliseconds())
	bodyLower := strings.ToLower(string(bodyBytes))

	if isGeoBlockedBody(bodyLower) {
		return ProbeResult{
			OK:        false,
			GeoBlock:  true,
			LatencyMs: latency,
			Error:     "User location is not supported",
		}
	}

	isGoogleKeyCheck := strings.Contains(bodyLower, "api_key_invalid") ||
		strings.Contains(bodyLower, "api key not valid") ||
		strings.Contains(bodyLower, "invalid_argument")
	if !isGoogleKeyCheck {
		return ProbeResult{
			OK:        false,
			LatencyMs: latency,
			Error:     fmt.Sprintf("unexpected HTTP %d", resp.StatusCode),
		}
	}

	// 2) Cloud Code endpoint check: verifies daily-cloudcode-pa.googleapis.com
	// reaches Google's JSON auth gate (401 UNAUTHENTICATED / CREDENTIALS_MISSING)
	// rather than being geo-blocked or intercepted.
	ccReq, err := http.NewRequestWithContext(ctx, http.MethodPost,
		"https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
		bytes.NewReader([]byte("{}")))
	if err != nil {
		return ProbeResult{Error: err.Error()}
	}
	ccReq.Header.Set("Content-Type", "application/json")
	ccResp, err := client.Do(ccReq)
	if err != nil {
		return ProbeResult{
			OK:        false,
			LatencyMs: int(time.Since(t0).Milliseconds()),
			Error:     "cloudcode unreachable: " + err.Error(),
		}
	}
	ccBodyBytes, _ := io.ReadAll(io.LimitReader(ccResp.Body, 8192))
	_ = ccResp.Body.Close()
	ccLower := strings.ToLower(string(ccBodyBytes))
	if isGeoBlockedBody(ccLower) {
		return ProbeResult{
			OK:        false,
			GeoBlock:  true,
			LatencyMs: int(time.Since(t0).Milliseconds()),
			Error:     "Cloud Code geo blocked",
		}
	}
	isCloudCodeAuthGate := ccResp.StatusCode == http.StatusUnauthorized ||
		strings.Contains(ccLower, "unauthenticated") ||
		strings.Contains(ccLower, "credentials_missing") ||
		strings.Contains(ccLower, "cloudcode-pa.googleapis.com")
	if !isCloudCodeAuthGate {
		return ProbeResult{
			OK:        false,
			LatencyMs: int(time.Since(t0).Milliseconds()),
			Error:     fmt.Sprintf("cloudcode unexpected HTTP %d", ccResp.StatusCode),
		}
	}

	// 3) Best-effort country/IP check via Cloudflare trace / ipinfo.
	country, ip := probeTrace(ctx, dialFn)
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

func probeTrace(ctx context.Context, dialFn DialFunc) (country, ip string) {
	tctx, cancel := context.WithTimeout(ctx, 3500*time.Millisecond)
	defer cancel()
	client := &http.Client{
		Timeout: 3 * time.Second,
		Transport: &http.Transport{
			DialContext:       dialFn,
			TLSClientConfig:   &tls.Config{MinVersion: tls.VersionTLS12},
			DisableKeepAlives: true,
		},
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
			return country, ip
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
	client := &http.Client{
		Timeout: 5 * time.Second,
		Transport: &http.Transport{
			DialContext:       dialFn,
			TLSClientConfig:   &tls.Config{MinVersion: tls.VersionTLS12},
			DisableKeepAlives: true,
		},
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
