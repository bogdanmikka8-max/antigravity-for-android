// pkg — native package manager for the Antigravity Android runtime.
// Installs real glibc (arm64) software from the termux-glibc apt
// repository into a UNIFIED prefix $HOME/usr/glibc (like real termux),
// rewrites the hardwired /data/data/com.termux/files/usr/glibc paths
// inside every ELF to /proc/self/cwd/… (same byte length; the engine
// always runs with cwd=$HOME), and exposes commands through shims that
// exec them via the bundled glibc ld.so (libloader.so).
//
// pkg update                — refresh the package index
// pkg install git python    — install packages (with dependencies)
// pkg list [pattern]        — list available packages
// pkg installed             — list installed packages
// pkg info <name>           — show package details
// pkg remove <name>         — delete an installed package
// pkg selftest              — verify install integrity
//
// Path-rewrite contract (legacy cwd-relative):
// OLD  /data/data/com.termux/files/usr/glibc… (37+ bytes)
// NEW  /proc/self/cwd/././././././././/glibc… (same length)
// The kernel collapses "/./"; "/proc/self/cwd" resolves to the
// process cwd, which CoreService pins to $HOME for every shell the
// engine spawns. All glibc lookups (nsswitch, resolv.conf, hosts,
// exec-helpers, bin/sh) then land in $HOME/usr/glibc/… which is
// exactly where packages are installed. Same trick, proven in the wild,
// for the language_server's own /etc/resolv.conf patch.
package main

import (
	"archive/tar"
	"bufio"
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"github.com/ulikunitz/xz"
)

const (
	indexURL  = "https://packages.termux.dev/apt/termux-glibc/dists/glibc/stable/binary-aarch64/Packages"
	markerDir = "usr/glibc"   // unified install prefix (like termux)
	metaDir   = "runtime/pkg" // bookkeeping: stamps + manifests
	binSubdir = "runtime/bin"
	libSubdir = "runtime/lib"
	cacheDir  = "runtime/pkg/cache"
	// our app dataDir — where the patched glibc runtime resolves
	appDataDir = "/data/data/com.antigravity.client"
	// the absolute prefix patched into every binary (byte-length twin
	// of the termux prefix); CoreService symlinks dataDir/env ->
	// files/usr/glibc. Overridable for the qemu test harness.
)

// byte-identical path rewrites applied to every installed ELF.
// the legacy build wrote a cwd-relative string; the current one rewrites to the ABSOLUTE env
// prefix so processes work from any directory. fixpaths migrates
// legacy-era files in place. PKG_ENV_PREFIX overrides the target
// (used by the qemu test harness; must stay <= 37 bytes to keep the
// rewrite byte-length-neutral).
var (
	rewriteOld = []byte("/data/data/com.termux/files/usr/glibc")
	rewriteNew = []byte(appDataDir + "/env")
	v21Prefix  = []byte("/proc/self/cwd/././././././/usr/glibc")
	envPrefix  = appDataDir + "/env"
)

var envPrefixOverride = os.Getenv("PKG_ENV_PREFIX")

func init() {
	if envPrefixOverride != "" {
		if len(envPrefixOverride) > len(rewriteOld) {
			panic("PKG_ENV_PREFIX длиннее заменяемого префикса (37 байт)")
		}
		envPrefix = envPrefixOverride
		rewriteNew = []byte(envPrefix)
	}
}

// coreShims are the runtime's own static tools; packages shipping the
// same command names must NOT shadow them (their glibc builds would
// for example replace our static bash used as $SHELL)
var coreShims = map[string]bool{
	"bash": true, "sh": true, "busybox": true, "go": true,
	"gofmt": true, "mkexe": true, "exeinfo": true, "fetchpack": true,
	"pkg": true, "rish": true, "open": true, "chrome": true,
	"curl": true, "awk": true, "webdesk": true, "dev": true,
	"agutil": true, "zip": true, "tree": true, "wget": true,
}

type Pkg struct {
	Name, Version, Filename, Deps, SHA256, Size, Desc string
}

var (
	repo  string
	home  string
	quiet bool
	explicitReinstall bool
)

func main() {
	repo = envOr("PKG_REPO", indexURL)
	flag.BoolVar(&quiet, "q", false, "quiet")
	flag.BoolVar(&explicitReinstall, "reinstall", false, "force reinstall of already-installed packages")
	flag.Parse()
	home = os.Getenv("HOME")
	if home == "" {
		fatal("pkg: $HOME not set — run from the Antigravity shell")
	}

	if flag.NArg() == 0 {
		usage()
	}
	cmd := flag.Arg(0)
	args := flag.Args()[1:]
	switch cmd {
	case "update":
		update()
	case "install":
		if len(args) == 0 {
			fatal("pkg install: package name(s) required")
		}
		install(args)
	case "list":
		list(args)
	case "installed":
		installed()
	case "info":
		if len(args) != 1 {
			fatal("pkg info <name>")
		}
		info(args[0])
	case "remove":
		if len(args) != 1 {
			fatal("pkg remove <name>")
		}
		remove(args[0])
	// ---------- transactions, rollback, history, repos ----------
	case "rollback":
		txnRollbackLast()
	case "history":
		txnHistory()
	case "verify":
		if len(args) != 1 {
			fatal("pkg verify <name>")
		}
		txnVerify(args[0])
	case "repo":
		repoCmd(args)
	case "fixpaths":
		fixpaths()
	case "shims":
		writeShims()
	case "upgrade":
		upgrade(args)
	case "outdated":
		outdated()
	case "search":
		if len(args) != 1 {
			fatal("pkg search <pattern>")
		}
		list(args)
	case "cache":
		cacheInfo()
	case "clean":
		cleanCache()
	case "selftest":
		selftest()
	default:
		usage()
	}
}

