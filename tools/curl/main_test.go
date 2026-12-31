package main

import (
	"reflect"
	"testing"
)

func TestParseArgsCombinedAndTrailing(t *testing.T) {
	// Exact invocation used by the Antigravity GitHub plugin gh launcher.
	opts, err := parseArgs([]string{
		"-fsSL",
		"https://github.com/cli/cli/releases/download/v2.103.3/gh_2.103.3_linux_arm64.tar.gz",
		"-o",
		"/tmp/gh.tar.gz",
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if !opts.fail || !opts.silent || !opts.showErr || !opts.follow {
		t.Fatalf("expected -fsSL flags true, got f=%v s=%v S=%v L=%v",
			opts.fail, opts.silent, opts.showErr, opts.follow)
	}
	if opts.out != "/tmp/gh.tar.gz" {
		t.Fatalf("out = %q, want /tmp/gh.tar.gz", opts.out)
	}
	if len(opts.urls) != 1 || opts.urls[0] != "https://github.com/cli/cli/releases/download/v2.103.3/gh_2.103.3_linux_arm64.tar.gz" {
		t.Fatalf("urls = %v", opts.urls)
	}
}

func TestParseArgsAttachedAndLong(t *testing.T) {
	opts, err := parseArgs([]string{
		"-sI",
		"-HAccept: application/json",
		"--header=X-Test: 1",
		"-o/tmp/out.bin",
		"--max-time", "15",
		"--retry", "3",
		"https://api.github.com/repos/foo/bar",
		"--include",
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if !opts.silent || !opts.head || !opts.include {
		t.Fatalf("expected silent/head/include true")
	}
	wantHeaders := []string{"Accept: application/json", "X-Test: 1"}
	if !reflect.DeepEqual(opts.headers, wantHeaders) {
		t.Fatalf("headers = %v, want %v", opts.headers, wantHeaders)
	}
	if opts.out != "/tmp/out.bin" {
		t.Fatalf("out = %q", opts.out)
	}
	if opts.timeoutSec != 15 || opts.retries != 3 {
		t.Fatalf("timeout=%v retries=%v", opts.timeoutSec, opts.retries)
	}
}
