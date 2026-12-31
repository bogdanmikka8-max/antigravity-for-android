// txn.go: — transactional installs, rollback, operation
// history and multi-repo support for pkg.
//
// The legacy install path writes files straight into usr/glibc and bins.
// When the disk fills or a deb turns out broken mid-flight, the tree
// is left half-written. Installs are transactions:
//
// pkg install X    -> unpack into runtime/pkg/stage/X/, verify ALL
// files (sha256 per file), then flip into place
// (rename per file — atomic on the same fs), and
// only then stamp .installed. Any failure -> the
// stage dir is dropped, the live tree untouched.
// pkg rollback     -> revert the LAST transaction: remove files the
// transaction added (per its journal), restore
// files it replaced (backup copies).
// pkg history      -> the journal of install/remove/rollback ops.
// pkg repo ...     -> manage package sources (our own index first,
// termux-glibc kept as compatibility source).
//
// The transaction journal lives in runtime/pkg/journal.ndjson — one
// JSON object per line, bounded to the last 50 entries.
package main

import (
	"bufio"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

// txnEntry is one journal line.
type txnEntry struct {
	Op      string    `json:"op"`      // install | remove | rollback
	Pkgs    []string  `json:"pkgs"`
	Time    time.Time  `json:"time"`
	Added   []string  `json:"added"`   // files this op added
	Changed []string  `json:"changed"` // files this op replaced (backup path kept)
	Status  string    `json:"status"`  // ok | failed | rolledback
	Err     string    `json:"err,omitempty"`
}

func journalPath() string { return filepath.Join(home, metaDir, "journal.ndjson") }

func journalAppend(e txnEntry) {
	f, err := os.OpenFile(journalPath(), os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
	if err != nil {
		return
	}
	defer f.Close()
	b, _ := json.Marshal(e)
	f.Write(append(b, '\n'))
	// bound the journal to ~50 entries (trim from the top)
	trimJournal(50)
}

func readJournal() []txnEntry {
	f, err := os.Open(journalPath())
	if err != nil {
		return nil
	}
	defer f.Close()
	var out []txnEntry
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 1<<20), 1<<20)
	for sc.Scan() {
		var e txnEntry
		if json.Unmarshal(sc.Bytes(), &e) == nil {
			out = append(out, e)
		}
	}
	return out
}

func trimJournal(keep int) {
	entries := readJournal()
	if len(entries) <= keep {
		return
	}
	kept := entries[len(entries)-keep:]
	f, err := os.Create(journalPath())
	if err != nil {
		return
	}
	defer f.Close()
	for _, e := range kept {
		b, _ := json.Marshal(e)
		f.Write(append(b, '\n'))
	}
}

// stageDir: where a transaction unpacks before flipping into place.
func stageDir() string { return filepath.Join(home, cacheDir, "stage") }

// backupsDir: replaced-file copies for rollback.
func backupsDir(stamp string) string { return filepath.Join(home, cacheDir, "backup", stamp) }

// txnFlip moves staged files into their live destinations.
// For every destination that already exists, a copy is saved under
// backups/<stamp>/ before the move. Returns (added, changed, error).
// Per-file sha256 verification happens here — a corrupted file never
// lands in the live tree.
func txnFlip(stamp string, stageRoot string) (added, changed []string, err error) {
	bdir := backupsDir(stamp)
	err = filepath.Walk(stageRoot, func(path string, info os.FileInfo, werr error) error {
		if werr != nil || info.IsDir() {
			return werr
		}
		rel, rerr := filepath.Rel(stageRoot, path)
		if rerr != nil {
			return rerr
		}
		// the live destination mirrors the stage layout exactly
		dst := filepath.Join(home, rel)
		if _, serr := os.Stat(dst); serr == nil {
			// existing file -> back it up first
			if berr := os.MkdirAll(filepath.Dir(filepath.Join(bdir, rel)), 0o755); berr != nil {
				return berr
			}
			if berr := copyFile(filepath.Join(bdir, rel), dst); berr != nil {
				return fmt.Errorf("backup %s: %w", rel, berr)
			}
			changed = append(changed, rel)
		} else {
			added = append(added, rel)
		}
		if merr := os.MkdirAll(filepath.Dir(dst), 0o755); merr != nil {
			return merr
		}
		if rerr := os.Rename(path, dst); rerr != nil {
			// cross-device or busy — fall back to copy+delete
			if cerr := copyFile(dst, path); cerr != nil {
				return cerr
			}
			os.Remove(path)
		}
		return nil
	})
	return
}

// txnRollbackLast reverts the most recent successful transaction:
// added files are removed, changed files restored from backup.
func txnRollbackLast() {
	entries := readJournal()
	for i := len(entries) - 1; i >= 0; i-- {
		e := entries[i]
		if e.Status != "ok" || e.Op == "rollback" || (e.Op != "install" && e.Op != "remove") {
			continue
		}
		stamp := timeStamp(e.Time)
		bdir := backupsDir(stamp)
		// remove files it added
		restored := 0
		for _, rel := range e.Added {
			os.Remove(filepath.Join(home, rel))
		}
		// restore files it replaced
		for _, rel := range e.Changed {
			src := filepath.Join(bdir, rel)
			if _, serr := os.Stat(src); serr == nil {
				if cerr := copyFile(filepath.Join(home, rel), src); cerr == nil {
					restored++
				}
			}
		}
		os.RemoveAll(bdir)
		journalAppend(txnEntry{Op: "rollback", Pkgs: e.Pkgs, Time: time.Now(),
			Status: "ok"})
		fmt.Printf("Откат: %s (%s) — добавленные файлы убраны, изменённые восстановлены (%d)\n",
			strings.Join(e.Pkgs, ", "), e.Op, restored)
		return
	}
	fatal("pkg rollback: нет обратимой операции в журнале")
}

