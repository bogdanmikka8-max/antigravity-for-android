// agutil: pure-Go multicall utility providing Android-seccomp-safe
// implementations of `zip`, `tree`, `rg`, and `jq`.
package main

import (
	"archive/zip"
	"bufio"
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
)

func main() {
	cmd := filepath.Base(os.Args[0])
	args := os.Args[1:]
	if cmd == "agutil" {
		if len(args) == 0 {
			fmt.Fprintln(os.Stderr, "usage: agutil <zip|tree|rg|jq> [args...]")
			os.Exit(2)
		}
		cmd = args[0]
		args = args[1:]
	}
	switch cmd {
	case "zip":
		os.Exit(runZip(args))
	case "tree":
		os.Exit(runTree(args))
	case "rg":
		os.Exit(runRg(args))
	case "jq":
		os.Exit(runJq(args))
	default:
		fmt.Fprintf(os.Stderr, "agutil: unknown applet %q (supported: zip, tree, rg, jq)\n", cmd)
		os.Exit(2)
	}
}

// ----------------------------------------------------------------------- zip

func runZip(args []string) int {
	recursive := false
	quiet := false
	junkPaths := false
	method := zip.Deflate
	var pos []string

	for i := 0; i < len(args); i++ {
		a := args[i]
		if a == "--" {
			pos = append(pos, args[i+1:]...)
			break
		}
		if strings.HasPrefix(a, "-") && len(a) > 1 {
			for _, ch := range a[1:] {
				switch ch {
				case 'r':
					recursive = true
				case 'q':
					quiet = true
				case 'j':
					junkPaths = true
				case '0':
					method = zip.Store
				case '9':
					method = zip.Deflate
				case 'h':
					fmt.Fprintln(os.Stderr, "usage: zip [-rqj09] archive.zip path...")
					return 0
				}
			}
			continue
		}
		pos = append(pos, a)
	}

	if len(pos) < 2 {
		fmt.Fprintln(os.Stderr, "usage: zip [-rqj09] archive.zip path...")
		return 2
	}
	outPath := pos[0]
	inputs := pos[1:]

	tmpPath := outPath + ".tmp"
	f, err := os.OpenFile(tmpPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644)
	if err != nil {
		fmt.Fprintf(os.Stderr, "zip: %v\n", err)
		return 1
	}
	zw := zip.NewWriter(f)
	seen := map[string]bool{}
	var writeErr error

	addFile := func(diskPath, zipName string) error {
		zipName = filepath.ToSlash(strings.TrimPrefix(zipName, "./"))
		if junkPaths {
			zipName = filepath.Base(zipName)
		}
		if zipName == "" || zipName == "." || seen[zipName] {
			return nil
		}
		seen[zipName] = true
		info, err := os.Stat(diskPath)
		if err != nil {
			return err
		}
		hdr, err := zip.FileInfoHeader(info)
		if err != nil {
			return err
		}
		hdr.Name = zipName
		if info.IsDir() {
			if !strings.HasSuffix(hdr.Name, "/") {
				hdr.Name += "/"
			}
			_, err = zw.CreateHeader(hdr)
			return err
		}
		hdr.Method = method
		w, err := zw.CreateHeader(hdr)
		if err != nil {
			return err
		}
		src, err := os.Open(diskPath)
		if err != nil {
			return err
		}
		defer src.Close()
		if _, err := io.Copy(w, src); err != nil {
			return err
		}
		if !quiet {
			fmt.Printf("  adding: %s\n", zipName)
		}
		return nil
	}

	for _, inp := range inputs {
		info, err := os.Stat(inp)
		if err != nil {
			writeErr = err
			break
		}
		if info.IsDir() {
			if !recursive {
				writeErr = fmt.Errorf("%s is a directory (use -r)", inp)
				break
			}
			err = filepath.WalkDir(inp, func(p string, d os.DirEntry, err error) error {
				if err != nil {
					return err
				}
				if d.IsDir() {
					return addFile(p, p)
				}
				return addFile(p, p)
			})
			if err != nil {
				writeErr = err
				break
			}
		} else {
			if err := addFile(inp, inp); err != nil {
				writeErr = err
				break
			}
		}
	}

	if err := zw.Close(); err != nil && writeErr == nil {
		writeErr = err
	}
	if err := f.Close(); err != nil && writeErr == nil {
		writeErr = err
	}
	if writeErr != nil {
		os.Remove(tmpPath)
		fmt.Fprintf(os.Stderr, "zip: %v\n", writeErr)
		return 1
	}
	if err := os.Rename(tmpPath, outPath); err != nil {
		os.Remove(tmpPath)
		fmt.Fprintf(os.Stderr, "zip: %v\n", err)
		return 1
	}
	return 0
}

