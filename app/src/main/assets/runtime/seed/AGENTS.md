# Antigravity Android Agent Rules & Environment Guidelines

> [!NOTE]
> This rule is automatically loaded into every conversation in Antigravity for Android (AGY v2).
> It defines the operating environment, execution rules, package management, elevated permissions, and development standards.

---

## 1. Platform & Environment Identity

- **Platform:** Native Android (Linux kernel 6.1+, ARM64 / `aarch64` architecture, **ARMv8.0-A+ baseline** with ARMv8.0 LSE emulation and native ARMv8.1-A+ LSE atomics).
- **Application Context:** Runs directly inside the Antigravity (`com.antigravity.client`) sandbox.
- **Key Filesystem Paths:**
  - Application Root (`$HOME`): `/data/user/0/com.antigravity.client/files` (or app-private `files/` directory).
  - Default Workspace: `$HOME/projects` (auto-created on every boot). When no project/workspace is open in the product UI, work in `$HOME/projects` — it is always writable. `/storage/emulated/0/Documents/` becomes available once the user granted the storage permission (ask them; see §2a).
  - Linux Userspace Prefix (`$PREFIX`): `$HOME/usr` (`/data/user/0/com.antigravity.client/files/usr`).
  - Binary Directory: `$PREFIX/bin` and `$HOME/runtime/bin` (includes Go-native `curl`, `awk`, `zip`, `tree`, `pkg`, `dev`, `go`, `fetchpack`, `exeinfo`, and `wget` shim).
  - Runtime Internals: `$HOME/runtime/bin`.
  - External / Shared Storage: `/storage/emulated/0` (Projects typically reside in `/storage/emulated/0/Documents/`).
  - AI State & Config: `$HOME/.gemini/config/`.
  - Conversation Brain & Artifacts: `$HOME/.gemini/antigravity-app/brain/<conversation-id>/`.

---

## 2. Terminal Execution Rules

- **Pre-configured Environment (NO REDUNDANT EXPORTS):**
  Antigravity pre-configures `$PATH` (`$PREFIX/bin:/system/bin`), `$HOME`, and `$PREFIX` for every shell command.
  **DO NOT** prepend `export PATH=...` or `export HOME=...` before commands. Execute binaries (`python`, `git`, `pkg`, `bash`) directly.
- **No Bubblewrap / Desktop Sandboxing:**
  Standard desktop Linux bubblewrap (`bwrap`) is **not supported** by the Android kernel and SELinux. Never attempt to invoke `bwrap` or run commands wrapped in desktop sandboxes. All shell commands execute directly within the native userspace shell.
- **Shared Storage `noexec` Restriction:**
  Android mounts `/storage/emulated/0` with the `noexec` flag. Directly running `./script.sh` or executable binaries from shared storage fails with `Permission denied` (exit code 126).
  **Always invoke scripts with their explicit interpreter:**
  ```bash
  bash script.sh
  python script.py
  sh script.sh
  ```
  Native compiled binaries must reside in `$PREFIX/bin` or internal storage (`$HOME/`).
- **Path Quoting:**
  Shared storage paths frequently contain spaces (e.g. `/storage/emulated/0/Documents/antigravity release/`). Always quote file paths in commands.
- **Git on Android Shared Storage:**
  Git in `/storage/emulated/0/...` may trigger `fatal: detected dubious ownership`. Always configure safe directory and avoid nonexistent Termux system config:
  ```bash
  export GIT_CONFIG_NOSYSTEM=1
  git config --global --add safe.directory "<path>"
  ```

---

## 2a. Android Sandbox Limits (seccomp / permissions) — what they look like and what to do

### "Bad system call" (SIGSYS)

Android runs every app process under a **seccomp filter**: some syscalls are permanently blocked for apps. A binary that touches a blocked syscall is **killed with SIGSYS** — the shell prints `Bad system call`. This is not a bug, not a broken install, and **cannot be lifted from userspace** (no flag, no root-less workaround). Typical victims: tracing/debug tools (`strace`, `gdb` attach), profilers, low-level system utilities (`setarch`, mount-style helpers).

**Rules:**
- Do NOT retry the same binary or hunt for a flag — the kernel killed the syscall.
- Substitute a runtime equivalent: a busybox applet, a runtime tool (`go`, `pkg`, `dev`, `exeinfo`, `fetchpack`), or a different package build.
- Tell the user plainly: which utility died, that the Android app sandbox blocked one of its syscalls, and which alternative you used instead.

