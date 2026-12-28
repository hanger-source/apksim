// Linux x86_64 control, in its own process. Replay the successful calls seen
// in the JNI trace without changing any signal state in the JVM.
#define _GNU_SOURCE
#include <signal.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

static long cpu(void) {
  struct timespec t;
  if (clock_gettime(CLOCK_THREAD_CPUTIME_ID, &t)) _exit(1);
  return t.tv_sec * 1000000000L + t.tv_nsec;
}

int main(void) {
  sigset_t all;
  sigfillset(&all);
  // Linux x86_64 rt_sigprocmask takes the kernel's 8-byte mask.
  unsigned long old;
  const int count = 32768;
  for (int round = 0; round < 10; round++) {
    for (int step = 0; step < 4; step++) {
      int mode = (round + step) % 4;
      long start = cpu();
      for (int i = 0; i < count; i++) {
        if (mode & 1) syscall(SYS_gettid);
        if ((mode & 2) && syscall(SYS_rt_sigprocmask, SIG_BLOCK, &all, &old, sizeof old)) return 1;
        if (mode & 1) syscall(SYS_gettid);
        if ((mode & 2) && syscall(SYS_rt_sigprocmask, SIG_SETMASK, &old, NULL, sizeof old)) return 1;
      }
      long duration = cpu() - start;
      if (round) printf("%d %.2f\n", mode, (double)duration / count);
    }
  }
}
