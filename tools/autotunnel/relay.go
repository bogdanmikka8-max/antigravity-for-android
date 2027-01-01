package main

import (
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

// RelayClient dials target TCP destinations through a project-owned
// WebSocket-over-HTTPS relay (Cloudflare Worker with cloudflare:sockets
// or self-hosted Go ag-relay). The relay is a blind TCP bridge: TLS to
// Google remains end-to-end encrypted.
type RelayClient struct {
	Endpoint string // e.g. wss://relay.example.com/tunnel
	Token    string // optional X-Relay-Token
}

func ParseRelayURL(raw string) (*RelayClient, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return nil, fmt.Errorf("empty relay url")
	}
	if strings.HasPrefix(raw, "https://") {
		raw = "wss://" + strings.TrimPrefix(raw, "https://")
	} else if strings.HasPrefix(raw, "http://") {
		raw = "ws://" + strings.TrimPrefix(raw, "http://")
	}
	u, err := url.Parse(raw)
	if err != nil {
		return nil, err
	}
	if u.Scheme != "wss" && u.Scheme != "ws" {
		return nil, fmt.Errorf("relay requires wss:// or https://")
	}
	token := u.Query().Get("token")
	if token != "" {
		q := u.Query()
		q.Del("token")
		u.RawQuery = q.Encode()
	}
	if u.Path == "" || u.Path == "/" {
		u.Path = "/tunnel"
	}
	return &RelayClient{Endpoint: u.String(), Token: token}, nil
}

func (r *RelayClient) Dial(ctx context.Context, network, addr string) (net.Conn, error) {
	u, err := url.Parse(r.Endpoint)
	if err != nil {
		return nil, err
	}
	q := u.Query()
	q.Set("target", addr)
	u.RawQuery = q.Encode()

	hdr := http.Header{}
	if r.Token != "" {
		hdr.Set("X-Relay-Token", r.Token)
	}
	dialer := websocket.Dialer{
		HandshakeTimeout: 8 * time.Second,
		NetDialContext:   directDial,
		TLSClientConfig:  &tls.Config{MinVersion: tls.VersionTLS12},
	}
	ws, _, err := dialer.DialContext(ctx, u.String(), hdr)
	if err != nil {
		return nil, err
	}
	return &wsNetConn{ws: ws}, nil
}

// wsNetConn adapts a binary gorilla/websocket.Conn to net.Conn.
type wsNetConn struct {
	ws  *websocket.Conn
	rmu sync.Mutex
	wmu sync.Mutex
	r   io.Reader
}

func (c *wsNetConn) Read(p []byte) (int, error) {
	c.rmu.Lock()
	defer c.rmu.Unlock()
	for {
		if c.r == nil {
			mt, r, err := c.ws.NextReader()
			if err != nil {
				return 0, err
			}
			if mt != websocket.BinaryMessage && mt != websocket.TextMessage {
				continue
			}
			c.r = r
		}
		n, err := c.r.Read(p)
		if err == io.EOF {
			c.r = nil
			if n > 0 {
				return n, nil
			}
			continue
		}
		return n, err
	}
}

func (c *wsNetConn) Write(p []byte) (int, error) {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if err := c.ws.WriteMessage(websocket.BinaryMessage, p); err != nil {
		return 0, err
	}
	return len(p), nil
}

func (c *wsNetConn) Close() error                       { return c.ws.Close() }
func (c *wsNetConn) LocalAddr() net.Addr                { return c.ws.LocalAddr() }
func (c *wsNetConn) RemoteAddr() net.Addr               { return c.ws.RemoteAddr() }
func (c *wsNetConn) SetDeadline(t time.Time) error      { _ = c.ws.SetReadDeadline(t); return c.ws.SetWriteDeadline(t) }
func (c *wsNetConn) SetReadDeadline(t time.Time) error  { return c.ws.SetReadDeadline(t) }
func (c *wsNetConn) SetWriteDeadline(t time.Time) error { return c.ws.SetWriteDeadline(t) }