func usage() {
	fmt.Fprint(os.Stderr, `usage: pkg <command> [args]
  update            refresh package index
  install <pkg...>  install packages with dependencies (transactional)
  list [pattern]    list available packages
  search <pattern>  same as list
  installed         list installed packages
  info <pkg>        package details
  remove <pkg>      remove package (uses manifest)
  rollback          undo the last install/remove transaction
  history           journal of install/remove/rollback ops
  verify <pkg>      check installed files against sha256 manifest
  repo [add|use|list] manage package sources
  fixpaths          rewrite legacy cwd paths to absolute env paths
  shims             regenerate runtime/bin launchers for installed packages
  upgrade [pkg...]  update index & upgrade installed packages
  outdated          list installed packages with newer versions
  cache             show cache size
  clean             delete cached .deb archives
  selftest          verify install integrity
`)
	os.Exit(2)
}

func fatal(f string, a ...interface{}) {
	fmt.Fprintf(os.Stderr, "pkg: "+f+"\n", a...)
	os.Exit(1)
}

func envOr(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

// ---------- index ----------

func update() {
	fmt.Println("Обновление индекса пакетов…")
	body := fetch(repo)
	os.MkdirAll(filepath.Join(home, metaDir), 0o755)
	if err := os.WriteFile(filepath.Join(home, metaDir, "Packages"), body, 0o644); err != nil {
		fatal("не удалось записать индекс: %v", err)
	}
	n := len(parsePackages(body))
	fmt.Printf("Готово: %d пакетов доступно.\n", n)
}

func loadIndex() []Pkg {
	data, err := os.ReadFile(filepath.Join(home, metaDir, "Packages"))
	if err != nil {
		fmt.Println("Индекс не найден — выполняю pkg update…")
		update()
		data, err = os.ReadFile(filepath.Join(home, metaDir, "Packages"))
		if err != nil {
			fatal("индекс недоступен: %v", err)
		}
	}
	return parsePackages(data)
}

func parsePackages(data []byte) []Pkg {
	var out []Pkg
	var cur *Pkg
	flush := func() {
		if cur != nil && cur.Name != "" {
			out = append(out, *cur)
		}
	}
	for _, line := range strings.Split(string(data), "\n") {
		line = strings.TrimRight(line, "\r")
		switch {
		case strings.HasPrefix(line, "Package: "):
			flush()
			cur = &Pkg{Name: line[9:]}
		case cur == nil:
			continue
		case strings.HasPrefix(line, "Version: "):
			cur.Version = line[9:]
		case strings.HasPrefix(line, "Filename: "):
			cur.Filename = line[10:]
		case strings.HasPrefix(line, "Depends: "):
			cur.Deps = line[9:]
		case strings.HasPrefix(line, "SHA256: "):
			cur.SHA256 = line[8:]
		case strings.HasPrefix(line, "Size: "):
			cur.Size = line[6:]
		case strings.HasPrefix(line, "Description: "):
			cur.Desc = line[13:]
		case line == "":
			flush()
			cur = nil
		}
	}
	flush()
	return out
}

func byName(pkgs []Pkg) map[string]Pkg {
	m := make(map[string]Pkg, len(pkgs))
	for _, p := range pkgs {
		m[p.Name] = p
	}
	return m
}

// specialSources are first-class packages that don't come from the
// apt index but from upstream distributors, verified by sha256:
// python — CPython build (astral-sh/python-build-standalone)
// They install into the same unified prefix as apt packages.
type special struct {
	name, version, url, sha256, strip string
	deps []string // apt packages installed first (e.g. gcc-libs for libstdc++)
}

var specials = map[string]special{
	"nodejs": {
		name:    "nodejs",
		version: "26.15.1",
		url:     "https://nodejs.org/dist/v26.15.1/node-v26.15.1-linux-arm64.tar.xz",
		sha256:  "47740c479c839dec174bfffccda8207540211c4d33031759fa168472f2fa6420",
		strip:   "node-v26.15.1-linux-arm64/",
		deps:    []string{"glibc", "gcc-libs-glibc"}, // NSS/DNS core + libstdc++/libatomic for node
	},
	"python": {
		name:    "python",
		version: "3.13.18",
		url:     "https://github.com/astral-sh/python-build-standalone/releases/download/20261215/cpython-3.13.18%2B20261215-aarch64-unknown-linux-gnu-install_only.tar.gz",
		sha256:  "afa942232391bfac4d2be350fc27cb5d9cff324ec3f1e6c512d7d3d9d59d8737",
		strip:   "python/",
	},
}

func isSpecial(name string) (special, bool) {
	s, ok := specials[name]
	return s, ok
}

// extraDeps closes gaps where the repo's Depends metadata is thinner
// than reality (Recommends-level deps that are actually dlopen'd or
// NEEDED at load time, e.g. curl links libzstd but doesn't list it).
var extraDeps = map[string][]string{
	"libcurl-glibc": {"zstd-glibc"},
	"curl-glibc":    {"zstd-glibc"},
}

func depNames(deps string) []string {
	var out []string
	for _, group := range strings.Split(deps, ",") {
		group = strings.TrimSpace(group)
		if group == "" {
			continue
		}
		first := strings.TrimSpace(strings.SplitN(group, "|", 2)[0])
		name := strings.Fields(first)[0]
		out = append(out, name)
	}
	return out
}

// ---------- install ----------

// isInstalled: has a .installed stamp (apt or special package)
func isInstalled(name string) bool {
	_, err := os.Stat(filepath.Join(home, metaDir, name, ".installed"))
	return err == nil
}

// pick returns the apt index entry for name (fatal if absent)
func pick(name string) Pkg {
	pkgs := byName(loadIndex())
	p, ok := pkgs[name]
	if !ok {
		fatal("пакет-зависимость не найден в индексе: %s", name)
	}
	return p
}

func install(names []string) {
	pkgs := byName(loadIndex())
	// names may contain special (non-index) packages; validate them here
	for _, n := range names {
		if _, ok := pkgs[n]; !ok {
			if _, isSp := specials[n]; !isSp {
				fatal("пакет не найден: %s (pkg update / pkg list)", n)
			}
		}
	}
	order := []string{}
	seen := map[string]bool{}
	resolved := map[string]bool{}
	var visit func(string) error
	visit = func(name string) error {
		if resolved[name] {
			return nil
		}
		if seen[name] {
			return nil // cycle — fine for installation order
		}
		seen[name] = true
		p, ok := pkgs[name]
		if !ok {
			if _, isSp := specials[name]; isSp {
				resolved[name] = true
				order = append(order, name)
				return nil
			}
			return fmt.Errorf("пакет не найден: %s", name)
		}
		deps := depNames(p.Deps)
		deps = append(deps, extraDeps[name]...)
		for _, d := range deps {
			if _, ok := pkgs[d]; !ok {
				continue // virtual/unknown — skip silently
			}
			if err := visit(d); err != nil {
				return err
			}
		}
		resolved[name] = true
		order = append(order, name)
		return nil
	}
	for _, n := range names {
		if err := visit(n); err != nil {
			fatal("%v", err)
		}
	}
	explicit := map[string]bool{}
	for _, n := range names {
		explicit[n] = true
	}
	todo := []string{}
	for _, n := range order {
		if _, isSp := specials[n]; isSp {
			continue // handled separately below
		}
		stamp := filepath.Join(home, metaDir, n, ".installed")
		if _, err := os.Stat(stamp); err == nil && !explicit[n] && !explicitReinstall {
			continue
		}
		todo = append(todo, n)
	}
	// special packages (python from upstream builds)
	var specialTodo []string
	for _, n := range names {
		if _, isSp := specials[n]; isSp {
			stamp := filepath.Join(home, metaDir, n, ".installed")
			if _, err := os.Stat(stamp); err != nil || explicitReinstall {
				specialTodo = append(specialTodo, n)
			}
		}
	}
	if len(todo) == 0 && len(specialTodo) == 0 {
		fmt.Println("Всё уже установлено.")
		writeShims() // refresh launchers (e.g. new npm/npx style)
		return
	}
	fmt.Printf("Установка (%d пакетов): %s\n", len(todo), strings.Join(todo, " "))
	for _, name := range todo {
		installOne(pkgs[name])
	}
	for _, name := range specialTodo {
		installSpecial(specials[name])
	}
	writeShims()
	fmt.Println("Готово.")
}

// installSpecial installs a first-class upstream package (e.g. python
// from python-build-standalone) into the unified prefix.
func installSpecial(s special) {
	fmt.Printf("— %s %s (special)\n", s.name, s.version)
	// first-class packages may need apt deps (node needs
	// libstdc++/libatomic from gcc-libs-glibc)
	for _, dep := range s.deps {
		if !isInstalled(dep) {
			installOne(pick(dep))
		}
	}
	data := fetchCached(s.url, s.sha256)
	sum := fmt.Sprintf("%x", sha256.Sum256(data))
	if s.sha256 != "" && !strings.EqualFold(sum, s.sha256) {
		fatal("sha256 mismatch для %s: ожидался %s, получен %s", s.name, s.sha256, sum)
	}
	// unpack tar.gz|tar.xz with strip prefix into staging, then move
	// with the ELF rewrite into the unified prefix. xz decompression
	// shells out to the xz applet (host: xz; device: busybox xz).
	var payload []byte
	if bytes.HasPrefix(data, []byte("\xfd7zXZ\x00")) {
		var err error
		payload, err = decompressXZ(data)
		if err != nil {
			fatal("xz %s: %v", s.name, err)
		}
	} else {
		gz, err := gzip.NewReader(bytes.NewReader(data))
		if err != nil {
			fatal("gzip %s: %v", s.name, err)
		}
		payload, err = io.ReadAll(gz)
		if err != nil {
			fatal("gzip read %s: %v", s.name, err)
		}
	}
	tr := tar.NewReader(bytes.NewReader(payload))
	// hardlink dedup: tar stores N identical files as 1 content entry
	// + (N-1) hardlink entries; on extraction we track content-identical
	// writes so a 200 MB git-core doesn't balloon to 3 GB of copies
	seen := map[string]string{} // content-hash -> first written path
	var written []string
	prefix := filepath.Join(home, markerDir)
	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			fatal("tar %s: %v", s.name, err)
		}
		name := filepath.Clean(hdr.Name)
		if s.strip != "" {
			if !strings.HasPrefix(name, s.strip) {
				continue
			}
			name = strings.TrimPrefix(name, s.strip)
		}
		if name == "" || strings.HasPrefix(name, "..") || filepath.IsAbs(name) {
			continue
		}
		target := filepath.Join(prefix, name)
		switch hdr.Typeflag {
		case tar.TypeDir:
			os.MkdirAll(target, 0o755)
		case tar.TypeSymlink:
			os.MkdirAll(filepath.Dir(target), 0o755)
			os.Remove(target)
			os.Symlink(hdr.Linkname, target)
		case tar.TypeReg:
			os.MkdirAll(filepath.Dir(target), 0o755)
			buf, err := io.ReadAll(tr)
			if err != nil {
				fatal("чтение %s: %v", name, err)
			}
			if len(buf) > 4 && bytes.Equal(buf[:4], []byte("\x7fELF")) {
				buf = rewriteELF(buf)
			} else if looksLikeScript(buf) {
				buf = fixShebang(buf, name)
			}
			// hardlink dedup: identical content already written? link it
			if len(buf) >= 65536 {
				h := fmt.Sprintf("%x", sha256.Sum256(buf))
				if first, ok := seen[h]; ok {
					os.Remove(target)
					if os.Link(first, target) == nil {
						written = append(written, target)
						continue
					}
					// link failed (cross-fs?) — fall through to write
				} else {
					seen[h] = target
				}
			}
			mode := os.FileMode(hdr.Mode) & 0o777
			if mode&0o100 == 0 && hdr.Mode&0o100 != 0 {
				mode |= 0o100
			}
			os.WriteFile(target, buf, mode)
		}
	}
	os.MkdirAll(filepath.Join(home, metaDir, s.name), 0o755)
	os.WriteFile(filepath.Join(home, metaDir, s.name, ".installed"),
		[]byte(s.version+"\n"+sum+"\n"), 0o644)
	if len(written) > 0 {
		os.WriteFile(filepath.Join(home, metaDir, s.name, ".manifest"),
			[]byte(strings.Join(written, "\n")+"\n"), 0o644)
	}
}

