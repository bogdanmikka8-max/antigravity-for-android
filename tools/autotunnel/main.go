package main

import (
	"context"
	"encoding/json"
	"flag"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"
)

func main() {
	socksAddr := flag.String("socks", "127.0.0.1:45161", "local SOCKS5 listen address")
	ctrlAddr := flag.String("ctrl", "127.0.0.1:45162", "local HTTP control API listen address")
	cachePath := flag.String("cache", "", "path to autotunnel_cache.json")
	relayURL := flag.String("relay", "", "optional project WSS/HTTPS relay URL")
	weakWifi := flag.Bool("weak-wifi", true, "enable Weak Wi-Fi Boost (dual hot-standby + hedged dial + DNS cache)")
	flag.Parse()

	initAndroidDNS()

	if *cachePath == "" {
		if home := os.Getenv("HOME"); home != "" {
			*cachePath = filepath.Join(home, "autotunnel_cache.json")
		}
	}

	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()

	mgr := NewTunnelManager(*cachePath, *relayURL)
	mgr.SetWeakWifi(*weakWifi)

	socksLn, err := net.Listen("tcp", *socksAddr)
	if err != nil {
		log.Fatalf("[autotunnel] listen socks %s: %v", *socksAddr, err)
	}
	defer func() { _ = socksLn.Close() }()

	mux := http.NewServeMux()
	mux.HandleFunc("/status", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json; charset=UTF-8")
		_ = json.NewEncoder(w).Encode(mgr.Status())
	})
	mux.HandleFunc("/diag", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json; charset=UTF-8")
		_ = json.NewEncoder(w).Encode(mgr.Diag(r.Context()))
	})
	mux.HandleFunc("/nodes", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json; charset=UTF-8")
		_ = json.NewEncoder(w).Encode(map[string]any{"nodes": mgr.Nodes()})
	})
	mux.HandleFunc("/select", func(w http.ResponseWriter, r *http.Request) {
		idx := -1
		if s := r.URL.Query().Get("idx"); s != "" {
			for i := 0; i < len(s); i++ {
				if s[i] < '0' || s[i] > '9' {
					idx = -1
					break
				}
				if idx < 0 {
					idx = 0
				}
				idx = idx*10 + int(s[i]-'0')
			}
		}
		ok := mgr.SelectNode(ctx, idx)
		w.Header().Set("Content-Type", "application/json; charset=UTF-8")
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": ok, "status": mgr.Status()})
	})
	mux.HandleFunc("/weakwifi", func(w http.ResponseWriter, r *http.Request) {
		on := r.URL.Query().Get("on") != "0"
		mgr.SetWeakWifi(on)
		if on {
			go mgr.warmStandby(ctx)
		}
		w.Header().Set("Content-Type", "application/json; charset=UTF-8")
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "weakWifi": on, "status": mgr.Status()})
	})
	mux.HandleFunc("/reprobe", func(w http.ResponseWriter, r *http.Request) {
		refreshAndroidDNS()
		force := r.URL.Query().Get("force") == "1"
		go mgr.Reprobe(ctx, force)
		w.Header().Set("Content-Type", "application/json; charset=UTF-8")
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
	})
	mux.HandleFunc("/rotate", func(w http.ResponseWriter, r *http.Request) {
		force := r.URL.Query().Get("force") == "1"
		ok := mgr.Rotate(ctx, force)
		w.Header().Set("Content-Type", "application/json; charset=UTF-8")
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": ok, "status": mgr.Status()})
	})
	mux.HandleFunc("/fail", func(w http.ResponseWriter, r *http.Request) {
		go mgr.HandleTransportFail(ctx)
		w.Header().Set("Content-Type", "application/json; charset=UTF-8")
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
	})

	ctrlSrv := &http.Server{
		Addr:              *ctrlAddr,
		Handler:           mux,
		ReadHeaderTimeout: 5 * time.Second,
	}
	go func() {
		log.Printf("[autotunnel] control API on http://%s (weakWifi=%v)", *ctrlAddr, *weakWifi)
		if err := ctrlSrv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Printf("[autotunnel] control server error: %v", err)
		}
	}()

	// Initial direct-vs-bypass probe + background watchdog runs asynchronously.
	go mgr.Start(ctx)

	// Unblock socksLn.Accept() immediately on SIGTERM/SIGINT so the daemon
	// never lingers holding ports 45161/45162.
	go func() {
		<-ctx.Done()
		_ = socksLn.Close()
	}()

	log.Printf("[autotunnel] SOCKS5 listening on %s", fmtListenAddr(*socksAddr))
	serveSOCKS5(ctx, socksLn, mgr)

	sctx, scancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer scancel()
	_ = ctrlSrv.Shutdown(sctx)
}
