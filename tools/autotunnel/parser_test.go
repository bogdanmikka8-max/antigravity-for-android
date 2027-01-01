package main

import (
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"
)

func TestParseVLESSReality(t *testing.T) {
	uri := "vless://11111111-2222-3333-4444-555555555555@example.com:443?encryption=none&security=reality&sni=dl.google.com&fp=chrome&pbk=TESTKEY123&sid=abcd&type=tcp&flow=xtls-rprx-vision#DE-Germany"
	n, err := ParseNodeURI(uri)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if n.Protocol != "vless" || n.Security != "reality" || n.Port != 443 || n.SNI != "dl.google.com" {
		t.Fatalf("unexpected node: %+v", n)
	}
	if n.Score() <= 60 {
		t.Fatalf("expected high score for DE VLESS+Reality, got %d", n.Score())
	}
	cfg, err := BuildXrayJSON(n)
	if err != nil {
		t.Fatalf("BuildXrayJSON failed: %v", err)
	}
	if !strings.Contains(string(cfg), `"realitySettings"`) || !strings.Contains(string(cfg), `"TESTKEY123"`) {
		t.Fatalf("unexpected xray config: %s", string(cfg))
	}
}

func TestParseTrojanAndSS(t *testing.T) {
	tr := "trojan://secret@node.example.org:443?security=tls&sni=node.example.org&type=ws&path=%2Fws#NL-Node"
	n1, err := ParseNodeURI(tr)
	if err != nil || n1.Protocol != "trojan" || n1.Network != "ws" {
		t.Fatalf("trojan parse failed: %+v, err=%v", n1, err)
	}
	enc := base64.StdEncoding.EncodeToString([]byte("aes-256-gcm:mypassword"))
	ss := "ss://" + enc + "@ss.example.net:8388#FI-Node"
	n2, err := ParseNodeURI(ss)
	if err != nil || n2.Protocol != "shadowsocks" || n2.Method != "aes-256-gcm" || n2.Port != 8388 {
		t.Fatalf("ss parse failed: %+v, err=%v", n2, err)
	}
}

func TestParseVMessAndRejectLocal(t *testing.T) {
	payload, _ := json.Marshal(map[string]any{
		"ps": "US-Test", "add": "us.example.com", "port": 443,
		"id": "11111111-2222-3333-4444-555555555555", "net": "ws", "tls": "tls", "path": "/v",
	})
	vm := "vmess://" + base64.StdEncoding.EncodeToString(payload)
	n, err := ParseNodeURI(vm)
	if err != nil || n.Protocol != "vmess" || n.Security != "tls" {
		t.Fatalf("vmess parse failed: %+v, err=%v", n, err)
	}
	if _, err := ParseNodeURI("vless://1111@127.0.0.1:443?security=tls"); err == nil {
		t.Fatalf("expected loopback host to be rejected")
	}
}

func TestParseRelayURL(t *testing.T) {
	rc, err := ParseRelayURL("https://relay.example.com/?token=abc123")
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if rc.Endpoint != "wss://relay.example.com/tunnel" || rc.Token != "abc123" {
		t.Fatalf("unexpected relay client: %+v", rc)
	}
}