func installOne(p Pkg) []string {
	fmt.Printf("— %s %s\n", p.Name, p.Version)
	base := "https://packages.termux.dev/apt/termux-glibc/" + p.Filename
	deb := fetchCached(base, p.SHA256)
	if p.SHA256 != "" {
		sum := fmt.Sprintf("%x", sha256.Sum256(deb))
		if !strings.EqualFold(sum, p.SHA256) {
			fatal("sha256 mismatch для %s", p.Name)
		}
	}
	// transactional install — unpack into the stage dir first, the
	// live tree only changes on the flip. The
	// stage root mirrors the live layout, so a flip is plain renames.
	stamp := timeStamp(time.Now())
	stageRoot := filepath.Join(stageDir(), stamp, p.Name) // = "fake home"
	os.RemoveAll(stageRoot)
	defer os.RemoveAll(filepath.Join(stageDir(), stamp)) // best-effort
	files, err := unpackDebTo(deb, filepath.Join(stageRoot, markerDir))
	if err != nil {
		journalAppend(txnEntry{Op: "install", Pkgs: []string{p.Name}, Time: time.Now(),
			Status: "failed", Err: err.Error()})
		fatal("распаковка %s: %v", p.Name, err)
	}
	// manifest entries are HOME-relative (stage layout == home)
	relFiles := make([]string, len(files))
	for i, f := range files {
		rel, rerr := filepath.Rel(stageRoot, f)
		if rerr != nil {
			rel = f
		}
		relFiles[i] = rel
	}
	added, changed, err := txnFlip(stamp, stageRoot)
	if err != nil {
		journalAppend(txnEntry{Op: "install", Pkgs: []string{p.Name}, Time: time.Now(),
			Status: "failed", Err: err.Error()})
		fatal("установка %s: %v (жилое дерево не тронуто)", p.Name, err)
	}
	journalAppend(txnEntry{Op: "install", Pkgs: []string{p.Name}, Time: time.Now(),
		Status: "ok", Added: added, Changed: changed})
	// manifest: every file this package (re)installed — used by remove;
	// .manifest2 carries per-file sha256 for `pkg verify`. Both
	// use HOME-relative paths now (the stage layout mirrors home).
	os.MkdirAll(filepath.Join(home, metaDir, p.Name), 0o755)
	os.WriteFile(filepath.Join(home, metaDir, p.Name, ".installed"),
		[]byte(p.Version+"\n"+p.SHA256+"\n"), 0o644)
	if len(relFiles) > 0 {
		os.WriteFile(filepath.Join(home, metaDir, p.Name, ".manifest"),
			[]byte(strings.Join(relFiles, "\n")+"\n"), 0o644)
		os.WriteFile(filepath.Join(home, metaDir, p.Name, ".manifest2"),
			[]byte(manifest2(relFiles)), 0o644)
	}
	return relFiles
}