// ---------------------------------------------------------------------- tree

type treeOpts struct {
	showAll   bool
	dirsOnly  bool
	dirsFirst bool
	maxDepth  int
	ignore    []string
}

func runTree(args []string) int {
	opts := treeOpts{maxDepth: -1}
	var roots []string

	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-a":
			opts.showAll = true
		case a == "-d":
			opts.dirsOnly = true
		case a == "--dirsfirst":
			opts.dirsFirst = true
		case a == "-L" && i+1 < len(args):
			i++
			n, err := strconv.Atoi(args[i])
			if err != nil || n < 1 {
				fmt.Fprintf(os.Stderr, "tree: invalid level %q\n", args[i])
				return 2
			}
			opts.maxDepth = n
		case a == "-I" && i+1 < len(args):
			i++
			opts.ignore = append(opts.ignore, strings.Split(args[i], "|")...)
		case a == "-h" || a == "--help":
			fmt.Fprintln(os.Stderr, "usage: tree [-a] [-d] [-L level] [-I pattern] [--dirsfirst] [dir...]")
			return 0
		case strings.HasPrefix(a, "-"):
			// ignore unknown cosmetic flags gracefully
		default:
			roots = append(roots, a)
		}
	}
	if len(roots) == 0 {
		roots = []string{"."}
	}

	dirs, files := 0, 0
	for _, r := range roots {
		fmt.Println(r)
		walkTree(r, "", 1, opts, &dirs, &files)
	}
	fmt.Printf("\n%d directories, %d files\n", dirs, files)
	return 0
}

