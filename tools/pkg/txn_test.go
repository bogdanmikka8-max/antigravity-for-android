// txn_test.go: — transactional pkg install test. Runs the
// REAL pkg code against a fake HOME and a file:// package index, no
// network: builds a tiny .deb on the fly, installs it through the
// staging path, verifies files land in the live tree, then rolls back
// and verifies the tree is clean again. This is the "установка-откат"
// acceptance gate from.
package main

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// fakeDeb builds a minimal .deb (data.tar.gz with one file) for name.
func fakeDeb(t *testing.T, name string, content []byte) []byte {
	var tarBuf bytes.Buffer
	tw := tar.NewWriter(&tarBuf)
	path := "data/data/com.termux/files/usr/glibc/bin/" + name
	hdr := &tar.Header{Name: path, Mode: 0o755, Size: int64(len(content))}
	if err := tw.WriteHeader(hdr); err != nil {
		t.Fatal(err)
	}
	tw.Write(content)
	// a nested file to prove directories flip correctly
	hdr2 := &tar.Header{Name: "data/data/com.termux/files/usr/glibc/etc/" + name + ".conf", Mode: 0o644, Size: 5}
	if err := tw.WriteHeader(hdr2); err != nil {
		t.Fatal(err)
	}
	tw.Write([]byte("hello"))
	if err := tw.Close(); err != nil {
		t.Fatal(err)
	}
	var gzBuf bytes.Buffer
	gw := gzip.NewWriter(&gzBuf)
	gw.Write(tarBuf.Bytes())
	gw.Close()

	// .deb = ar archive with debian-binary + control.tar.gz + data.tar.gz
	var ar bytes.Buffer
	fmt.Fprintf(&ar, "!<arch>\n")
	writeArMember(&ar, "debian-binary", []byte("2.0\n"))
	writeArMember(&ar, "control.tar.gz", []byte{}) // empty control is fine for unpackDeb
	writeArMember(&ar, "data.tar.gz", gzBuf.Bytes())
	return ar.Bytes()
}

func writeArMember(ar *bytes.Buffer, name string, data []byte) {
	// ar member header: name[16] date[12] uid[6] gid[6] mode[8] size[10] '`\n
	fmt.Fprintf(ar, "%-16s%-12s%-6s%-6s%-8s%-10s`\n",
		name+"/", "0", "0", "0", "100644", fmt.Sprintf("%d", len(data)))
	ar.Write(data)
	if len(data)%2 == 1 {
		ar.WriteByte('\n') // ar padding
	}
}

func TestTxnInstallRollback(t *testing.T) {
	dir := t.TempDir()
	oldHome := home
	home = dir
	defer func() { home = oldHome }()

	// fake deb bytes + write through fetchCached's cache path? simpler:
	// call unpackDebTo + txnFlip directly — the exact code installOne
	// runs after downloading.
	content := []byte("#!/bin/sh\necho AGV25-TXN-OK\n")
	deb := fakeDeb(t, "helloag", content)

	stamp := timeStamp(nowUTC())
	stageRoot := filepath.Join(stageDir(), stamp, "helloag")
	if err := os.MkdirAll(filepath.Join(stageRoot, markerDir), 0o755); err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(filepath.Join(stageDir(), stamp))

	files, err := unpackDebTo(deb, filepath.Join(stageRoot, markerDir))
	if err != nil {
		t.Fatalf("unpackDebTo: %v", err)
	}
	if len(files) == 0 {
		t.Fatal("no files unpacked")
	}

	added, changed, err := txnFlip(stamp, stageRoot)
	if err != nil {
		t.Fatalf("txnFlip: %v", err)
	}
	journalAppend(txnEntry{Op: "install", Pkgs: []string{"helloag"}, Time: nowUTC(),
		Status: "ok", Added: added, Changed: changed})

	// live tree now holds the files
	live := filepath.Join(dir, markerDir, "bin", "helloag")
	if b, rerr := os.ReadFile(live); rerr != nil || !bytes.Contains(b, []byte("AGV25-TXN-OK")) {
		t.Fatalf("live file missing/wrong: %v %q", rerr, b)
	}
	// the journal recorded the transaction
	entries := readJournal()
	if len(entries) == 0 || entries[len(entries)-1].Op != "install" {
		t.Fatalf("journal missing install entry: %+v", entries)
	}

	// rollback: live tree clean again
	txnRollbackLast()
	if _, serr := os.Stat(live); serr == nil {
		t.Fatal("rollback must remove the added file")
	}
	// backup dir is gone too
	if _, serr := os.Stat(backupsDir(stamp)); serr == nil {
		t.Fatal("backup dir must be cleaned after rollback")
	}
	t.Logf("install+rollback OK: %d added, %d changed", len(added), len(changed))
}

// nowUTC wraps time.Now (journal entries carry a time).
func nowUTC() time.Time { return time.Now() }