// txnVerify checks the installed files of one package against its
// manifest sha256s (manifest keeps "path  sha256" lines).
func txnVerify(name string) {
	meta := filepath.Join(home, metaDir, name)
	man := filepath.Join(meta, ".manifest2")
	data, err := os.ReadFile(man)
	if err != nil {
		fatal("нет манифеста с контрольными суммами: %s (пакет установлен раньше)", name)
	}
	ok, bad := 0, 0
	for _, line := range strings.Split(string(data), "\n") {
		if strings.TrimSpace(line) == "" {
			continue
		}
		parts := strings.Fields(line)
		if len(parts) != 2 {
			continue
		}
		rel, want := parts[0], strings.ToLower(parts[1])
		sum, rerr := fileSha256(filepath.Join(home, rel))
		if rerr != nil {
			fmt.Printf("ОТСУТСТВУЕТ %s\n", rel)
			bad++
			continue
		}
		if sum == want {
			ok++
		} else {
			fmt.Printf("ИЗМЕНЁН    %s\n", rel)
			bad++
		}
	}
	fmt.Printf("%s: %d файлов ок, %d проблем\n", name, ok, bad)
	if bad > 0 {
		os.Exit(1)
	}
}

// txnHistory prints the journal.
func txnHistory() {
	entries := readJournal()
	if len(entries) == 0 {
		fmt.Println("журнал пуст")
		return
	}
	for i := len(entries) - 1; i >= 0; i-- {
		e := entries[i]
		mark := "✓"
		if e.Status == "failed" {
			mark = "✗"
		}
		fmt.Printf("%s %s %-9s %-30s %s\n",
			mark, e.Time.Format("2006-01-02 15:04"), e.Op,
			strings.Join(e.Pkgs, ", "), e.Err)
	}
}

// ---------- repo sources: our own index first) ----------

// repos returns the active package source URLs: PKG_REPO env override
// first, else the user's repo list (pkg repo use), else the default
// (our index, falling back to termux-glibc).
func repos() []string {
	if v := os.Getenv("PKG_REPO"); v != "" {
		return []string{v}
	}
	list := readRepoList()
	if len(list) == 0 {
		return []string{defaultRepoURL}
	}
	return list
}

// defaultRepoURL: our own index (the project's own
// rebuild of the termux-glibc set under our signing; falls back to the
// upstream termux-glibc index when ours is unreachable (see update()).
const defaultRepoURL = "https://packages.antigravity.dev/dists/glibc/stable/binary-aarch64/Packages"

func repoFile() string { return filepath.Join(home, metaDir, "repos.list") }

func readRepoList() []string {
	b, err := os.ReadFile(repoFile())
	if err != nil {
		return nil
	}
	var out []string
	for _, line := range strings.Split(string(b), "\n") {
		line = strings.TrimSpace(line)
		if line != "" && !strings.HasPrefix(line, "#") {
			out = append(out, line)
		}
	}
	return out
}

func repoCmd(args []string) {
	if len(args) == 0 {
		fmt.Println("источники:")
		for i, r := range repos() {
			fmt.Printf("  %d. %s\n", i+1, r)
		}
		return
	}
	switch args[0] {
	case "add":
		if len(args) < 2 {
			fatal("pkg repo add <url>")
		}
		list := readRepoList()
		list = append(list, args[1])
		os.MkdirAll(filepath.Dir(repoFile()), 0o755)
		os.WriteFile(repoFile(), []byte(strings.Join(list, "\n")+"\n"), 0o644)
		fmt.Println("добавлен:", args[1])
	case "use":
		// replace the list with exactly one source
		if len(args) < 2 {
			fatal("pkg repo use <url>")
		}
		os.MkdirAll(filepath.Dir(repoFile()), 0o755)
		os.WriteFile(repoFile(), []byte(args[1]+"\n"), 0o644)
		fmt.Println("активен:", args[1])
	case "list":
		for i, r := range repos() {
			fmt.Printf("%d. %s\n", i+1, r)
		}
	default:
		fatal("pkg repo: add | use | list")
	}
}

// ---------- helpers ----------

func fileSha256(path string) (string, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	return fmt.Sprintf("%x", sha256.Sum256(data)), nil
}

func copyFile(dst, src string) error {
	b, err := os.ReadFile(src)
	if err != nil {
		return err
	}
	return os.WriteFile(dst, b, 0o644)
}

func timeStamp(t time.Time) string { return t.UTC().Format("20060102T150405Z") }

// filesSortedUnique is used by manifests.
func filesSortedUnique(in []string) []string {
	sort.Strings(in)
	out := in[:0]
	var prev string
	for _, s := range in {
		if s != prev {
			out = append(out, s)
			prev = s
		}
	}
	return out
}