// manifest2 renders "relpath  sha256" lines for pkg verify.
func manifest2(files []string) string {
	var b strings.Builder
	for _, rel := range files {
		sum, err := fileSha256(filepath.Join(home, rel))
		if err != nil {
			continue
		}
		b.WriteString(rel)
		b.WriteString("  ")
		b.WriteString(sum)
		b.WriteByte('\n')
	}
	return b.String()
}

// unpackDeb extracts a .deb payload into the unified prefix, applying
// the termux->env path rewrite to every ELF on the way. Returns the
// list of files it wrote (for the package manifest).
func unpackDeb(deb []byte) ([]string, error) {
	// the live unpack keeps its old contract (used by specials)
	return unpackDebTo(deb, filepath.Join(home, markerDir))
}

// unpackDebTo extracts a .deb payload into the given root (the live
// prefix, or a transaction stage dir), applying the termux->env
// path rewrite to every ELF on the way. Returns the list of ABSOLUTE
// paths it wrote (for the package manifest).
func unpackDebTo(deb []byte, prefix string) ([]string, error) {
	payload, err := debPayload(deb)
	if err != nil {
		return nil, err
	}
	var written []string
	// hardlink dedup across the archive (see installSpecial's notes):
	// identical big files become hardlinks instead of disk-hogging copies
	seen := map[string]string{}
	var tr *tar.Reader
	switch {
	case payload[0] == 0xfd && bytes.HasPrefix(payload, []byte("\xfd7zXZ\x00")):
		xr, err := xz.NewReader(bytes.NewReader(payload))
		if err != nil {
			return nil, err
		}
		tr = tar.NewReader(xr)
	case payload[0] == 0x1f && payload[1] == 0x8b:
		gz, err := gzip.NewReader(bytes.NewReader(payload))
		if err != nil {
			return nil, err
		}
		tr = tar.NewReader(gz)
	default:
		tr = tar.NewReader(bytes.NewReader(payload))
	}
	// prefix comes in as a parameter (live tree or stage dir)
	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			return written, nil
		}
		if err != nil {
			return written, err
		}
		name := stripDebPath(filepath.Clean(hdr.Name))
		if name == "" || strings.HasPrefix(name, "..") || filepath.IsAbs(name) {
			continue
		}
		target := filepath.Join(prefix, name)
		switch hdr.Typeflag {
		case tar.TypeDir:
			os.MkdirAll(target, 0o755)
		case tar.TypeSymlink:
			os.MkdirAll(filepath.Dir(target), 0o755)
			os.Remove(target)
			link := hdr.Linkname
			// absolute symlinks into the termux prefix must follow the
			// same rewrite so they stay valid inside our tree
			if strings.HasPrefix(link, "/data/data/com.termux/files/usr/glibc/") {
				link = strings.TrimPrefix(link, "/data/data/com.termux/files/usr/glibc/")
			}
			os.Symlink(link, target)
		case tar.TypeLink:
			// hardlink to an earlier entry in the same archive
			// (git-core: 150+ helpers hardlinked to ../../bin/git).
			// Linkname may be ABSOLUTE (termux path — strip like any
			// other) or RELATIVE to this entry's directory — resolve
			// it against the original (pre-strip) entry path.
			src := ""
			if filepath.IsAbs(hdr.Linkname) || strings.HasPrefix(hdr.Linkname, "data/") {
				src = stripDebPath(filepath.Clean(hdr.Linkname))
			} else {
				origDir := filepath.Dir(filepath.Clean(hdr.Name))
				src = stripDebPath(filepath.Clean(filepath.Join(origDir, hdr.Linkname)))
			}
			if src == "" {
				continue
			}
			os.MkdirAll(filepath.Dir(target), 0o755)
			os.Remove(target)
			if os.Link(filepath.Join(prefix, src), target) == nil {
				written = append(written, target)
			} else if data, err := os.ReadFile(filepath.Join(prefix, src)); err == nil {
				// link target not written yet (out-of-order tar) — copy
				os.WriteFile(target, data, 0o755)
				written = append(written, target)
			}
		case tar.TypeReg:
			os.MkdirAll(filepath.Dir(target), 0o755)
			data, err := io.ReadAll(tr)
			if err != nil {
				return written, err
			}
			if len(data) > 4 && bytes.Equal(data[:4], []byte("\x7fELF")) {
				data = rewriteELF(data)
			} else if looksLikeScript(data) {
				data = fixShebang(data, name)
			}
			// hardlink dedup: big identical content -> hardlink
			if len(data) >= 65536 {
				h := fmt.Sprintf("%x", sha256.Sum256(data))
				if first, ok := seen[h]; ok {
					os.Remove(target)
					if os.Link(first, target) == nil {
						written = append(written, target)
						continue
					}
				} else {
					seen[h] = target
				}
			}
			mode := os.FileMode(hdr.Mode) & 0o777
			if mode&0o400 == 0 {
				mode |= 0o400
			}
			if mode&0o100 == 0 && hdr.Mode&0o100 != 0 {
				mode |= 0o100
			}
			os.WriteFile(target, data, mode)
			written = append(written, target)
		}
	}
}