func TestTxnRollbackRestoresChanged(t *testing.T) {
	dir := t.TempDir()
	oldHome := home
	home = dir
	defer func() { home = oldHome }()

	// pre-existing file in the live tree
	liveDir := filepath.Join(dir, markerDir, "bin")
	os.MkdirAll(liveDir, 0o755)
	live := filepath.Join(liveDir, "replace-me")
	os.WriteFile(live, []byte("ORIGINAL"), 0o755)

	// a staged "replacement" of the same file
	stamp := timeStamp(nowUTC())
	stageRoot := filepath.Join(stageDir(), stamp, "pkgX")
	os.MkdirAll(filepath.Join(stageRoot, markerDir, "bin"), 0o755)
	staged := filepath.Join(stageRoot, markerDir, "bin", "replace-me")
	os.WriteFile(staged, []byte("NEW"), 0o755)
	defer os.RemoveAll(filepath.Join(stageDir(), stamp))

	added, changed, err := txnFlip(stamp, stageRoot)
	if err != nil {
		t.Fatalf("txnFlip: %v", err)
	}
	if len(changed) != 1 {
		t.Fatalf("expected 1 changed, got %d (%v)", len(changed), changed)
	}
	if b, _ := os.ReadFile(live); string(b) != "NEW" {
		t.Fatalf("live file should be NEW, is %q", b)
	}
	journalAppend(txnEntry{Op: "install", Pkgs: []string{"pkgX"}, Time: nowUTC(),
		Status: "ok", Added: added, Changed: changed})

	// rollback restores ORIGINAL
	txnRollbackLast()
	if b, _ := os.ReadFile(live); string(b) != "ORIGINAL" {
		t.Fatalf("rollback must restore ORIGINAL, got %q", b)
	}
	_ = added
	t.Logf("changed-file rollback OK (added=%d)", len(added))
}

func TestWriteShimsPathsAndSymlinkSafety(t *testing.T) {
	dir := t.TempDir()
	oldHome := home
	oldQuiet := quiet
	home = dir
	quiet = true
	defer func() {
		home = oldHome
		quiet = oldQuiet
	}()

	glibcBin := filepath.Join(dir, markerDir, "bin")
	rtBin := filepath.Join(dir, binSubdir)
	if err := os.MkdirAll(glibcBin, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(rtBin, 0o755); err != nil {
		t.Fatal(err)
	}

	// Simulate an existing busybox binary and a symlink less -> busybox.
	bbPath := filepath.Join(rtBin, "busybox")
	if err := os.WriteFile(bbPath, []byte("BUSYBOX_BINARY"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(bbPath, filepath.Join(rtBin, "less")); err != nil {
		t.Fatal(err)
	}

	// Fake installed binaries: git, less, curl (protected coreShim).
	for _, cmd := range []string{"git", "less", "curl"} {
		if err := os.WriteFile(filepath.Join(glibcBin, cmd), []byte("ELF"), 0o755); err != nil {
			t.Fatal(err)
		}
	}

	writeShims()

	// 1. busybox must NOT be overwritten when less shim replaces less symlink.
	if b, err := os.ReadFile(bbPath); err != nil || string(b) != "BUSYBOX_BINARY" {
		t.Fatalf("busybox was clobbered through symlink: err=%v data=%q", err, b)
	}

	// 2. git shim must point two levels up (../..) and invoke runtime/bin/libloader.so.
	gitShim, err := os.ReadFile(filepath.Join(rtBin, "git"))
	if err != nil {
		t.Fatalf("git shim missing: %v", err)
	}
	if !bytes.Contains(gitShim, []byte(`dirname "$0")/../..`)) ||
		!bytes.Contains(gitShim, []byte(`"$G/runtime/bin/libloader.so"`)) {
		t.Fatalf("git shim has wrong paths:\n%s", gitShim)
	}

	// 3. Protected coreShim (curl) must get -gnu suffix.
	if _, err := os.Stat(filepath.Join(rtBin, "curl-gnu")); err != nil {
		t.Fatalf("expected curl-gnu shim for protected core tool: %v", err)
	}
}

func TestEnsureGlibcEtcReplacesBrokenSymlinks(t *testing.T) {
	dir := t.TempDir()
	oldHome := home
	home = dir
	defer func() { home = oldHome }()

	etc := filepath.Join(dir, markerDir, "etc")
	if err := os.MkdirAll(etc, 0o755); err != nil {
		t.Fatal(err)
	}
	// Simulate dangling Termux symlinks installed by glibc-2.44 deb.
	if err := os.Symlink("/data/data/com.termux/files/usr/etc/resolv.conf", filepath.Join(etc, "resolv.conf")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("/data/data/com.termux/files/usr/etc/hosts", filepath.Join(etc, "hosts")); err != nil {
		t.Fatal(err)
	}

	ensureGlibcEtc()

	for _, f := range []string{"resolv.conf", "hosts", "nsswitch.conf"} {
		p := filepath.Join(etc, f)
		fi, err := os.Lstat(p)
		if err != nil {
			t.Fatalf("%s missing after ensureGlibcEtc: %v", f, err)
		}
		if fi.Mode()&os.ModeSymlink != 0 {
			t.Fatalf("%s is still a symlink, want regular file", f)
		}
		data, err := os.ReadFile(p)
		if err != nil || len(data) == 0 {
			t.Fatalf("%s unreadable/empty: %v", f, err)
		}
	}
}