func walkTree(dir, prefix string, depth int, opts treeOpts, dirs, files *int) {
	if opts.maxDepth > 0 && depth > opts.maxDepth {
		return
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	var filtered []os.DirEntry
	for _, e := range entries {
		name := e.Name()
		if !opts.showAll && strings.HasPrefix(name, ".") {
			continue
		}
		if opts.dirsOnly && !e.IsDir() {
			continue
		}
		if matchesAny(name, opts.ignore) {
			continue
		}
		filtered = append(filtered, e)
	}
	sort.Slice(filtered, func(i, j int) bool {
		if opts.dirsFirst && filtered[i].IsDir() != filtered[j].IsDir() {
			return filtered[i].IsDir()
		}
		return filtered[i].Name() < filtered[j].Name()
	})
	for idx, e := range filtered {
		last := idx == len(filtered)-1
		branch := "├── "
		nextPrefix := prefix + "│   "
		if last {
			branch = "└── "
			nextPrefix = prefix + "    "
		}
		fmt.Printf("%s%s%s\n", prefix, branch, e.Name())
		if e.IsDir() {
			*dirs++
			walkTree(filepath.Join(dir, e.Name()), nextPrefix, depth+1, opts, dirs, files)
		} else {
			*files++
		}
	}
}

func matchesAny(name string, patterns []string) bool {
	for _, p := range patterns {
		if p == "" {
			continue
		}
		if ok, _ := filepath.Match(p, name); ok {
			return true
		}
	}
	return false
}

// ------------------------------------------------------------------------ rg

func runRg(args []string) int {
	ignoreCase := false
	smartCase := false
	fixedStrings := false
	filesWithMatches := false
	countOnly := false
	listFiles := false
	hidden := false
	lineNumbers := true
	var globs []string
	var pos []string

	for i := 0; i < len(args); i++ {
		a := args[i]
		if a == "--" {
			pos = append(pos, args[i+1:]...)
			break
		}
		switch {
		case a == "-h" || a == "--help":
			fmt.Fprintln(os.Stderr, "usage: rg [-iSFnlc] [--hidden] [--files] [-g glob] PATTERN [PATH...]")
			return 0
		case a == "-i" || a == "--ignore-case":
			ignoreCase = true
		case a == "-S" || a == "--smart-case":
			smartCase = true
		case a == "-F" || a == "--fixed-strings":
			fixedStrings = true
		case a == "-l" || a == "--files-with-matches":
			filesWithMatches = true
		case a == "-c" || a == "--count":
			countOnly = true
		case a == "-n" || a == "--line-number":
			lineNumbers = true
		case a == "-N" || a == "--no-line-number":
			lineNumbers = false
		case a == "--files":
			listFiles = true
		case a == "--hidden":
			hidden = true
		case (a == "-g" || a == "--glob") && i+1 < len(args):
			i++
			globs = append(globs, args[i])
		case strings.HasPrefix(a, "-g="):
			globs = append(globs, strings.TrimPrefix(a, "-g="))
		case strings.HasPrefix(a, "-") && len(a) > 1:
			for _, ch := range a[1:] {
				switch ch {
				case 'i':
					ignoreCase = true
				case 'S':
					smartCase = true
				case 'F':
					fixedStrings = true
				case 'l':
					filesWithMatches = true
				case 'c':
					countOnly = true
				case 'n':
					lineNumbers = true
				case 'N':
					lineNumbers = false
				}
			}
		default:
			pos = append(pos, a)
		}
	}

	var pattern string
	var paths []string
	if listFiles {
		paths = pos
	} else {
		if len(pos) == 0 {
			fmt.Fprintln(os.Stderr, "rg: missing search pattern")
			return 2
		}
		pattern = pos[0]
		paths = pos[1:]
	}
	if len(paths) == 0 {
		paths = []string{"."}
	}

	if smartCase && !ignoreCase && pattern == strings.ToLower(pattern) {
		ignoreCase = true
	}

	var re *regexp.Regexp
	if !listFiles {
		expr := pattern
		if fixedStrings {
			expr = regexp.QuoteMeta(expr)
		}
		if ignoreCase {
			expr = "(?i)" + expr
		}
		var err error
		re, err = regexp.Compile(expr)
		if err != nil {
			fmt.Fprintf(os.Stderr, "rg: invalid pattern: %v\n", err)
			return 2
		}
	}

	matchedAny := false
	for _, root := range paths {
		_ = filepath.WalkDir(root, func(p string, d os.DirEntry, err error) error {
			if err != nil {
				return nil
			}
			name := d.Name()
			if d.IsDir() {
				if p != root && !hidden && (strings.HasPrefix(name, ".") || name == "node_modules") {
					return filepath.SkipDir
				}
				return nil
			}
			if !hidden && strings.HasPrefix(name, ".") {
				return nil
			}
			if len(globs) > 0 && !matchesAny(name, globs) {
				return nil
			}
			if listFiles {
				fmt.Println(p)
				matchedAny = true
				return nil
			}
			data, err := os.ReadFile(p)
			if err != nil || bytes.IndexByte(data, 0) >= 0 {
				return nil
			}
			count := 0
			sc := bufio.NewScanner(bytes.NewReader(data))
			sc.Buffer(make([]byte, 64*1024), 4*1024*1024)
			lineNo := 0
			for sc.Scan() {
				lineNo++
				line := sc.Text()
				if re.MatchString(line) {
					matchedAny = true
					count++
					if filesWithMatches {
						fmt.Println(p)
						return nil
					}
					if !countOnly {
						if lineNumbers {
							fmt.Printf("%s:%d:%s\n", p, lineNo, line)
						} else {
							fmt.Printf("%s:%s\n", p, line)
						}
					}
				}
			}
			if countOnly && count > 0 {
				fmt.Printf("%s:%d\n", p, count)
			}
			return nil
		})
	}
	if matchedAny {
		return 0
	}
	return 1
}

// ------------------------------------------------------------------------ jq

func runJq(args []string) int {
	rawOutput := false
	compact := false
	filter := "."
	var files []string

	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "-h" || a == "--help":
			fmt.Fprintln(os.Stderr, "usage: jq [-rc] [filter] [file...]")
			return 0
		case a == "-r" || a == "--raw-output":
			rawOutput = true
		case a == "-c" || a == "--compact-output":
			compact = true
		case strings.HasPrefix(a, "-") && len(a) > 1:
			for _, ch := range a[1:] {
				if ch == 'r' {
					rawOutput = true
				} else if ch == 'c' {
					compact = true
				}
			}
		case filter == "." && (a == "." || strings.HasPrefix(a, ".")):
			filter = a
		default:
			files = append(files, a)
		}
	}

	readInput := func(r io.Reader) int {
		data, err := io.ReadAll(r)
		if err != nil {
			fmt.Fprintf(os.Stderr, "jq: %v\n", err)
			return 2
		}
		var doc any
		dec := json.NewDecoder(bytes.NewReader(data))
		dec.UseNumber()
		if err := dec.Decode(&doc); err != nil {
			fmt.Fprintf(os.Stderr, "jq: parse error: %v\n", err)
			return 4
		}
		val, ok := evalJqPath(doc, filter)
		if !ok {
			fmt.Println("null")
			return 0
		}
		if rawOutput {
			if s, isStr := val.(string); isStr {
				fmt.Println(s)
				return 0
			}
		}
		var out []byte
		if compact {
			out, err = json.Marshal(val)
		} else {
			out, err = json.MarshalIndent(val, "", "  ")
		}
		if err != nil {
			fmt.Fprintf(os.Stderr, "jq: %v\n", err)
			return 3
		}
		fmt.Println(string(out))
		return 0
	}

	if len(files) == 0 {
		return readInput(os.Stdin)
	}
	for _, path := range files {
		f, err := os.Open(path)
		if err != nil {
			fmt.Fprintf(os.Stderr, "jq: %v\n", err)
			return 2
		}
		rc := readInput(f)
		f.Close()
		if rc != 0 {
			return rc
		}
	}
	return 0
}

func evalJqPath(doc any, filter string) (any, bool) {
	if filter == "" || filter == "." {
		return doc, true
	}
	cur := doc
	parts := strings.Split(strings.TrimPrefix(filter, "."), ".")
	for _, p := range parts {
		if p == "" {
			continue
		}
		// Handle key[idx] or [idx]
		if br := strings.IndexByte(p, '['); br >= 0 && strings.HasSuffix(p, "]") {
			key := p[:br]
			idxStr := p[br+1 : len(p)-1]
			if key != "" {
				m, ok := cur.(map[string]any)
				if !ok {
					return nil, false
				}
				cur, ok = m[key]
				if !ok {
					return nil, false
				}
			}
			idx, err := strconv.Atoi(idxStr)
			if err != nil {
				return nil, false
			}
			arr, ok := cur.([]any)
			if !ok || idx < 0 || idx >= len(arr) {
				return nil, false
			}
			cur = arr[idx]
			continue
		}
		m, ok := cur.(map[string]any)
		if !ok {
			return nil, false
		}
		cur, ok = m[p]
		if !ok {
			return nil, false
		}
	}
	return cur, true
}
