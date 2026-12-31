// ssh_smoke_test.go: end-to-end smoke test of the Remote Core.
// Boots the webdesk SSH server on 127.0.0.1 in-process (real network,
// real handshake), connects with an x/crypto ssh CLIENT, runs an exec
// command, and checks the output. This is the "Termius connects" gate:
// runs on any host arch (dev/CI), no phone needed.
package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"golang.org/x/crypto/ssh"
)

func TestSSHExecRoundtrip(t *testing.T) {
	dir := t.TempDir()
	// HOME and authorized key dir
	os.MkdirAll(filepath.Join(dir, ".ssh"), 0o700)
	oldHome := home
	home = dir
	defer func() { home = oldHome }()

	// generate a client key, add it to authorized_keys
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	// amd64 test host has no /system/bin/sh — use the host shell
	// (on device /android the Android path from main() is correct)
	oldShell := shell
	if _, err := os.Stat(shell); err != nil {
		shell = "/bin/sh"
	}
	defer func() { shell = oldShell }()
	sshPub, err := ssh.NewPublicKey(pub)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, ".ssh", "authorized_keys"),
		[]byte(sshPub.Type() + " " + base64Str(sshPub.Marshal()) + "\n"), 0o600); err != nil {
		t.Fatal(err)
	}

	// boot the SSH listener on a free port
	port, err := freePort()
	if err != nil {
		t.Fatal(err)
	}
	addr := fmt.Sprintf("127.0.0.1:%d", port)
	*sshAddr = addr
	if startSSH() == "" {
		t.Fatal("startSSH failed")
	}

	// client side
	signer, err := ssh.NewSignerFromKey(priv)
	if err != nil {
		t.Fatal(err)
	}
	ccfg := &ssh.ClientConfig{
		User:            "user",
		Auth:            []ssh.AuthMethod{ssh.PublicKeys(signer)},
		HostKeyCallback: ssh.InsecureIgnoreHostKey(), // smoke test
		Timeout:         5 * time.Second,
	}
	conn, err := ssh.Dial("tcp", addr, ccfg)
	if err != nil {
		t.Fatalf("client handshake: %v", err)
	}
	defer conn.Close()

	// host key exists (generated on first connection)
	if _, err := os.Stat(filepath.Join(dir, ".ssh_hostkey_ed25519")); err != nil {
		t.Fatalf("host key not generated: %v", err)
	}

	// exec roundtrip
	sess, err := conn.NewSession()
	if err != nil {
		t.Fatalf("session: %v", err)
	}
	out, err := sess.Output("printf AGV25-OK")
	if err != nil {
		t.Fatalf("exec: %v", err)
	}
	if string(out) != "AGV25-OK" {
		t.Fatalf("exec output = %q", string(out))
	}
	t.Logf("SSH exec roundtrip OK: %q (shell=%s)", out, shell)
}

func freePort() (int, error) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	l.Close()
	return l.Addr().(*net.TCPAddr).Port, nil
}

func TestSSHRejectsUnknownKey(t *testing.T) {
	dir := t.TempDir()
	os.MkdirAll(filepath.Join(dir, ".ssh"), 0o700)
	oldHome, oldShell := home, shell
	home = dir
	if _, err := os.Stat(shell); err != nil {
		shell = "/bin/sh"
	}
	defer func() { home, shell = oldHome, oldShell }()

	// authorized_keys is EMPTY — any key must be rejected
	os.WriteFile(filepath.Join(dir, ".ssh", "authorized_keys"), []byte("\n"), 0o600)

	port, err := freePort()
	if err != nil {
		t.Fatal(err)
	}
	*sshAddr = fmt.Sprintf("127.0.0.1:%d", port)
	if startSSH() == "" {
		t.Fatal("startSSH failed")
	}

	_, priv, _ := ed25519.GenerateKey(rand.Reader)
	signer, _ := ssh.NewSignerFromKey(priv)
	ccfg := &ssh.ClientConfig{
		User:            "user",
		Auth:            []ssh.AuthMethod{ssh.PublicKeys(signer)},
		HostKeyCallback: ssh.InsecureIgnoreHostKey(),
		Timeout:         5 * time.Second,
	}
	_, err = ssh.Dial("tcp", *sshAddr, ccfg)
	if err == nil {
		t.Fatal("unknown key MUST be rejected")
	}
	t.Logf("rejected as expected: %v", err)
}
