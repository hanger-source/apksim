// Linux x86_64 only. Sample this test JVM, never attach to another process.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>
#include <ucontext.h>

static int fd;
static void sample(int sig, siginfo_t *info, void *ctx) {
  int saved = errno;
  struct timespec now;
  clock_gettime(CLOCK_MONOTONIC, &now);
  uint64_t row[] = {now.tv_sec*1000000000UL + now.tv_nsec, gettid(),
                    ((ucontext_t *)ctx)->uc_mcontext.gregs[REG_RIP]};
  (void)write(fd, row, sizeof row);
  errno = saved;
}

int Agent_OnLoad(void *vm, char *options, void *reserved) {
  struct sigaction old, act = {.sa_sigaction=sample, .sa_flags=SA_SIGINFO|SA_RESTART};
  if (sigaction(SIGPROF, NULL, &old) || old.sa_handler != SIG_DFL) return -1;
  fd = open(options, O_CREAT|O_EXCL|O_WRONLY|O_CLOEXEC, 0600);
  if (fd < 0 || sigaction(SIGPROF, &act, NULL)) return -1;
  struct itimerval timer = {{0, 997}, {0, 997}};
  return setitimer(ITIMER_PROF, &timer, NULL);
}