// looksLikeScript: text file starting with #!
func looksLikeScript(data []byte) bool {
	return len(data) > 2 && data[0] == '#' && data[1] == '!'
}

// fixShebang rewrites termux shebangs (#!/data/data/com.termux/…)
// to the absolute env prefix; python scripts get /usr/bin/env style
// pointing at our shims.
func fixShebang(data []byte, name string) []byte {
	rest, hadNL := bytes.CutSuffix(data, []byte("\n"))
	_ = hadNL
	line := rest
	if i := bytes.IndexByte(rest, '\n'); i >= 0 {
		line = rest[:i]
	}
	s := string(line)
	switched := false
	for _, old := range []string{
		"/data/data/com.termux/files/usr/glibc/bin/",
		"/data/data/com.termux/files/usr/bin/",
		"/usr/bin/env ",
	} {
		if strings.HasPrefix(s, "#!"+old) {
			tail := strings.TrimPrefix(s, "#!"+old)
			// name of the interpreter, e.g. "python3" or "sh"
			interpreter := strings.Fields(tail)
			if len(interpreter) == 0 {
				break
			}
			s = "#!" + envPrefix + "/bin/" + interpreter[0]
			if len(interpreter) > 1 {
				s += " " + strings.Join(interpreter[1:], " ")
			}
			switched = true
			break
		}
	}
	if !switched {
		return data
	}
	return append([]byte(s), data[len(line):]...)
}

// rewriteELF replaces the hardwired termux prefix with the absolute
// env prefix, preserving byte length so offsets stay valid. Also
// migrates the legacy cwd-relative variant in place.
func rewriteELF(data []byte) []byte {
	out := data
	if bytes.Contains(out, rewriteOld) {
		out = bytes.ReplaceAll(out, rewriteOld, rewriteNew)
	}
	if bytes.Contains(out, v21Prefix) {
		out = bytes.ReplaceAll(out, v21Prefix, rewriteNew)
	}
	return out
}

func debPayload(deb []byte) ([]byte, error) {
	if len(deb) < 8 || string(deb[:8]) != "!<arch>\n" {
		return nil, fmt.Errorf("не ar-архив")
	}
	off := 8
	for off+60 <= len(deb) {
		hdr := deb[off : off+60]
		name := strings.TrimSpace(string(hdr[0:16]))
		var size int64
		fmt.Sscanf(strings.TrimSpace(string(hdr[48:58])), "%d", &size)
		start := off + 60
		end := start + int(size)
		if end > len(deb) {
			return nil, fmt.Errorf("битый ar-заголовок")
		}
		if strings.HasPrefix(name, "data.tar") {
			return deb[start:end], nil
		}
		off = end
		if end%2 == 1 {
			off++
		}
	}
	return nil, fmt.Errorf("data.tar не найден")
}

