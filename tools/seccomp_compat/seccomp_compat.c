#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <ucontext.h>
#include <unistd.h>

#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif

typedef int (*sigaction_fn)(int, const struct sigaction *, struct sigaction *);

static sigaction_fn real_sigaction_ptr = NULL;
static struct sigaction old_sigsys_act;
static volatile int sigsys_installed = 0;

static sigaction_fn get_real_sigaction(void) {
    if (!real_sigaction_ptr) {
        real_sigaction_ptr = (sigaction_fn)dlsym(RTLD_NEXT, "sigaction");
    }
    return real_sigaction_ptr;
}

static void sigsys_handler(int sig, siginfo_t *info, void *uctx) {
    (void)sig;
    if (info && info->si_code == SYS_SECCOMP && uctx) {
        ucontext_t *uc = (ucontext_t *)uctx;
        /*
         * On aarch64, seccomp delivers SIGSYS with PC already pointing to the
         * instruction after `svc #0` and x8 holding the syscall number.
         * Returning -ENOSYS lets Go / glibc fall back cleanly (e.g. Go's
         * os.checkPidfd() disables pidfd_open on Android 10-13 instead of
         * crashing with SIGSYS).
         */
        uc->uc_mcontext.regs[0] = (uint64_t)(-(long)ENOSYS);
        return;
    }
    if ((old_sigsys_act.sa_flags & SA_SIGINFO) && old_sigsys_act.sa_sigaction) {
        old_sigsys_act.sa_sigaction(sig, info, uctx);
    } else if (old_sigsys_act.sa_handler != SIG_DFL &&
               old_sigsys_act.sa_handler != SIG_IGN &&
               old_sigsys_act.sa_handler != NULL) {
        old_sigsys_act.sa_handler(sig);
    }
}

__attribute__((constructor))
static void init_seccomp_compat(void) {
    sigaction_fn fn = get_real_sigaction();
    if (!fn) return;
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = sigsys_handler;
    sa.sa_flags = SA_SIGINFO | SA_RESTART;
    sigemptyset(&sa.sa_mask);
    if (fn(SIGSYS, &sa, &old_sigsys_act) == 0) {
        sigsys_installed = 1;
    }
}

/*
 * Intercept libc sigaction() so Go's runtime initialization cannot overwrite
 * our SIGSYS handler with Go's fatal _SigThrow handler. All other signals
 * chain straight through to liblse_compat / libc.
 */
int sigaction(int signum, const struct sigaction *act, struct sigaction *oldact) {
    sigaction_fn fn = get_real_sigaction();
    if (!fn) {
        errno = ENOSYS;
        return -1;
    }
    if (signum == SIGSYS && sigsys_installed) {
        if (oldact) {
            *oldact = old_sigsys_act;
        }
        if (act) {
            old_sigsys_act = *act;
        }
        return 0;
    }
    return fn(signum, act, oldact);
}
