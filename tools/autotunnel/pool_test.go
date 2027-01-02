package main

import (
	"context"
	"testing"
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