// stripPrefix is removed from every entry path inside the deb: deb
// files live under ./data/data/com.termux/files/usr/glibc/…, and the
// unified prefix maps that directly to $HOME/usr/glibc/….
var stripPrefix = "data/data/com.termux/files/usr/glibc/"

func stripDebPath(name string) string {
	if strings.HasPrefix(name, "./") {
		name = name[2:]
	}
	if strings.HasPrefix(name, stripPrefix) {
		return name[len(stripPrefix):]
	}
	// some packages also ship ./data/data/com.termux/files/usr/
	// (non-glibc multilib); keep those out of our prefix
	if strings.HasPrefix(name, "data/data/com.termux/files/usr/") {
		return ""
	}
	if strings.HasPrefix(name, "data/data/com.termux/files/") {
		return ""
	}
	return name
}

// writeShims creates runtime/bin/<cmd> launchers for the unified
// prefix: every executable in usr/glibc/bin gets a shim that execs it
// through libloader.so with the unified lib dir.
func writeShims() {
	binPath := filepath.Join(home, markerDir, "bin")
	shimDir := filepath.Join(home, binSubdir)
	os.MkdirAll(shimDir, 0o755)
	execs, err := os.ReadDir(binPath)
	if err != nil {
		return
	}
	n := 0
	for _, x := range execs {
		name := x.Name()
		if strings.HasPrefix(name, ".") || strings.HasSuffix(name, ".py") {
			continue
		}
		// core runtime tools are never shadowed: a package command
		// with the same name gets a "-gnu" suffix instead (e.g. the
		// bash-glibc package's bash -> bash-gnu), keeping our static
		// bash/busybox/go/pkg intact
		shimName := name
		if coreShims[name] {
			if !strings.HasSuffix(name, "-gnu") {
				shimName = name + "-gnu"
			}
		}
		shim := filepath.Join(shimDir, shimName)
		// python standalone builds hardwire /install as their prefix;
		// PYTHONHOME redirects them to the unified prefix.
		envLine := ""
		if strings.HasPrefix(name, "python") || strings.HasPrefix(name, "pip") || strings.HasPrefix(name, "idle") || strings.HasPrefix(name, "pydoc") {
			envLine = "export PYTHONHOME=\"$G/usr/glibc\"\n"
		}
		var body string
		if name == "npm" || name == "npx" || name == "corepack" {
			// node-based CLI tools: run the JS entry through node
			cli := "npm-cli.js"
			if name == "npx" {
				cli = "npx-cli.js"
			} else if name == "corepack" {
				cli = "corepack.js"
			}
			body = fmt.Sprintf(`#!/system/bin/sh
# autogenerated by pkg — launcher for %s (node script)
G="$(cd "$(dirname "$0")/../.." && pwd)"
exec "$G/runtime/bin/libloader.so" --library-path "$G/usr/glibc/lib":"$G/runtime/lib" "$G/usr/glibc/bin/node" "$G/usr/glibc/lib/node_modules/npm/bin/%s" "$@"
`, name, cli)
		} else {
			body = fmt.Sprintf(`#!/system/bin/sh
# autogenerated by pkg — launcher for %s
G="$(cd "$(dirname "$0")/../.." && pwd)"
%s
exec "$G/runtime/bin/libloader.so" --library-path "$G/usr/glibc/lib":"$G/runtime/lib" "$G/usr/glibc/bin/%s" "$@"
`, name, envLine, name)
		}
		// Remove any existing symlink (e.g. less -> busybox) before writing
		// so os.WriteFile never follows a symlink and clobbers its target.
		os.Remove(shim)
		os.WriteFile(shim, []byte(body), 0o755)
		os.Chmod(shim, 0o755)
		n++
	}
	if !quiet {
		fmt.Printf("Шимы обновлены: %d команд(ы) в runtime/bin\n", n)
	}
	ensureGlibcEtc()
}

// ensureGlibcEtc guarantees usr/glibc/etc/{resolv.conf,hosts,nsswitch.conf}
// are real regular files after package installs/removals. Termux glibc debs
// ship dangling symlinks into /data/data/com.termux/files/usr/etc/... which
// cause os.WriteFile to fail unless the symlink is unlinked first.
func ensureGlibcEtc() {
	etc := filepath.Join(home, markerDir, "etc")
	os.MkdirAll(etc, 0o755)
	ensureRealFile := func(name string, content []byte) {
		p := filepath.Join(etc, name)
		fi, lerr := os.Lstat(p)
		isSymlink := lerr == nil && fi.Mode()&os.ModeSymlink != 0
		if isSymlink {
			os.Remove(p)
		}
		if _, err := os.Stat(p); err != nil || isSymlink {
			os.WriteFile(p, content, 0o644)
		}
	}
	ensureRealFile("hosts", []byte("127.0.0.1 localhost\n::1 localhost\n"))
	ensureRealFile("nsswitch.conf", []byte("hosts: files dns\nnetworks: files\nprotocols: files\n"))
	resolvData := []byte("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
	if src, err := os.ReadFile(filepath.Join(home, "etc", "resolv.conf")); err == nil && len(src) > 0 {
		resolvData = src
	}
	ensureRealFile("resolv.conf", resolvData)
}

// ---------- queries ----------

func list(args []string) {
	pat := ""
	if len(args) > 0 {
		pat = args[0]
	}
	rx := regexp.MustCompile(`(?i)` + regexp.QuoteMeta(pat))
	for _, p := range loadIndex() {
		if pat == "" || rx.MatchString(p.Name) || rx.MatchString(p.Desc) {
			fmt.Printf("%-32s %-14s %s\n", p.Name, p.Version, first(p.Desc, 44))
		}
	}
}

func first(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n] + "…"
}

