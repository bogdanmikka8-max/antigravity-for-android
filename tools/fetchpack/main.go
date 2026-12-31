// fetchpack downloads a file over HTTPS, verifies its sha256, and
// optionally unpacks .tar.gz / .gz archives. Purpose-built as the
// package fetcher inside the Antigravity Android runtime:
//
//	fetchpack -url https://go.dev/dl/go1.27.5.linux-arm64.tar.gz \
//	-sha256 6646f0... -out /data/.../toolchain.tar.gz -untar /data/.../go
//
// Why not busybox wget: its TLS on Android is unreliable (no SNI/CA
// handling); fetchpack is a static Go binary that honors SSL_CERT_FILE
// (set by CoreService), HTTP_PROXY/HTTPS_PROXY, and refuses to write
// on checksum mismatch.
package main

import (
	"archive/tar"
	"bufio"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
)

func main() {
	url := flag.String("url", "", "URL to download (required)")
	sum := flag.String("sha256", "", "expected sha256 hex (required)")
	out := flag.String("out", "", "output file path (required)")
	untar := flag.String("untar", "", "directory to untar a .tar.gz into (optional)")
	strip := flag.Int("strip", 0, "strip N leading path components during untar")
	timeout := flag.Int("timeout", 120, "overall timeout, seconds")
	retries := flag.Int("retries", 3, "download attempts")
	flag.Parse()

	if *url == "" || *out == "" {
		die("usage: fetchpack -url URL [-sha256 HEX] -out FILE [-untar DIR] [-strip N]")
	}

	// TLS roots come from SSL_CERT_FILE/SSL_CERT_DIR (Go default); the
	// runtime's CA bundle is patched to trust the local proxy CA.
	var lastErr error
	for attempt := 1; attempt <= *retries; attempt++ {
		err := download(*url, *sum, *out, *timeout)
		if err == nil {
			if *untar != "" {
				if err = untarGz(*out, *untar, *strip); err != nil {
					die("untar: " + err.Error())
				}
			}
			fmt.Fprintf(os.Stderr, "fetchpack: OK %s -> %s\n", *url, *out)
			return
		}
		lastErr = err
		if attempt < *retries {
			fmt.Fprintf(os.Stderr, "fetchpack: attempt %d failed (%v), retrying…\n", attempt, err)
			time.Sleep(time.Duration(attempt*attempt) * time.Second)
		}
	}
	die("fetchpack: " + lastErr.Error())
}

func die(msg string) {
	fmt.Fprintln(os.Stderr, msg)
	os.Exit(1)
}

func download(url, wantSum, out string, timeoutSec int) error {
	transport := &http.Transport{
		Proxy:               http.ProxyFromEnvironment,
		DialContext:         androidDialContext(15 * time.Second),
		TLSClientConfig:     &tls.Config{},
		DisableKeepAlives:   true,
		TLSHandshakeTimeout: 30 * time.Second,
	}
	client := &http.Client{
		Transport: transport,
		Timeout:   time.Duration(timeoutSec) * time.Second,
	}
	resp, err := client.Get(url)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	part := out + ".part"
	f, err := os.Create(part)
	if err != nil {
		return err
	}
	h := sha256.New()
	_, err = io.Copy(io.MultiWriter(f, h), resp.Body)
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		os.Remove(part)
		return err
	}
	got := fmt.Sprintf("%x", h.Sum(nil))
	if wantSum != "" {
		if !strings.EqualFold(got, wantSum) {
			os.Remove(part)
			return fmt.Errorf("sha256 mismatch: got %s want %s", got, wantSum)
		}
	}
	if err = os.Rename(part, out); err != nil {
		return err
	}
	// best-effort world-readable like the other runtime bins
	os.Chmod(out, 0o755)
	return nil
}

// androidDialContext ensures DNS works even without /etc/resolv.conf on Android
// whenever fetchpack dials directly (outside HTTP_PROXY/HTTPS_PROXY).
func androidDialContext(timeout time.Duration) func(ctx context.Context, network, addr string) (net.Conn, error) {
	servers := readNameservers()
	resolver := &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			d := &net.Dialer{Timeout: 3 * time.Second}
			var lastErr error
			for _, ns := range servers {
				conn, err := d.DialContext(ctx, network, net.JoinHostPort(ns, "53"))
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			if lastErr != nil {
				return nil, lastErr
			}
			return d.DialContext(ctx, network, "8.8.8.8:53")
		},
	}
	dialer := &net.Dialer{
		Timeout:   timeout,
		KeepAlive: 30 * time.Second,
		Resolver:  resolver,
	}
	return dialer.DialContext
}

func readNameservers() []string {
	var paths []string
	if home := os.Getenv("HOME"); home != "" {
		paths = append(paths,
			filepath.Join(home, "etc", "resolv.conf"),
			filepath.Join(home, "runtime", "etc", "resolv.conf"),
		)
	}
	paths = append(paths, "/etc/resolv.conf")

	seen := map[string]bool{}
	var out []string
	for _, p := range paths {
		f, err := os.Open(p)
		if err != nil {
			continue
		}
		sc := bufio.NewScanner(f)
		for sc.Scan() {
			line := strings.TrimSpace(sc.Text())
			if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, ";") {
				continue
			}
			fields := strings.Fields(line)
			if len(fields) >= 2 && fields[0] == "nameserver" {
				ip := fields[1]
				if net.ParseIP(ip) != nil && !seen[ip] {
					seen[ip] = true
					out = append(out, ip)
				}
			}
		}
		f.Close()
		if len(out) > 0 {
			break
		}
	}
	for _, fb := range []string{"8.8.8.8", "1.1.1.1"} {
		if !seen[fb] {
			out = append(out, fb)
		}
	}
	return out
}

func untarGz(archive, dest string, strip int) error {
	f, err := os.Open(archive)
	if err != nil {
		return err
	}
	defer f.Close()
	gz, err := gzip.NewReader(f)
	if err != nil {
		return err
	}
	defer gz.Close()
	tr := tar.NewReader(gz)
	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			return nil
		}
		if err != nil {
			return err
		}
		name := hdr.Name
		// strip N components, reject .. escapes
		for i := 0; i < strip && name != ""; i++ {
			if i := strings.IndexByte(name, '/'); i >= 0 {
				name = name[i+1:]
			} else {
				name = ""
			}
		}
		if name == "" {
			continue
		}
		clean := filepath.Clean(name)
		if strings.HasPrefix(clean, "..") || filepath.IsAbs(clean) {
			return fmt.Errorf("refusing unsafe path %q", hdr.Name)
		}
		target := filepath.Join(dest, clean)
		switch hdr.Typeflag {
		case tar.TypeDir:
			if err := os.MkdirAll(target, 0o755); err != nil {
				return err
			}
		case tar.TypeSymlink:
			os.MkdirAll(filepath.Dir(target), 0o755)
			os.Remove(target)
			if err := os.Symlink(hdr.Linkname, target); err != nil {
				return err // some filesystems deny symlinks — surface it
			}
		case tar.TypeReg:
			if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
				return err
			}
			f, err := os.OpenFile(target, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, os.FileMode(hdr.Mode)&0o777|0o400)
			if err != nil {
				return err
			}
			if _, err := io.Copy(f, tr); err != nil {
				f.Close()
				return err
			}
			f.Close()
		}
	}
}
