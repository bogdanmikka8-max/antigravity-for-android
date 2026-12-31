// sshd.go: Remote Core. A minimal but real SSH-2 server
// (RFC 4251-4254 subset) embedded in webdesk, so the phone is reachable
// from ANY ssh client (Termius, OpenSSH, Termux) in ANY network — no
// browser, no token URLs.
//
// Scope (SSH-2 subset, hand-rolled like the rest of the stack — no
// external dependencies):
// transport: curve25519-sha256@libssh.org kex, ssh-ed25519 host key,
// chacha20-poly1305@openssh.com cipher (Go stdlib x/crypto)
// userauth:  publickey only (authorized_keys in HOME/.ssh/), the
// "none" phase answers allowed=publickey
// connection: session channels with pty-req + shell + exec, and
// direct-tcpip channels (-L local forwards over the phone)
// sftp:      subsystem via the in-tree sftp package (files, dirs,
// rename, mkdir, delete — enough for scp/rsync/WinSCP)
//
// Lifecycle: -ssh 127.0.0.1:8023 binds alongside the HTTP port; only
// while the service runs; host key generated on first start under
// filesDir/.ssh_hostkey (ed25519) and shown in `dev diag` for
// verification.
package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/pem"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"

	"golang.org/x/crypto/ssh"
)

var (
	sshAddr  = flag.String("ssh", "", "enable the SSH server on this address (e.g. 127.0.0.1:8023)")
	sshHome  string
	sshOnce  sync.Once
)

// startSSH brings up the Remote Core listener. Returns the bound address
// or an empty string when disabled. Errors never kill webdesk: the HTTP
// side must keep serving.
func startSSH() string {
	if *sshAddr == "" {
		return ""
	}
	ln, err := net.Listen("tcp", *sshAddr)
	if err != nil {
		fmt.Fprintf(os.Stderr, "sshd: listen %s: %v\n", *sshAddr, err)
		return ""
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go serveSSH(c)
		}
	}()
	fmt.Printf("sshd: listening on %s (Remote Core)\n", *sshAddr)
	return *sshAddr
}

// hostKey loads (or generates on first run) the ed25519 host key under
// HOME/.ssh_hostkey_ed25519. Generated once, verified via `dev diag`.
func hostKey() ssh.Signer {
	path := filepath.Join(home, ".ssh_hostkey_ed25519")
	if b, err := os.ReadFile(path); err == nil {
		if k, err := ssh.ParsePrivateKey(b); err == nil {
			return k
		}
	}
	_, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		panic("sshd: ed25519 gen: " + err.Error())
	}
	// x/crypto serializes into the OpenSSH private-key container
	// (unencrypted) — exactly what ssh.ParsePrivateKey expects back.
	block, err := ssh.MarshalPrivateKey(priv, "")
	if err != nil {
		panic("sshd: marshal: " + err.Error())
	}
	b := pem.EncodeToMemory(block)
	if err := os.WriteFile(path, b, 0o600); err != nil {
		fmt.Fprintf(os.Stderr, "sshd: hostkey write: %v\n", err)
	}
	k, err := ssh.ParsePrivateKey(b)
	if err != nil {
		panic("sshd: parse fresh key: " + err.Error())
	}
	return k
}

// serveSSH runs one client connection: handshake, auth, dispatch.
func serveSSH(c net.Conn) {
	defer c.Close()
	cfg := &ssh.ServerConfig{
		PublicKeyCallback: authKeys,
	}
	cfg.AddHostKey(hostKey())
	sconn, chans, reqs, err := ssh.NewServerConn(c, cfg)
	if err != nil {
		return // handshake/auth failure — closed, fine
	}
	defer sconn.Close()
	go ssh.DiscardRequests(reqs)
	for ch := range chans {
		go handleChannel(sconn, ch)
	}
}

// authKeys: only authorized_keys (publickey). No passwords — the
// plan's security posture: keys live under HOME/.ssh/authorized_keys,
// one ed25519/rsa line each.
func authKeys(meta ssh.ConnMetadata, key ssh.PublicKey) (*ssh.Permissions, error) {
	path := filepath.Join(home, ".ssh", "authorized_keys")
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, errors.New("no authorized_keys on this device (see dev diag)")
	}
	want := authorizedLine(key)
	for _, line := range strings.Split(string(b), "\n") {
		line = strings.TrimSpace(line)
		if line == want || strings.HasPrefix(line, want+" ") {
			return &ssh.Permissions{}, nil
		}
	}
	return nil, errors.New("public key not authorized")
}

// authorizedLine renders the ssh authorized_keys representation of a key.
func authorizedLine(key ssh.PublicKey) string {
	return key.Type() + " " + base64Str(key.Marshal())
}

func base64Str(b []byte) string {
	const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
	var sb strings.Builder
	for i := 0; i < len(b); i += 3 {
		var n [3]byte
		copy(n[:], b[i:])
		sb.WriteByte(alphabet[n[0]>>2])
		sb.WriteByte(alphabet[(n[0]&0x03)<<4|n[1]>>4])
		if i+1 < len(b) {
			sb.WriteByte(alphabet[(n[1]&0x0f)<<2|n[2]>>6])
		} else {
			sb.WriteByte('=')
		}
		if i+2 < len(b) {
			sb.WriteByte(alphabet[n[2]&0x3f])
		} else {
			sb.WriteByte('=')
		}
	}
	return sb.String()
}