func installed() {
	root := filepath.Join(home, metaDir)
	entries, _ := os.ReadDir(root)
	for _, e := range entries {
		b, err := os.ReadFile(filepath.Join(root, e.Name(), ".installed"))
		if err == nil {
			fmt.Printf("%-32s %s\n", e.Name(), strings.SplitN(string(b), "\n", 2)[0])
		}
	}
}

func info(name string) {
	for _, p := range loadIndex() {
		if p.Name == name {
			fmt.Printf("Package : %s\nVersion : %s\nSize    : %s КБ\nDeps    : %s\nDesc    : %s\n",
				p.Name, p.Version, p.Size, p.Deps, p.Desc)
			return
		}
	}
	fatal("пакет не найден: %s (pkg update?)", name)
}

func remove(name string) {
	meta := filepath.Join(home, metaDir, name)
	if _, err := os.Stat(filepath.Join(meta, ".installed")); err != nil {
		fatal("не установлен: %s", name)
	}
	// per-file manifest — delete only files owned by this
	// package that no OTHER installed package also owns.
	owners := map[string]int{} // file -> number of owning packages
	root := filepath.Join(home, metaDir)
	entries, _ := os.ReadDir(root)
	for _, e := range entries {
		man := filepath.Join(root, e.Name(), ".manifest")
		if e.Name() == name {
			continue
		}
		if _, err := os.Stat(filepath.Join(root, e.Name(), ".installed")); err != nil {
			continue // not installed
		}
		data, err := os.ReadFile(man)
		if err != nil {
			continue
		}
		for _, line := range strings.Split(string(data), "\n") {
			if line != "" {
				owners[line]++
			}
		}
	}
	removedFiles := 0
	if data, err := os.ReadFile(filepath.Join(meta, ".manifest")); err == nil {
		for _, line := range strings.Split(string(data), "\n") {
			if line == "" || owners[line] > 0 {
				continue
			}
			if os.Remove(line) == nil {
				removedFiles++
			}
		}
	}
	os.RemoveAll(meta)
	writeShims()
	fmt.Printf("Удалено: %s (%d файлов; общие с другими пакетами оставлены)\n", name, removedFiles)
}

// ---------- fixpaths ----------

// fixpaths migrates a legacy install: every ELF under usr/glibc and
// every script shebang that still references the legacy cwd-relative
// prefix (or the raw termux prefix) is rewritten to the current absolute
// env prefix. Safe to run any time; reports what it did.
func fixpaths() {
	prefix := filepath.Join(home, markerDir)
	elFiles, elPatched := 0, 0
	shPatched := 0
	filepath.Walk(prefix, func(path string, info os.FileInfo, err error) error {
		if err != nil || info.IsDir() {
			return nil
		}
		elFiles++
		data, err := os.ReadFile(path)
		if err != nil {
			return nil
		}
		if len(data) > 4 && bytes.Equal(data[:4], []byte("\x7fELF")) {
			if bytes.Contains(data, v21Prefix) || bytes.Contains(data, rewriteOld) {
				os.WriteFile(path, rewriteELF(data), info.Mode().Perm())
				elPatched++
			}
			return nil
		}
		if looksLikeScript(data) && (bytes.Contains(data, v21Prefix) || bytes.Contains(data, rewriteOld)) {
			fixed := fixShebang(data, path)
			if !bytes.Equal(fixed, data) {
				os.WriteFile(path, fixed, info.Mode().Perm())
				shPatched++
			}
		}
		return nil
	})
	fmt.Printf("fixpaths: просмотрено %d файлов, перепатчено ELF: %d, скриптов: %d\n",
		elFiles, elPatched, shPatched)
}

// ---------- upgrade ----------

// outdated lists installed packages that the fresh index offers in a
// newer version (special packages compare their pinned version).
func outdated() {
	pkgs := byName(loadIndex())
	rows := 0
	for _, name := range installedNames() {
		if s, ok := specials[name]; ok {
			stamp := filepath.Join(home, metaDir, name, ".installed")
			b, err := os.ReadFile(stamp)
			if err != nil {
				continue
			}
			cur := firstLine(string(b))
			if cur != "" && cur != s.version {
				fmt.Printf("%-24s %-14s -> %s (special)\n", name, cur, s.version)
				rows++
			}
			continue
		}
		p, ok := pkgs[name]
		if !ok {
			continue
		}
		cur := installedVersion(name)
		if cur != "" && cur != p.Version {
			fmt.Printf("%-24s %-14s -> %s\n", name, cur, p.Version)
			rows++
		}
	}
	fmt.Printf("Всего устаревших: %d\n", rows)
}

// upgrade refreshes the index and reinstalls outdated packages (or
// every installed one with -a / no arguments and no package filter).
func upgrade(args []string) {
	fmt.Println("Обновление индекса…")
	update()
	pkgs := byName(loadIndex())
	all := len(args) == 0
	var todo []string
	for _, name := range installedNames() {
		if _, isSp := specials[name]; isSp {
			if all || has(name, args) {
				stamp := filepath.Join(home, metaDir, name, ".installed")
				b, err := os.ReadFile(stamp)
				if err == nil {
					cur := firstLine(string(b))
					if cur != specials[name].version {
						todo = append(todo, name)
					}
				}
			}
			continue
		}
		p, ok := pkgs[name]
		if !ok {
			continue
		}
		if all || has(name, args) {
			if installedVersion(name) != p.Version {
				todo = append(todo, name)
			}
		}
	}
	if len(todo) == 0 {
		fmt.Println("Всё актуально.")
		return
	}
	fmt.Printf("Обновление (%d): %s\n", len(todo), strings.Join(todo, " "))
	explicitReinstall = true
	install(todo)
}

