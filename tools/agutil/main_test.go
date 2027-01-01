package main

import (
	"archive/zip"
	"os"
	"path/filepath"
	"testing"
)

func TestZipRoundtrip(t *testing.T) {
	dir := t.TempDir()
	sub := filepath.Join(dir, "sub")
	if err := os.MkdirAll(sub, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(sub, "hello.txt"), []byte("antigravity-v1"), 0o644); err != nil {
		t.Fatal(err)
	}
	outZip := filepath.Join(dir, "out.zip")
	oldWd, _ := os.Getwd()
	os.Chdir(dir)
	defer os.Chdir(oldWd)

	if rc := runZip([]string{"-rq", outZip, "sub"}); rc != 0 {
		t.Fatalf("runZip returned %d", rc)
	}
	r, err := zip.OpenReader(outZip)
	if err != nil {
		t.Fatalf("open zip: %v", err)
	}
	defer r.Close()
	found := false
	for _, f := range r.File {
		if f.Name == "sub/hello.txt" {
			found = true
		}
	}
	if !found {
		t.Fatalf("sub/hello.txt not found in archive")
	}
}

func TestTreeWalk(t *testing.T) {
	dir := t.TempDir()
	os.MkdirAll(filepath.Join(dir, "a", "b"), 0o755)
	os.WriteFile(filepath.Join(dir, "a", "file.txt"), []byte("hi"), 0o644)
	if rc := runTree([]string{"-L", "2", dir}); rc != 0 {
		t.Fatalf("runTree returned %d", rc)
	}
}

func TestRgSearch(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "sample.txt"), []byte("alpha\nbeta needle\ngamma\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if rc := runRg([]string{"needle", dir}); rc != 0 {
		t.Fatalf("expected match rc=0, got %d", rc)
	}
	if rc := runRg([]string{"missing_token", dir}); rc != 1 {
		t.Fatalf("expected no-match rc=1, got %d", rc)
	}
}

func TestJqPath(t *testing.T) {
	doc := map[string]any{
		"app": map[string]any{
			"items": []any{"first", "second"},
		},
	}
	val, ok := evalJqPath(doc, ".app.items[1]")
	if !ok || val != "second" {
		t.Fatalf("unexpected jq result: ok=%v val=%v", ok, val)
	}
}

func TestJqArrayIterationAndPipes(t *testing.T) {
	doc := map[string]any{
		"releases": []any{
			map[string]any{"tag": "v1.0"},
			map[string]any{"tag": "v1.1"},
			map[string]any{"tag": "v1.3"},
		},
	}

	got := evalJq(doc, ".releases[] | .tag")
	if len(got) != 3 || got[0] != "v1.0" || got[1] != "v1.1" || got[2] != "v1.3" {
		t.Fatalf("unexpected pipe iteration result: %#v", got)
	}

	got2 := evalJq(doc, ".releases[].tag")
	if len(got2) != 3 || got2[2] != "v1.3" {
		t.Fatalf("unexpected inline iteration result: %#v", got2)
	}

	lenRes := evalJq(doc, ".releases | length")
	if len(lenRes) != 1 || lenRes[0] != 3 {
		t.Fatalf("unexpected length result: %#v", lenRes)
	}
}
