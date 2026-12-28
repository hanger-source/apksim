// Optional Linux x86_64 backend for ARM64 APK libraries. Droiduin's glibc port of Digitalis owns
// the guest linker, bionic and translated code. Only its public jni_bridge.h ABI is used here.
#if defined(__linux__) && defined(__x86_64__)
#include "arm64_bridge.h"
#include "../elfloader.h"
#include <dlfcn.h>
#include <errno.h>
#include <jvmti.h>
#include <limits.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdlib.h>
#include <sys/ucontext.h>
#include <unistd.h>

typedef const char *(*MethodShorty)(JNIEnv *, jmethodID);
typedef int (*HostSigaction)(int, const struct sigaction *, struct sigaction *);
typedef void *(*HostSymbol)(const char *, const char *);
static struct {
  const char *(*init)(MethodShorty, HostSigaction, uint64_t, HostSymbol);
  void (*reserve_code_window)(void);
  void *(*load)(const char *, const char **);
  uint64_t (*symbol)(void *, const char *);
  bool (*is_guest_code)(uint64_t);
  bool (*is_guest_fault)(uint64_t);
  const void *(*jni_function)(uint64_t, const char *, const char *, bool);
  const void *(*jni_on_load)(uint64_t);
  const void *(*native_activity_on_create)(uint64_t);
} bridge;

static jvmtiEnv *ti;
static jint (JNICALL *hotspot_register)(JNIEnv *, jclass, const JNINativeMethod *, jint);

// ART's short form is return type followed by arguments, one letter per type. The JVM limits
// method parameters to 255 slots, including the receiver. All arrays, including int[], are L.
static const char *shorty(const char *signature, char out[257]) {
  if (!signature || *signature != '(') return NULL;
  const char *p = signature + 1;
  int n = 1;
  while (*p != ')') {
    if (!*p || n >= 256) return NULL;
    const char *arg = p;
    while (*p == '[') p++;
    if (*p == 'L') {
      p = strchr(p, ';');
      if (!p) return NULL;
    } else if (!*p || !strchr("BCDFIJSZ", *p)) return NULL;
    out[n++] = *arg == '[' ? 'L' : *arg;
    p++;
  }
  out[n] = 0;
  out[0] = p[1] == '[' ? 'L' : p[1];
  return out[0] && strchr("VBCDFIJSZL", out[0]) ? out : NULL;
}

// A guest Call*MethodV carries an AArch64 va_list. The bridge needs the callee's signature
// to unpack it before calling HotSpot. The pointer is valid up to this thread's next call.
static const char *method_shorty(JNIEnv *env, jmethodID method) {
  static _Thread_local char result[257];
  char *signature = NULL;
  if ((*ti)->GetMethodName(ti, method, NULL, &signature, NULL) != JVMTI_ERROR_NONE) return NULL;
  const char *s = shorty(signature, result);
  (*ti)->Deallocate(ti, (unsigned char *)signature);
  return s;
}

// Both exported Java_* functions (ElfLoader.nativeBind) and a guest JNI_OnLoad's dynamic
// registrations pass through the JVM's table. Leave host registrations alone.
static jint JNICALL register_natives(JNIEnv *env, jclass cls, const JNINativeMethod *methods, jint count) {
  if (!methods || count <= 0) return hotspot_register(env, cls, methods, count);
  JNINativeMethod *adapted = NULL;
  for (jint i = 0; i < count; i++) {
    uint64_t pc = (uintptr_t)methods[i].fnPtr;
    if (!pc || !bridge.is_guest_code(pc)) continue;
    if (!adapted) {
      adapted = calloc(count, sizeof *adapted);
      if (!adapted) return JNI_ENOMEM;
      memcpy(adapted, methods, count * sizeof *adapted);
    }
    JNINativeMethod *m = &adapted[i];
    if (m->signature && *m->signature == '!') m->signature++; // ART's FastNative prefix
    char desc[257];
    if (!m->name || !shorty(m->signature, desc) ||
        !(m->fnPtr = (void *)bridge.jni_function(pc, desc, m->name, true))) {
      free(adapted);
      return JNI_ERR;
    }
  }
  jint rc = hotspot_register(env, cls, adapted ? adapted : methods, count);
  free(adapted);
  return rc;
}

// Android's log message structure on both 64-bit ABIs.
struct LogMessage {
  size_t size;
  int32_t buffer, priority;
  const char *tag, *file;
  uint32_t line;
  const char *message;
};