func has(name string, list []string) bool {
	for _, x := range list {
		if x == name {
			return true
		}
	}
	return false
}

// installedNames: every package dir with a .installed stamp
func installedNames() []string {
	var out []string
	entries, _ := os.ReadDir(filepath.Join(home, metaDir))
	for _, e := range entries {
		if _, err := os.Stat(filepath.Join(home, metaDir, e.Name(), ".installed")); err == nil {
			out = append(out, e.Name())
		}
	}
	return out
}

// firstLine: the version line of a stamp file
func firstLine(s string) string {
	return strings.SplitN(strings.TrimSpace(s), "\n", 2)[0]
}

// installedVersion: first line of the .installed stamp
func installedVersion(name string) string {
	b, err := os.ReadFile(filepath.Join(home, metaDir, name, ".installed"))
	if err != nil {
		return ""
	}
	line := strings.SplitN(strings.TrimSpace(string(b)), "\n", 2)[0]
	return line
}

// ---------- cache ----------

func cacheDirSize() int64 {
	var total int64
	filepath.Walk(filepath.Join(home, cacheDir), func(path string, info os.FileInfo, err error) error {
		if err == nil && !info.IsDir() {
			total += info.Size()
		}
		return nil
	})
	return total
}

func cacheInfo() {
	if _, err := os.Stat(filepath.Join(home, cacheDir)); err != nil {
		fmt.Println("Кэш пуст.")
		return
	}
	fmt.Printf("Кэш пакетов: %.1f МБ (%s)\n",
		float64(cacheDirSize())/1048576, filepath.Join(home, cacheDir))
}

func cleanCache() {
	n, _ := os.ReadDir(filepath.Join(home, cacheDir))
	if err := os.RemoveAll(filepath.Join(home, cacheDir)); err != nil {
		fatal("clean: %v", err)
	}
	fmt.Printf("Кэш очищен (%d архивов).\n", len(n))
}

// ---------- selftest ----------

func selftest() {
	ok := true
	if _, err := os.Stat(filepath.Join(home, metaDir, "Packages")); err != nil {
		fmt.Println("FAIL: индекс не скачан (pkg update)")
		ok = false
	} else {
		fmt.Println("OK: индекс пакетов на месте")
	}
	loader := filepath.Join(home, binSubdir, "libloader.so")
	if _, err := os.Stat(loader); err != nil {
		fmt.Println("FAIL: libloader.so отсутствует")
		ok = false
	} else {
		fmt.Println("OK: glibc-загрузчик на месте")
	}
	etc := filepath.Join(home, "usr/glibc/etc")
	for _, f := range []string{"resolv.conf", "nsswitch.conf", "hosts"} {
		if _, err := os.Stat(filepath.Join(etc, f)); err != nil {
			fmt.Printf("FAIL: usr/glibc/etc/%s отсутствует\n", f)
			ok = false
		} else {
			fmt.Printf("OK: usr/glibc/etc/%s\n", f)
		}
	}
	root := filepath.Join(home, metaDir)
	entries, _ := os.ReadDir(root)
	count := 0
	for _, e := range entries {
		if _, err := os.Stat(filepath.Join(root, e.Name(), ".installed")); err == nil {
			count++
		}
	}
	fmt.Printf("OK: установлено пакетов: %d\n", count)
	if !ok {
		os.Exit(1)
	}
}

// ---------- http ----------

// fetchCached downloads url into runtime/pkg/cache/<sha>.deb and
// returns its bytes; a cache hit skips the network. sha may be empty
// (then the URL hash names the file).
func fetchCached(url, sha string) []byte {
	if sha == "" {
		h := fmt.Sprintf("%x", sha256.Sum256([]byte(url)))
		sha = h
	}
	cachePath := filepath.Join(home, cacheDir, sha+".deb")
	if data, err := os.ReadFile(cachePath); err == nil {
		// verify it's not truncated garbage
		if sum := fmt.Sprintf("%x", sha256.Sum256(data)); strings.EqualFold(sum, sha) {
			return data
		}
		os.Remove(cachePath)
	}
	data := fetch(url)
	os.MkdirAll(filepath.Join(home, cacheDir), 0o755)
	os.WriteFile(cachePath, data, 0o644)
	return data
}

// decompressXZ decodes .xz bytes using pure-Go xz (no external xz/busybox,
// avoiding Android 16 seccomp SIGSYS and missing toybox xz).
func decompressXZ(data []byte) ([]byte, error) {
	xr, err := xz.NewReader(bytes.NewReader(data))
	if err != nil {
		return nil, err
	}
	return io.ReadAll(xr)
}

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
	if h := os.Getenv("HOME"); h != "" {
		paths = append(paths,
			filepath.Join(h, "etc", "resolv.conf"),
			filepath.Join(h, "runtime", "etc", "resolv.conf"),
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

func fetch(url string) []byte {
	transport := &http.Transport{
		Proxy:               http.ProxyFromEnvironment,
		DialContext:         androidDialContext(15 * time.Second),
		TLSHandshakeTimeout: 30 * time.Second,
	}
	client := &http.Client{Transport: transport, Timeout: 300 * time.Second}
	var lastErr error
	for attempt := 1; attempt <= 3; attempt++ {
		resp, err := client.Get(url)
		if err != nil {
			lastErr = err
		} else if resp.StatusCode == 200 {
			b, err := io.ReadAll(resp.Body)
			resp.Body.Close()
			if err != nil {
				lastErr = err
			} else {
				return b
			}
		} else {
			lastErr = fmt.Errorf("HTTP %d", resp.StatusCode)
			resp.Body.Close()
		}
		if attempt < 3 {
			time.Sleep(time.Duration(attempt*attempt) * time.Second)
		}
	}
	fatal("скачивание %s: %v", url, lastErr)
	return nil
}
