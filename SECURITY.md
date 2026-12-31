# Security Policy

## Supported versions

Only the latest release line receives security fixes. The application is a
single APK; update to the newest [release](../../releases) before reporting.

## Reporting a vulnerability

Please report vulnerabilities **privately** — do not open a public issue.

1. Use GitHub's private vulnerability reporting on this repository
   (Security tab → "Report a vulnerability"), or
2. contact the maintainer directly with the details.

Include reproduction steps and affected builds (the version is shown in
Settings → about the app; `dev diag` in the terminal prints the full
environment report).

## Scope

In scope:

- The Android application (Java, including `ConnectRelay`, `UnlockProxy`, `SettingsActivity`) and the bundled Go tools
  (`tools/pkg`, `tools/webdesk` incl. the SSH-2 server, `tools/dev`, `tools/curl`, `tools/awk`, `tools/agutil`, `tools/fetchpack`).
- The unpack-on-device runtime layout and its permissions.
- The local network surface: webdesk HTTP (8022) and SSH (8023) listeners,
  token handling, `authorized_keys` enforcement in the embedded SSH server.

Out of scope:

- The Google Antigravity language_server binary itself (upstream product;
  report issues with it to Google).
- The Android OS, WebView, or glibc.

## Hardening notes

- The engine and its tools run inside the app sandbox (no root, no shared
  storage writes outside the user-visible folders).
- webdesk/SSH bind `0.0.0.0` but require a token (HTTP) or a key present in
  `HOME/.ssh/authorized_keys` (SSH, publickey-only, no password auth).
- Egress is funneled through the in-app CONNECT/HTTP relay; user proxies are
  opt-in.
- In-app APK updates (`REQUEST_INSTALL_PACKAGES`) are staged in private cache,
  verified against `SHA256SUMS` when downloaded from GitHub Releases, and handed
  to Android's system package installer via `FileProvider`.