static void log_message(const struct LogMessage *m) {
  if (m && m->size >= sizeof *m && m->message) bionic_log(m->priority, m->tag, m->message);
}

static void *host_symbol(const char *library, const char *name) {
  // The bridge already translates libc (including pthreads and resolver layouts) and libm.
  if (!strcmp(library, "libc.so") || !strcmp(library, "libm.so") || !strcmp(library, "libdl.so")) return NULL;
  // The proxy asks who owns the SONAME before resolving any symbols. Even an unavailable
  // Android API is an NDK dependency, not a glibc library to dlopen (which would abort here).
  // Use the native loader's failure values for functions and zero storage for data imports.
  int system = elf_system_lib(library);
  if (!name) return system ? (void *)library : NULL;
  if (system == ELF_SYSTEM_UNIMPLEMENTED) return missing_stub(name);
  if (!strcmp(library, "liblog.so") && !strcmp(name, "__android_log_write_log_message")) return log_message;
  // The native loader handles EGL's display/window overrides directly and forwards the remaining
  // calls (including eglCreatePbufferSurface) to Mesa through the context-aware GLES trampolines.
  void *p = bionic_lookup(name);
  if (!p && (is_gl(name) || is_egl(name))) p = gles_symbol(name);
  return p;
}

// HotSpot uses synchronous faults for implicit null checks, deoptimization and safepoints.
// Keep its handler in place for host PCs. Only translated faults and explicit signals (raise,
// pthread_kill) go to the guest dispatcher. The signal path takes no locks.
static const int jvm_signals[] = {SIGSEGV, SIGBUS, SIGFPE, SIGILL, SIGTRAP};
static struct SignalSlot {
  struct sigaction host;
  struct sigaction guest;
  _Atomic uintptr_t handler;
  _Atomic int flags;
} signals[NSIG];
static pthread_mutex_t signal_lock = PTHREAD_MUTEX_INITIALIZER;

static void dispatch(int sig, siginfo_t *info, void *ctx) {
  struct SignalSlot *s = &signals[sig];
  uintptr_t fn = atomic_load(&s->handler);
  uint64_t pc = ((ucontext_t *)ctx)->uc_mcontext.gregs[REG_RIP];
  if (fn && (info->si_code <= 0 || bridge.is_guest_fault(pc))) {
    if (fn == (uintptr_t)SIG_IGN) return;
    int flags = atomic_load(&s->flags);
    if (flags & SA_RESETHAND) atomic_store(&s->handler, 0);
    if (flags & SA_SIGINFO) ((void (*)(int, siginfo_t *, void *))fn)(sig, info, ctx);
    else ((void (*)(int))fn)(sig);
  } else {
    s->host.sa_sigaction(sig, info, ctx);
  }
}

static int host_sigaction(int sig, const struct sigaction *act, struct sigaction *old) {
  if (sig <= 0 || sig >= NSIG || !signals[sig].host.sa_sigaction)
    return sigaction(sig, act, old);
  struct SignalSlot *s = &signals[sig];
  pthread_mutex_lock(&signal_lock);
  struct sigaction previous = s->guest;
  previous.sa_handler = (void *)atomic_load(&s->handler);
  int rc = 0;
  if (act) {
    struct sigaction chained = s->host;
    chained.sa_sigaction = dispatch;
    rc = sigaction(sig, &chained, NULL);
    if (!rc) {
      s->guest = *act;
      atomic_store(&s->flags, act->sa_flags);
      atomic_store(&s->handler, (uintptr_t)act->sa_handler);
    }
  }
  if (old && !rc) *old = previous;
  pthread_mutex_unlock(&signal_lock);
  return rc;
}

int arm64_enabled(void) {
  const char *root = getenv("APKSIM_ARM64_BRIDGE");
  return root && *root;
}