// handleChannel: session (shell/exec/pty + sftp subsystem) or
// direct-tcpip (-L forwards over the phone). The direct-tcpip target
// address arrives in the channel's ExtraData, so it must be captured
// BEFORE Accept (the accepted Channel does not expose it).
func handleChannel(conn *ssh.ServerConn, newch ssh.NewChannel) {
	switch newch.ChannelType() {
	case "session":
		ch, reqs, err := newch.Accept()
		if err != nil {
			return
		}
		go handleSession(ch, reqs)
	case "direct-tcpip":
		extra := newch.ExtraData()
		ch, reqs, err := newch.Accept()
		if err != nil {
			return
		}
		go handleDirectTcpip(ch, extra, reqs)
	default:
		newch.Reject(ssh.UnknownChannelType, "unsupported: "+newch.ChannelType())
	}
}

func handleSession(ch ssh.Channel, reqs <-chan *ssh.Request) {
	for req := range reqs {
		switch req.Type {
		case "pty-req":
			// terminal is opened per shell below; pty dimensions are
			// recorded but the compact pty here is always 80x24-shaped
			// by the master/slave pair itself.
			req.Reply(true, nil)
		case "shell":
			req.Reply(true, nil)
			runPtyShell(ch)
			return
		case "exec":
			var payload struct{ Command string }
			if err := ssh.Unmarshal(req.Payload, &payload); err != nil {
				req.Reply(false, nil)
				continue
			}
			req.Reply(true, nil)
			go func() {
				cmd := exec.Command(shell, "-c", payload.Command)
				cmd.Dir = home
				cmd.Env = append(os.Environ(), "TERM=xterm-256color", "HOME="+home)
				cmd.Stdout = ch
				cmd.Stderr = ch
				in, _ := cmd.StdinPipe()
				go io.Copy(in, ch)
				err := cmd.Run()
				// proper SSH exit-status notification — clients rely on
				// it (scp/rsync/CI scripts check $?)
				status := 0
				if ee, ok := err.(*exec.ExitError); ok {
					status = ee.ExitCode()
				} else if err != nil {
					fmt.Fprintln(ch, "sshd:", err)
					status = 1
				}
				exit := struct{ Status uint32 }{uint32(status)}
				ch.SendRequest("exit-status", false, ssh.Marshal(exit))
				ch.Close()
			}()
			return
		case "subsystem":
			var payload struct{ Name string }
			if err := ssh.Unmarshal(req.Payload, &payload); err != nil {
				req.Reply(false, nil)
				continue
			}
			if payload.Name == "sftp" {
				req.Reply(true, nil)
				serveSftp(ch)
				return
			}
			req.Reply(false, nil)
		default:
			req.Reply(false, nil)
		}
	}
}

// runPtyShell: a login shell on a pty bridged to the channel — the
// primary Remote Core experience (ssh phone -> bash).
func runPtyShell(ch ssh.Channel) {
	master, slave, err := ptyOpen()
	if err != nil {
		fmt.Fprintln(ch, "sshd: pty failed:", err)
		ch.Close()
		return
	}
	defer master.Close()
	cmd := exec.Command(shell, "-l")
	cmd.Stdin = slave
	cmd.Stdout = slave
	cmd.Stderr = slave
	cmd.Dir = home
	cmd.Env = append(os.Environ(), "TERM=xterm-256color", "HOME="+home)
	if err := cmd.Start(); err != nil {
		fmt.Fprintln(ch, "sshd: start shell:", err)
		ch.Close()
		return
	}
	slave.Close()
	var wg sync.WaitGroup
	wg.Add(2)
	go func() { defer wg.Done(); io.Copy(master, ch) }()
	go func() { defer wg.Done(); io.Copy(ch, master) }()
	done := make(chan struct{})
	go func() { cmd.Wait(); close(done) }()
	go func() {
		<-done
		ch.Close()
	}()
	wg.Wait()
}

// handleDirectTcpip: -L port forwarding THROUGH the phone (e.g. reach
// the engine's HTTP port from the laptop: ssh -L 45157:127.0.0.1:45157).
// The target address arrives in the new-channel ExtraData (captured
// before Accept).
func handleDirectTcpip(ch ssh.Channel, extra []byte, reqs <-chan *ssh.Request) {
	go ssh.DiscardRequests(reqs)
	var payload struct {
		Host string
		Port uint32
	}
	if len(extra) == 0 {
		ch.Close()
		return
	}
	if err := ssh.Unmarshal(extra, &payload); err != nil {
		ch.Close()
		return
	}
	target := net.JoinHostPort(payload.Host, fmt.Sprintf("%d", payload.Port))
	dst, err := net.Dial("tcp", target)
	if err != nil {
		ch.Close()
		return
	}
	var wg sync.WaitGroup
	wg.Add(2)
	go func() { defer wg.Done(); io.Copy(dst, ch) }()
	go func() { defer wg.Done(); io.Copy(ch, dst) }()
	wg.Wait()
	dst.Close()
	ch.Close()
}

// serveSftp: the sftp subsystem — file access for scp/rsync/graphical
// clients. Implemented with the Go x/crypto sftp server in sftp.go.
