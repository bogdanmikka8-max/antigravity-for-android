# PR checklist

- [ ] CI is green (the reference build — fetch, toolchain cross-build, APK)
- [ ] New behavior in `tools/` (pkg/webdesk) comes with tests where practical
- [ ] No new heavyweight dependencies (the APK carries a glibc runtime;
      every dependency must justify its bytes)
- [ ] On-device behavior described in the PR body (what a user sees change)
- [ ] Comments explain *why*; user-facing strings are in Russian
