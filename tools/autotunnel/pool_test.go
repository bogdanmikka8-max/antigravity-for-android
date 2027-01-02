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

func TestEURegionPrioritySorting(t *testing.T) {
	m := NewTunnelManager("", "")
	m.pool = []Node{
		{Protocol: "vless", Host: "us.example.com", Port: 443, Country: "US", LatencyMs: 550},
		{Protocol: "vless", Host: "de.example.com", Port: 443, Country: "DE", LatencyMs: 650},
		{Protocol: "trojan", Host: "sg.example.com", Port: 443, Country: "SG", LatencyMs: 900},
	}
	m.sortPoolLocked()
	if m.pool[0].Country != "DE" {
		t.Fatalf("expected EU node DE to rank first, got %s", m.pool[0].Country)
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
