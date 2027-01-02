package main

import (
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"strconv"
	"time"
)

// serveSOCKS5 accepts RFC 1928 no-auth SOCKS5 CONNECT requests on ln and
// forwards each tunnel through TunnelManager.Dial (direct, relay, or xray node).
func serveSOCKS5(ctx context.Context, ln net.Listener, mgr *TunnelManager) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			select {
			case <-ctx.Done():
				return
			default:
				log.Printf("[autotunnel] socks5 accept error: %v", err)
				continue
			}
		}
		go handleSOCKS5Conn(ctx, conn, mgr)
	}
}

func closeWriteIfPossible(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
	}
}

func handleSOCKS5Conn(ctx context.Context, c net.Conn, mgr *TunnelManager) {
	defer func() { _ = c.Close() }()
	tuneTCPConn(c)
	_ = c.SetDeadline(time.Now().Add(25 * time.Second))

	// Greeting: VER, NMETHODS, METHODS...
	hdr := make([]byte, 2)
	if _, err := io.ReadFull(c, hdr); err != nil || hdr[0] != 5 {
		return
	}
	methods := make([]byte, hdr[1])
	if _, err := io.ReadFull(c, methods); err != nil {
		return
	}
	// Reply: VER=5, METHOD=0 (NO AUTH)
	if _, err := c.Write([]byte{5, 0}); err != nil {
		return
	}

	// Request: VER, CMD, RSV, ATYP, DST.ADDR, DST.PORT
	req := make([]byte, 4)
	if _, err := io.ReadFull(c, req); err != nil || req[0] != 5 || req[1] != 1 {
		_, _ = c.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	var host string
	switch req[3] {
	case 1: // IPv4
		ip := make([]byte, 4)
		if _, err := io.ReadFull(c, ip); err != nil {
			return
		}
		host = net.IP(ip).String()
	case 3: // DOMAIN
		lnBuf := make([]byte, 1)
		if _, err := io.ReadFull(c, lnBuf); err != nil {
			return
		}
		dom := make([]byte, lnBuf[0])
		if _, err := io.ReadFull(c, dom); err != nil {
			return
		}
		host = string(dom)
	case 4: // IPv6
		ip := make([]byte, 16)
		if _, err := io.ReadFull(c, ip); err != nil {
			return
		}
		host = net.IP(ip).String()
	default:
		_, _ = c.Write([]byte{5, 8, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	portBuf := make([]byte, 2)
	if _, err := io.ReadFull(c, portBuf); err != nil {
		return
	}
	port := int(binary.BigEndian.Uint16(portBuf))
	target := net.JoinHostPort(host, strconv.Itoa(port))

	// xraycore.Dial binds the link lifetime to ctx: cancelling a per-dial
	// timeout context right after Dial tears the tunnel down (EOF). Use a
	// per-connection context that lives until this handler returns.
	connCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	up, err := mgr.Dial(connCtx, "tcp", target)
	if err != nil {
		_, _ = c.Write([]byte{5, 4, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	defer func() { _ = up.Close() }()
	tuneTCPConn(up)

	// Success reply
	if _, err := c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		return
	}
	_ = c.SetDeadline(time.Time{})

	// Half-close aware bidirectional copy: when one side finishes sending,
	// propagate FIN so final SSE/HTTP chunks on slow Wi-Fi are not truncated.
	done := make(chan struct{}, 2)
	go func() {
		_, _ = io.Copy(up, c)
		closeWriteIfPossible(up)
		done <- struct{}{}
	}()
	go func() {
		_, _ = io.Copy(c, up)
		closeWriteIfPossible(c)
		done <- struct{}{}
	}()
	<-done
	select {
	case <-done:
	case <-time.After(5 * time.Second):
	}
}

func fmtListenAddr(addr string) string {
	return fmt.Sprintf("socks5://%s", addr)
}