static const char *initialize(JavaVM *vm) {
  const char *root = getenv("APKSIM_ARM64_BRIDGE");
  char file[PATH_MAX];
  if (!root || *root != '/' ||
      snprintf(file, sizeof file, "%s/lib/libdroiduin_arm64_bridge.so", root) >= sizeof file)
    return "APKSIM_ARM64_BRIDGE must name an absolute path to the extracted bridge";
  if (access("/system/bin/arm64/linker64", R_OK) || access("/system/bin/arm64/app_process64", R_OK) ||
      access("/system/etc/ld.config.arm64.txt", R_OK))
    return "the ARM64 bridge needs its system directory mounted at /system for this process";
  void *lib = dlopen(file, RTLD_NOW | RTLD_LOCAL);
  if (!lib) return dlerror();
#define RESOLVE(member) do { \
    bridge.member = dlsym(lib, "droiduin_bridge_" #member); \
    if (!bridge.member) return dlerror(); \
  } while (0)
  RESOLVE(reserve_code_window);
  RESOLVE(init);
  RESOLVE(load);
  RESOLVE(symbol);
  RESOLVE(is_guest_code);
  RESOLVE(is_guest_fault);
  RESOLVE(jni_function);
  RESOLVE(jni_on_load);
  RESOLVE(native_activity_on_create);
#undef RESOLVE
  if ((*vm)->GetEnv(vm, (void **)&ti, JVMTI_VERSION_1_2) != JNI_OK)
    return "cannot acquire JVMTI for ARM64 JNI";
  bridge.reserve_code_window();
  uint64_t mask = 0;
  for (size_t i = 0; i < sizeof jvm_signals / sizeof *jvm_signals; i++) {
    int sig = jvm_signals[i];
    struct sigaction original;
    if (!sigaction(sig, NULL, &original) && (original.sa_flags & SA_SIGINFO) &&
        original.sa_handler != SIG_DFL && original.sa_handler != SIG_IGN) {
      signals[sig].host = original;
      mask |= UINT64_C(1) << (sig - 1);
    }
  }
  // Android libraries can redirect stderr to logcat in their constructors.
  // That pipe cannot also be logcat's output.
  if (!bionic_keep_log_output()) return "cannot preserve the host log before starting the ARM64 runtime";
  const char *error = bridge.init(method_shorty, host_sigaction, mask, host_symbol);
  if (error) return error;
  jniNativeInterface *table;
  if ((*ti)->GetJNIFunctionTable(ti, &table) != JVMTI_ERROR_NONE)
    return "cannot read HotSpot JNI table";
  hotspot_register = table->RegisterNatives;
  table->RegisterNatives = register_natives;
  jvmtiError rc = (*ti)->SetJNIFunctionTable(ti, table);
  (*ti)->Deallocate(ti, (unsigned char *)table);
  if (rc != JVMTI_ERROR_NONE) return "cannot install ARM64 RegisterNatives adapter";
  fprintf(stderr, "[apksim] ARM64 guest linker ready (Digitalis, x86_64 host)\n");
  return NULL;
}

// ElfLoader serializes System.load* in the app process. The guest linker and JNI table live
// as long as the JVM. A partial installation cannot be retried safely in this process.
void *arm64_load(JavaVM *vm, const char *path, char *error, size_t size) {
  static int attempted;
  static char failure[512];
  if (!attempted) {
    attempted = 1;
    const char *why = initialize(vm);
    if (why) snprintf(failure, sizeof failure, "%s", why);
  }
  if (*failure) {
    snprintf(error, size, "ARM64 bridge: %s", failure);
    return NULL;
  }
  const char *why = NULL;
  void *handle = bridge.load(path, &why);
  if (!handle) {
    snprintf(error, size, "%s", why ? why : "ARM64 dlopen failed");
    return NULL;
  }
  // The first guest load sets the classloader namespace's APK search directory.
  // Then supply Android's ICU (normally present from Zygote) before JNI_OnLoad.
  static int platform_loaded;
  if (!platform_loaded) {
    const char *icu = "/system/lib64/arm64/libicui18n.so";
    if (access(icu, F_OK) == 0 && !bridge.load(icu, &why)) {
      snprintf(error, size, "Android ICU: %s", why ? why : "cannot initialize");
      return NULL;
    }
    platform_loaded = 1;
  }
  return handle;
}

void *arm64_symbol(void *handle, const char *symbol) {
  return (void *)bridge.symbol(handle, symbol);
}

void *arm64_on_load(void *handle) {
  uint64_t pc = bridge.symbol(handle, "JNI_OnLoad");
  return pc ? (void *)bridge.jni_on_load(pc) : NULL;
}

void *arm64_activity(void *handle, const char *symbol) {
  uint64_t pc = bridge.symbol(handle, symbol);
  return pc ? (void *)bridge.native_activity_on_create(pc) : NULL;
}
#endif