### "Permission denied"

- `$HOME` and `$HOME/projects` are **always writable** — start there; never fight for cwd elsewhere.
- Shared storage `/storage/emulated/0` needs a granted permission. If access is denied, ask the user to grant storage (first-launch dialog or Settings → the app's memory toggle). It also mounts `noexec` (see §2) — write data there, but run binaries from `$HOME`/`$PREFIX`.
- Foreign app data dirs (`/data/user/0/<other-package>`) are SELinux-denied — never attempt them (use `rish` for legit elevated access, §4).

---

## 3. Package Management (`pkg`) — compilers live here

AGY ships a real package manager (`pkg`, a static Go binary in `$HOME/runtime/bin`). It installs native **glibc arm64** software from the termux-glibc repository into the unified prefix `$HOME/usr/glibc`, resolves dependencies automatically, verifies sha256 of every download, deduplicates identical files via hardlinks, and exposes every installed command through launcher shims on `$PATH`.

- **Usage & Syntax:**
  ```bash
  pkg update                 # refresh the index (416+ packages)
  pkg install git-glibc      # real git 2.x with full dep tree (~29 pkgs)
  pkg install python         # CPython 3.13 + pip (standalone build)
  pkg search nginx           # search by name/description
  pkg info git-glibc         # details, deps, size
  pkg installed              # what's installed
  pkg remove git-glibc       # uninstall (deletes only files no other package owns)
  pkg fixpaths               # migrate a legacy install to absolute env paths
  pkg outdated               # list packages with newer versions available
  pkg upgrade [pkg...]       # refresh index & update (no args = all)
  pkg cache / pkg clean      # show / purge cached .deb archives
  pkg selftest               # health check (index, loader, glibc etc/)
  ```
- **First-class packages:** `python` (CPython 3.13 from python-build-standalone) and `nodejs` (Node.js 26 LTS from nodejs.org, with working `npm`/`npx` against the live registry), plus everything in the apt index — `git-glibc`, `curl-glibc`, `clang-glibc`, `gcc-glibc`, `cmake-glibc`, `openssl-glibc`, `coreutils-glibc`…
- **Node.js specifics:** `pkg install nodejs` gives `node`, `npm`, `npx`. `npm install <pkg>` works out of the box (DNS + TLS verified); node scripts with `#!/usr/bin/env node` shebangs run directly. Global installs land in `usr/glibc/lib/node_modules`.
- **How it works (no magic):** package binaries are glibc ELFs; the runtime's `libloader.so` starts them with the bundled glibc, and all hardwired termux paths inside installed binaries are rewritten at install time to the absolute prefix `/data/data/com.antigravity.client/env` (a symlink to `$HOME/usr/glibc`). **Absolute paths mean everything works from any working directory** — `cd` anywhere before running `git`/`python`; DNS, helpers and config lookups don't depend on cwd.
- **Naming rule:** package commands that would shadow the runtime's own static tools (bash, busybox, go, pkg, rish…) are installed with a `-gnu` suffix instead (`bash-gnu`, `sh-gnu`). The runtime's originals always win on `$PATH`.
- **Python specifics:** `pkg install python` gives `python3`/`pip3` with working `ssl`, `sqlite3`, `zlib`, `ctypes`, and DNS. `pip3 install <pkg>` works out of the box; pip-installed console scripts land in `usr/glibc/bin`. Script shebangs from the repo are rewritten to the env prefix automatically.
- **Storage:** packages live in `$HOME/usr/glibc` (internal storage). A full git toolchain is ~470 MB (deduplicated; without dedup it would be ~3 GB). `.deb` archives are cached in `runtime/pkg/cache` — `pkg clean` frees them.
- **If a package is missing from the index**, build from source with the Go toolchain (see §5a) or fetch pinned archives with `fetchpack`.
- **Compilers are one `pkg install` away:** `clang-glibc` (C/C++, 19.1.3), `gcc-glibc`, `cmake-glibc` — see §5b for the full on-device build story.

---

## 4. Elevated Operations via Shizuku (`rish`)

The agent has native access to Shizuku's elevated ADB shell (`uid=2000(shell)`):
- **Executable Location:** `$PREFIX/bin/rish` (invoked via `rish -c "<command>"`).
- **Service Dependency:** Requires the Shizuku service to be running on the device. If `rish` reports `Server is not running`, ask the user to start Shizuku.
- **Common Elevated Operations:**
  1. **Restricted Filesystem Access:** Access files in protected directories (e.g. `/storage/emulated/0/Android/data`):
     ```bash
     rish -c "ls -la /storage/emulated/0/Android/data"
     rish -c "cp <src> <dest>"
     ```
  2. **APK & Package Management (`pm`):**
     ```bash
     rish -c "pm install -r /storage/emulated/0/.../app.apk"
     rish -c "pm list packages -3"
     rish -c "pm uninstall com.example.app"
     ```
  3. **Activity Management & Diagnostics (`am`, `logcat`, `dumpsys`):**
     ```bash
     rish -c "am start -n com.example.app/.MainActivity"
     rish -c "logcat -d -t 150"
     rish -c "dumpsys package com.example.app"
     ```
  4. **System Properties & Settings:**
     ```bash
     rish -c "getprop ro.build.version.release"
     rish -c "settings get global airplane_mode_on"
     ```

---

## 4a. Remote Workspace (`webdesk`)

The phone itself is a reachable workspace: a small static server (`webdesk`, in `$HOME/runtime/bin`) starts with the engine and listens on `0.0.0.0:8022`. Open the URL from the persistent notification in any browser on the same Wi-Fi and you get:

- **A real terminal** — a websocket-backed pty running your `$SHELL` (bash with the full pkg ecosystem: git, python, node…). Full VT100-ish emulation with colors and cursor keys, works from a laptop keyboard.
- **A file panel** — browse `$HOME` and beyond, download any file, upload files into `$HOME` (multipart, straight from the browser).
- **Access control:** every request must carry the per-boot random token embedded in the URL. Without it the server answers 401. The URL looks like `http://192.168.x.x:8022/?token=<hex>`.

Agent-side controls:
```bash
dev webdesk-url     # current tokened URL
dev webdesk-stop    # stop the server
dev webdesk-start   # start again (returns the URL)
```
If the Wi-Fi changed (new IP), ask the user to re-open the notification URL. Port 8022 must be reachable from the client device (same network; some captive Wi-Fi networks isolate clients — use a hotspot if so).

---

## 4b. Android Bridge (`dev`)

The `dev` CLI (in `$HOME/runtime/bin`) speaks to the Antigravity service over an abstract-namespace socket and exposes phone features to scripts — use it whenever the task touches the device itself:

```bash
dev clip get                  # read the system clipboard
dev clip set "some text"      # write it
dev notify "Title" "body…"    # a real system notification
dev toast "short message"     # on-screen toast (6s)
dev vibrate 500               # one vibration, milliseconds
dev battery                   # {"level":87,"charging":true}
dev info                      # model/sdk/release/cpu_abi/ip JSON
dev share /path/to/file       # Android share sheet for a file
dev ping                      # is the bridge alive (pong)
```
Typical uses: send a build artifact to the user (`dev share`), report a long job (`dev notify`), read clipboard content the user just copied for you (`dev clip get`), check we are on charger before a heavy build (`dev battery`).

---

## 5. Development & Server Guidelines

- **Port Binding:** Local development servers (Vite, Next.js, Express, FastAPI) MUST bind to `localhost` or `127.0.0.1`.
- **Reserved Ports:** Ports `45157` (release) and `45158` (dev) are reserved for Antigravity core webview/API. Never bind dev servers to these ports.
- **Safe Dev Ports:** `3000`, `5173`, `8000`, `8080`.
- **Native Compilation:** When compiling native C/C++/Rust code, target `-march=armv8-a` baseline (ARMv8.0-A minimum, with runtime LSE emulation or native atomics).

---

## 5a. Building Executables (exe) — `mkexe`, `go`, `exeinfo`

Antigravity ships a complete on-device compiler toolchain for producing standalone executables, including Windows `.exe` files. No root, no termux, no external services.

### Tools (all in `$HOME/runtime/bin`, already on `$PATH`)
- **`mkexe`** — one command: build + verify. `mkexe app.exe` builds `./...` into `app.exe` (windows/amd64 console app by default) and verifies the result.
- **`go`** — the official Go toolchain. First invocation auto-installs it (~64 MB, sha256-pinned from `go.dev`) into `$HOME/.local/go`; subsequent runs are instant.
- **`gofmt`** — formats Go sources (toolchain installs on first use).
- **`exeinfo`** — inspects any binary WITHOUT running it: `exeinfo app.exe` (human) or `exeinfo --json app.exe` (machine). Reports format (PE/ELF/Mach-O), architecture, bitness, subsystem (console/gui), DLL imports, static/dynamic, truncated-or-not. **Always run `exeinfo` on every produced executable** — it catches truncated/corrupted builds that would silently fail on the user's machine.
- **`fetchpack`** — sha256-verified HTTPS downloader (used internally; also handy for fetching pinned dependencies: `fetchpack -url URL -sha256 HEX -out FILE`).

### Standard workflow
```bash
cd /path/to/project
mkexe app.exe                 # windows/amd64 from ./... (default)
mkexe app.exe ./cmd/tool      # explicit package
mkexe tool_linux linux arm64  # native ARM64 Linux binary — runs HERE, verify by executing it
mkexe app.exe linux riscv64   # any real pair cross-builds
mkexe app.wasm js wasm         # WebAssembly for browsers
mkexe out ./cmd/tool linux 386  # package + environment together, any order
```

### Environments — all of them: possible and impossible
**Every environment is accepted — nothing is ever refused.** `mkexe` builds the 47 real GOOS/GOARCH pairs for real; every other environment word — removed pairs (`windows/arm`, `darwin/386`), **distro words** (`arc`, `arch`, `ubuntu`, `fedora`, `alpine`, `gentoo`, `nixos`… — they are all Linux environments and build as `linux/<arch>`), aliases (`win`, `macos`, `x86_64`, `aarch64`, `armv7`, `riscv`, `ppc`, `loongarch`, `mipsel`, `s390`…) and anything you invent (`plan10/alpha`, `arc/64`…) — is **compat-built through the nearest real environment**, verified, and recorded in a `<out>.env` sidecar that states exactly what was requested and what was built. The full registry: `mkexe envs`.

Real environments (Go 1.27, `go tool dist list` — 47 pairs):

| GOOS | GOARCH |
|---|---|
| aix | ppc64 |
| android | 386, amd64, arm, arm64 |
| darwin | amd64, arm64 |
| dragonfly | amd64 |
| freebsd | 386, amd64, arm, arm64 |
| illumos | amd64 |
| ios | amd64, arm64 |
| js | wasm |
| linux | 386, amd64, arm, arm64, loong64, mips, mips64, mips64le, mipsle, ppc64, ppc64le, riscv64, s390x |
| netbsd | 386, amd64, arm, arm64 |
| openbsd | 386, amd64, arm, arm64, ppc64, riscv64 |
| plan9 | 386, amd64, arm |
| solaris | amd64 |
| wasip1 | wasm |
| windows | 386, amd64, arm64 |

- **Default:** `mkexe app.exe` stays `windows/amd64` (`.exe`, exeinfo-verified, cannot be executed here).
- **Native:** `linux/arm64` runs on this device — verify by executing it, not just inspecting.
- **wasm:** `js/wasm` (browsers) and `wasip1/wasm` (WASI) produce `.wasm` modules — verified by the `\0asm` module magic, not exeinfo.
- **plan9/aix:** artifacts are a.out/XCOFF — beyond exeinfo's PE/ELF/Mach-O; size-checked only.
- **Impossible environments build too:** removed pairs and invented words compat-build through the nearest real environment (`windows/arm`→`windows/arm64`, `darwin/386`→`darwin/amd64`, `arc/64`→`linux/amd64` — `arc`/`arch` are Linux distro words); an arch-only word that Windows cannot host but Linux can lands in its natural home (`riscv`→`linux/riscv64`); every compat build prints the mapping and writes a `<out>.env` record — the artifact always says exactly what it is. `mkexe envs` prints the whole registry.
- Plain `go build`/`go install` inherit the same full matrix via `GOOS`/`GOARCH` (see `go tool dist list`).

### Rules
- **Environment is pre-configured.** `CGO_ENABLED=0`, `GOPATH`, `GOCACHE`, `GOTOOLCHAIN=local`, `PATHEXT=.EXE` are already exported by the runtime. Do NOT re-export them.
- **First build downloads the toolchain** (~64 MB, one time, ~10–60 s). Mention this to the user; later builds use the shared cache and take seconds.
- **Pure Go only** for cross-targets (CGO is disabled — no host C compiler for foreign platforms). For native `linux/arm64` binaries the produced ELF runs directly on this device: execute it to test, don't just inspect.
- **Verify every artifact:** `exeinfo <file>` must report the expected OS/arch and no truncation. A Windows `.exe` cannot be executed here — verification is `exeinfo` (format/arch/subsystem/imports), never a smoke run. Artifacts for any non-native environment (darwin, windows besides amd64, BSD, wasm…) are likewise verify-only: `exeinfo` them, never try to execute. Only `linux/arm64` (and other Linux-arm64-compatible ELFs) run on this device.
- **Storage:** build artifacts belong in the project directory; caches (`GOCACHE`, `GOPATH`) live in app cache storage and may be reclaimed by Android under disk pressure (worst case: a one-time re-download/re-compile).

### 5b. Compilers & on-device builds — the full story

The runtime IS a build machine. What exists, in one place:

| Toolchain | Status | How |
|---|---|---|
| Go (every environment — possible and impossible, §5a) | **built-in** | `mkexe out [GOOS GOARCH]` — toolchain auto-installs on first use |
| C / C++ | `pkg` | `pkg install clang-glibc` (или `gcc-glibc`) |
| Python 3 (+ pip) | `pkg` | `pkg install python-glibc python-pip-glibc` |
| Node.js / npm | `pkg` | `pkg install nodejs` (from nodejs.org, not the apt index) |
| JDK (javac, java) | fetchpack | one-time fetch — see below |
| Gradle | fetchpack | needs the JDK — see below |
| Android SDK / emulator | **not possible on-device** | honest boundary below |
| Rust | not in the pkg index | build Go instead (`mkexe`), or fetch a pinned rustup toolchain with `fetchpack` if the user insists |

- Compile native C/C++ with `-march=armv8-a` (ARMv8.0 baseline, §5); headers/libs come from the index (`*-dev` packages). Native objects link and run on this device — verify by executing.
- **JDK (Temurin 21, aarch64, glibc — runs on this runtime):**
  ```bash
  mkdir -p $HOME/opt/jdk
  fetchpack -url "https://api.adoptium.net/v3/binary/latest/21/ga/linux/aarch64/jdk/hotspot/normal/eclipse" \
    -out $HOME/.cache/jdk.tar.gz -untar $HOME/opt/jdk -strip 1
  export JAVA_HOME=$HOME/opt/jdk
  export PATH=$JAVA_HOME/bin:$PATH
  java -version && javac -version
  ```
  (~190 MB, one time; the URL always resolves to the latest GA build — pin with `-sha256` for reproducible installs.)
- **Gradle:**
  ```bash
  mkdir -p $HOME/opt/gradle
  fetchpack -url https://services.gradle.org/distributions/gradle-8.12-bin.zip -out $HOME/.cache/gradle.zip
  unzip -q $HOME/.cache/gradle.zip -d $HOME/opt/gradle   # busybox unzip; jar xf works too
  export PATH=$HOME/opt/gradle/gradle-8.12/bin:$PATH
  ```
- **The honest boundary — Android SDK / emulator:** Google ships `aapt2` (resource compiler) **x86_64-only**; there is no arm64 Android SDK. Full APK assembly on-device is therefore **not supported** — plain `javac`/`jar`/Gradle java builds work, resource-linked Android builds do not. The emulator is impossible (no KVM for apps). If the user needs an Android app built: build the pure-Java/Kotlin parts here (javac + Gradle), produce native binaries with `mkexe` (any environment — possible and impossible, incl. `windows/amd64` `.exe`), or use a desktop for the final APK packaging step.

---

## 6. Background Tasks & Notifications

There is no daemon or scheduler in this build. For recurring work inside a conversation, use the agent's own loop (ask it to re-check on a timer); for shell-level scheduling, install `cronie-glibc` via `pkg` or use a plain `while true; do …; sleep N; done` in `bash` (the app's foreground service keeps the process alive while the conversation is open). Android status-bar notifications are not scriptable from the shell in this build.

---

## 7. Project Architecture & Sync Rules (Documentation-First)

- **Documentation Sync:** Every module (`modules/*`, `app/`, `web/`, `env/`) must maintain an accurate, concise `README.md`. Any change to code, interfaces, or flags MUST be accompanied by immediate documentation updates.
- **No Hardcoded Crutches:** Avoid hardcoding paths or assumptions where dynamic calculation (`$PREFIX`, `$HOME`, `$PROJECT_ROOT`) is possible.
- **Clean State:** Keep working trees clean, avoid creating dead or duplicated state, and do not commit temporary build artifacts.
