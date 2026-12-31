# Contributing

Thank you for considering a contribution.

## Build prerequisites

- JDK 17
- Android SDK (platform 35, build-tools 34.0.0) — `ANDROID_HOME` set
- Go 1.27+ (cross-builds the static arm64 tool binaries)
- `patchelf` (sets `PT_INTERP`, `RPATH`, and `DT_NEEDED liblse_compat.so` on `language_server`)
- `qemu-user` (`qemu-aarch64`, optional locally — used in CI to smoke-test direct execution of the patched engine)
- Python 3 (for `patch_resolv.py` and `patch_glibc_paths.py`)
- ~300 MB disk for the fetched engine binary

```bash
scripts/fetch_core.sh                 # fetch + patch language_server (resolv.conf + patchelf)
scripts/build_tools.sh                # cross-build pkg/webdesk/dev/exeinfo/fetchpack/curl/awk/agutil (arm64)
python3 scripts/patch_glibc_paths.py  # rewrite termux-glibc paths to app sandbox
./gradlew assembleRelease             # app/build/outputs/apk/release/app-release.apk
```

CI runs the same steps (plus `go vet`, `go test`, and `qemu-aarch64` smoke test) on every push.

## Go tools tests

```bash
cd tools/pkg && go test ./...
cd tools/webdesk && go test ./...
cd tools/curl && go test ./...
cd tools/agutil && go test ./...
```

Please keep all tests and `go vet ./...` green; new behavior in `tools/` should include unit tests.
When updating only Go tools (without changing `language_server`), bump `want` in `CoreService.installRuntime()` while keeping `wantEngine` unchanged so devices take the fast ~1-2s incremental update path.

## Code style

- Java: plain Android / AppCompat / Material 3 / WebKit APIs, keeping APK dependencies minimal.
- Go: standard `gofmt` formatting, static `CGO_ENABLED=0` builds compatible with Android 16 seccomp.
- Comments explain *why*, not *what*.

## Release policy

- Every release updates documentation (`README.md`, `CHANGELOG.md`, `CONTRIBUTING.md`, `SECURITY.md`, `AGENTS.md`) and ships detailed Russian release notes in `docs/releases/<tag>.md`.
- Milestone versions (`v35`, `v40`, `v45`…) are major global updates.
