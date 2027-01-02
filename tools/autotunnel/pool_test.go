package main

import (
	"context"
	"testing"
	"time"
)

func TestTunnelManagerNodesAndPruning(t *testing.T) {
	m := NewTunnelManager("", "")
	m.pool = []Node{
		{Protocol: "vless", Host: "a.example.com", Port: 443, Country: "DE", LatencyMs: 420},
		{Protocol: "trojan", Host: "b.example.com", Port: 443, Country: "NL", LatencyMs: 850},
	}

	nodes := m.Nodes()
	if len(nodes) != 2 {
		t.Fatalf("expected 2 nodes, got %d", len(nodes))
	}
	if m.SelectNode(context.Background(), -1) || m.SelectNode(context.Background(), 99) {
		t.Fatalf("out-of-bounds SelectNode must return false")
	}

	key := m.pool[1].Key()
	if m.recordNodeFailLocked(key) {
		t.Fatalf("should not prune on 1st failure")
	}
	if m.recordNodeFailLocked(key) {
		t.Fatalf("should not prune on 2nd failure")
	}
	if !m.recordNodeFailLocked(key) {
		t.Fatalf("should prune on 3rd consecutive failure")
	}
	if len(m.pool) != 1 {
		t.Fatalf("expected pool size 1 after prune, got %d", len(m.pool))
	}
}

func TestSortPoolSyncsActiveIndexAndNodesMatch(t *testing.T) {
	m := NewTunnelManager("", "")
	us := Node{Protocol: "vless", Host: "us.example.com", Port: 443, Country: "US", LatencyMs: 900}
	de := Node{Protocol: "vless", Host: "de.example.com", Port: 443, Country: "DE", LatencyMs: 400}
	m.pool = []Node{us, de}
	m.mode = "autopool"
	m.activeNode = &us
	m.poolIdx = 0

	m.sortPoolLocked()
	if m.pool[0].Country != "DE" {
		t.Fatalf("expected EU node DE to rank first, got %s", m.pool[0].Country)
	}
	if m.poolIdx != 1 {
		t.Fatalf("expected poolIdx to re-sync to 1 after sort, got %d", m.poolIdx)
	}
	nodes := m.Nodes()
	if active0, _ := nodes[0]["active"].(bool); active0 {
		t.Fatalf("DE at index 0 must not be marked active")
	}
	if active1, _ := nodes[1]["active"].(bool); !active1 {
		t.Fatalf("US at index 1 must be marked active")
	}
}

func TestInferCountryFromNameAndDNSCache(t *testing.T) {
	if got := InferCountryFromName("🇩🇪 Frankfurt Reality"); got != "DE" {
		t.Fatalf("expected DE, got %q", got)
	}
	if got := InferCountryFromName("Amsterdam-Fast-01"); got != "NL" {
		t.Fatalf("expected NL, got %q", got)
	}
	if got := InferCountryFromName("unknown-node"); got != "" {
		t.Fatalf("expected empty, got %q", got)
	}

	putDNSCache("cached.test.local", []string{"1.2.3.4"})
	ips := resolveCachedIPv4(context.Background(), "cached.test.local")
	if len(ips) != 1 || ips[0] != "1.2.3.4" {
		t.Fatalf("expected cached IP 1.2.3.4, got %v", ips)
	}
}

func TestSmartSpeedUpgradeAndSubURL(t *testing.T) {
	fastEU := Node{Protocol: "vless", Host: "eu.example.com", Port: 443, Country: "NL", LatencyMs: 520}
	if shouldSmartUpgrade(2400, fastEU, "other", 5*time.Second) {
		t.Fatalf("must not upgrade during active traffic")
	}
	if !shouldSmartUpgrade(2400, fastEU, "other", 20*time.Second) {
		t.Fatalf("expected smart upgrade from 2400ms to 520ms during idle pause")
	}
	if !shouldSmartUpgrade(1850, Node{Protocol: "vless", Host: "eu2.example.com", Port: 443, Country: "DE", LatencyMs: 850}, "other", 20*time.Second) {
		t.Fatalf("expected smart upgrade from 1850ms to 850ms during idle pause")
	}
	if shouldSmartUpgrade(1100, fastEU, "other", 20*time.Second) {
		t.Fatalf("must not upgrade when active node is already reasonably fast")
	}
	m := NewTunnelManager("", "")
	m.pool = []Node{fastEU, {Protocol: "vless", Host: "sg.example.com", Port: 443, Country: "SG", LatencyMs: 1200}}
	nodes := m.Nodes()
	if eu, _ := nodes[0]["eu"].(bool); !eu {
		t.Fatalf("expected NL node to have eu=true")
	}
	if eu, _ := nodes[1]["eu"].(bool); eu {
		t.Fatalf("expected SG node to have eu=false")
	}
	if !isSubscriptionURL("https://example.com/sub/vless.txt") {
		t.Fatalf("expected subscription URL to be detected")
	}
	if isSubscriptionURL("https://worker.workers.dev/tunnel") {
		t.Fatalf("worker /tunnel URL must not be treated as subscription")
	}
}

func TestBuildXrayJSONWithMuxKeepAliveAndFragment(t *testing.T) {
	cases := []Node{
		{Protocol: "vless", Host: "1.2.3.4", Port: 443, ID: "11111111-1111-1111-1111-111111111111",
			Security: "reality", Network: "tcp", Flow: "xtls-rprx-vision", SNI: "www.google.com",
			PBK: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", SID: "01020304", Name: "🇩🇪 Germany Reality"},
		{Protocol: "vless", Host: "ws.example.com", Port: 443, ID: "11111111-1111-1111-1111-111111111111",
			Security: "tls", Network: "ws", Path: "/ws", WSHeader: "ws.example.com", SNI: "ws.example.com"},
		{Protocol: "vless", Host: "xhttp.example.com", Port: 443, ID: "11111111-1111-1111-1111-111111111111",
			Security: "tls", Network: "xhttp", Path: "/xhttp", SNI: "xhttp.example.com"},
		{Protocol: "trojan", Host: "tr.example.com", Port: 443, ID: "secretpass",
			Security: "tls", Network: "grpc", Service: "grpcSvc", SNI: "tr.example.com"},
		{Protocol: "trojan", Host: "tr-ws.example.com", Port: 443, ID: "secretpass",
			Security: "tls", Network: "ws", Path: "/tr", SNI: "tr-ws.example.com"},
		{Protocol: "vmess", Host: "vm.example.com", Port: 443, ID: "11111111-1111-1111-1111-111111111111",
			Method: "auto", Security: "tls", Network: "httpupgrade", Path: "/up", SNI: "vm.example.com"},
		{Protocol: "shadowsocks", Host: "ss.example.com", Port: 8388, Method: "aes-256-gcm", ID: "pass123"},
	}
	for _, n := range cases {
		inst, err := buildXrayInstance(n)
		if err != nil {
			t.Fatalf("buildXrayInstance failed for %s/%s/%s: %v", n.Protocol, n.Security, n.Network, err)
		}
		_ = inst.Close()
	}

	if canUseMux(cases[0]) {
		t.Fatalf("Reality+Vision must not enable Mux")
	}
	if !canUseMux(cases[1]) {
		t.Fatalf("VLESS+WS+TLS should enable Mux for weak Wi-Fi")
	}
	if canUseMux(cases[2]) {
		t.Fatalf("XHTTP must not enable Mux")
	}
	if canUseMux(cases[3]) {
		t.Fatalf("gRPC must not enable Mux")
	}
	if !canUseMux(cases[4]) {
		t.Fatalf("Trojan+WS+TLS should enable Mux")
	}
}
