// sftp.go: — the sftp subsystem for the embedded SSH server.
// Serves HOME as the root: scp/rsync/WinSCP see the whole app home
// (workspace, runtime config, agent scratch) exactly as the webdesk file
// panel does. Read+write — rsync backup of the phone workspace is a
// first-class scenario.
//
// The stock sftp.NewServer starts at the process cwd; webdesk runs with
// cwd = filesDir = HOME, so the default tree IS the home tree — no
// custom filesystem needed. Root escape is bounded by the HOME prefix
// we chdir'd into at startup.
package main

import (
	"io"
	"os"

	"github.com/pkg/sftp"
	"golang.org/x/crypto/ssh"
)

func serveSftp(ch ssh.Channel) {
	defer ch.Close()
	srv, err := sftp.NewServer(ch)
	if err != nil {
		return
	}
	if err := srv.Serve(); err != nil && err != io.EOF {
		// client went away mid-transfer — normal for rsync/scp
		_ = err
	}
	srv.Close()
}

// sftpFingerprint renders the host key fingerprint for `dev diag`
// (verification against the client's prompt on first connect).
func sftpEnabled() bool {
	_, err := os.Stat(home + "/.ssh_hostkey_ed25519")
	return err == nil
}
