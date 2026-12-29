// LP64 Android imports. No SDK headers or host C runtime linked into the APK.
typedef unsigned long word;
struct instant { long sec, ns; };
extern int clock_gettime(int, struct instant *);
extern int gettid(void);
extern void *memcpy(void *, const void *, word);
extern word strlen(const char *);
extern void *malloc(word);
extern void free(void *);
extern int pthread_mutex_lock(void *);
extern int pthread_mutex_unlock(void *);
extern double sin(double);
extern word crc32(word, const void *, unsigned);
extern int compress2(void *, word *, const void *, word, int);
extern int uncompress(void *, word *, const void *, word);
extern int eglGetError(void);
extern int glGetError(void);
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);

static long now(int clock) {
  struct instant t;
  return clock_gettime(clock, &t) ? -1 : t.sec * 1000000000L + t.ns;
}

// One worker. All zeroes is PTHREAD_MUTEX_INITIALIZER on Android LP64.
static word mutex[8];
static char input[4096], dest[8192];
static char crc_input[4][8192] __attribute__((aligned(4096)));
static const unsigned offsets[] = {0, 8, 32, 1};
static unsigned short text[4096];
typedef unsigned short *(*convert_fn)(unsigned short *, int, int *, const char *, int, int *);
static convert_fn convert;

static int check_conversion(void *lib) {
  typedef unsigned short *(*with_sub_fn)(unsigned short *, int, int *, const char *, int,
                                         int, int *, int *);
  with_sub_fn sub = (with_sub_fn)dlsym(lib, "u_strFromUTF8WithSub_78");
  if (!sub) return -10;
  int status = 0, len = 0, count = 0;
  unsigned short buf[4] = {0, 0, 0, 0x1234};
  convert(0, 0, &len, "A\xf0\x9f\x98\x80", 5, &status);
  if (status != 15 || len != 3) return -11; // U_BUFFER_OVERFLOW_ERROR
  status = 0;
  convert(buf, 4, &len, "A\xf0\x9f\x98\x80", 5, &status);
  if (status || len != 3 || buf[0] != 'A' || buf[1] != 0xd83d || buf[2] != 0xde00 || buf[3])
    return -12;
  convert(buf, 4, &len, "a\xff", 2, &status);
  if (status != 10) return -13; // U_INVALID_CHAR_FOUND
  status = 0;
  sub(buf, 4, &len, "a\xff", 2, 0xfffd, &count, &status);
  if (status || len != 2 || count != 1 || buf[0] != 'a' || buf[1] != 0xfffd || buf[2])
    return -14;
  return 0;
}

extern int pthread_create(word *, const void *, void *(*)(void *), void *);
extern int pthread_join(word, void **);
extern int usleep(unsigned);

// The very same allocation work runs first on a Java-created thread, then on
// an imported pthread. No JNI callbacks or waits inside the idle samples.
static _Atomic int stage;
static word worker;
static long cpu[7], wall[7], gap[7], pause_ns;

static int allocate_for(int slot, int ms) {
  long start = now(1), begin = now(3), last = start;
  if (start < 0 || begin < 0) return -1;
  do {
    for (int i = 0; i < 256; i++) {
      volatile char *p = malloc(64);
      if (!p) return -1;
      *p = (char)i;
      free((void *)p);
    }
    long end = now(1);
    if (end < last) return -1;
    if (end - last > gap[slot]) gap[slot] = end - last;
    last = end;
  } while (last - start < ms * 1000000L);
  wall[slot] = last - start;
  cpu[slot] = now(3) - begin;
  return cpu[slot] <= 0 ? -1 : 0;
}

static int baseline(int slot) {
  // Measure the admission second separately from the first paced batches.
  if (allocate_for(slot, 1000) || allocate_for(6, 150) || allocate_for(slot + 1, 500)) return -1;
  if (gap[6] > gap[slot]) gap[slot] = gap[6];
  gap[6] = 0;
  return 0;
}

static void *pace_worker(void *unused) {
  if (baseline(2)) goto failed;
  stage = 1;
  long until = now(1) + 8000000000L;
  while (stage != 2) {
    if (now(1) >= until || allocate_for(6, 5)) goto failed;
  }
  if (allocate_for(4, 500)) goto failed;
  long before = now(1);
  if (usleep(90000)) goto failed;
  pause_ns = now(1) - before;
  if (allocate_for(5, 400)) goto failed;
  if (gap[6] > gap[3]) gap[3] = gap[6];
  return 0;
failed:
  stage = -1;
  return (void *)1;
}

long Java_dev_apksim_adapterfixture_ProfileActivity_pace(void *env, void *cls, int op) {
  switch (op) {
    case 0:
      if (baseline(0)) return -1;
      return pthread_create(&worker, 0, pace_worker, 0);
    case 1: return stage;
    case 2: if (stage == 1) stage = 2; return stage;
    case 4: return pause_ns;
    case 3: {
      void *result = 0;
      return pthread_join(worker, &result) || result ? -1 : 0;
    }
    default:
      if (op < 10 || op >= 28) return -1;
      return (op < 16 ? cpu : op < 22 ? wall : gap)[(op - 10) % 6];
  }
}

long Java_dev_apksim_adapterfixture_ProfileActivity_run(void *env, void *cls, int id, int n) {
  if (id == -1) return now(1);
  if (id == -2) return now(3);
  if (id == -3) return gettid();
  if (id == -4) return n & 255;
  if (!input[0]) {
    for (int i = 0; i < 4095; i++) input[i] = "abc\xe4\xb8\xad"[i % 6];
    input[4095] = 0;
    for (int i = 0; i < 4; i++) memcpy(crc_input[i] + offsets[i], input, 4096);
  }
  word sum = 0;
  switch (id) {
    case 0:
      for (int i = 0; i < n; i++) sum = (sum * 33 + i) & 0x7fffffff;
      break;
    case 1: case 2: {
      word len = id == 1 ? 64 : 4096;
      for (int i = 0; i < n; i++) {
        memcpy(dest, input, len);
        sum += (unsigned char)dest[i & (len - 1)];
      }
      break;
    }
    case 3:
      for (int i = 0; i < n; i++) sum += strlen(input);
      break;
    case 4:
      for (int i = 0; i < n; i++) {
        char *p = malloc(64);
        if (!p) return -2;
        p[i & 63] = 'x';
        sum += p[i & 63];
        free(p);
      }
      break;
    case 5:
      for (int i = 0; i < n; i++) {
        if (pthread_mutex_lock(mutex) || pthread_mutex_unlock(mutex)) return -3;
        sum++;
      }
      break;
    case 6: {
      struct instant t;
      for (int i = 0; i < n; i++) sum += clock_gettime(1, &t) == 0;
      break;
    }
    case 7:
      for (int i = 0; i < n; i++) sum += (word)(sin((i & 255) * .01) * 10000);
      break;
    case 8: case 15: case 16: case 17: {
      int index = id == 8 ? 0 : id - 14;
      const char *src = crc_input[index] + offsets[index];
      for (int i = 0; i < n; i++) sum += crc32(0, src, 4096);
      break;
    }
    case 9:
      for (int i = 0; i < n; i++) {
        word size = sizeof dest;
        if (compress2(dest, &size, input, 4096, 1)) return -4;
        sum += size;
      }
      break;
    case 10:
      for (int i = 0; i < n; i++) sum += eglGetError();
      break;
    case 11:
      for (int i = 0; i < n; i++) sum += glGetError();
      break;
    case 12:
      if (!convert) {
        void *lib = dlopen("libicuuc.so", 2);
        if (!lib || !(convert = (convert_fn)dlsym(lib, "u_strFromUTF8_78"))) return -5;
        int error = check_conversion(lib);
        if (error) return error;
      }
      for (int i = 0; i < n; i++) {
        int status = 0, len = 0;
        convert(text, 4096, &len, input, 4095, &status);
        if (status || len != 2731) return -6;
        sum += len;
      }
      break;
    case 14: {
      // Identical deflate stream on both ABIs, produced by host zlib-ng at level 1.
      static const unsigned char stream[] =
        "\x78\x01\x4b\x4c\x4a\x7e\xb2\x63\xed\x28\x39\x1a\x02\xa3\x21\x30"
        "\x1a\x02\xa3\x21\x30\x1a\x02\xa3\x21\x30\x1a\x02\xa3\x21\x30"
        "\x1a\x02\xa3\x21\x30\x1a\x02\xa3\x21\x30\x1a\x02\xa3\x21\x30"
        "\x8c\x43\x80\x01\x00\xef\x08\x27\x64";
      for (int i = 0; i < n; i++) {
        word size = sizeof dest;
        if (uncompress(dest, &size, stream, sizeof stream - 1) || size != 4096) return -7;
        sum += size;
      }
      break;
    }
    case -5: {
      word size = sizeof dest;
      char restored[4096];
      word len = sizeof restored;
      if (compress2(dest, &size, input, 4096, 1) || uncompress(restored, &len, dest, size)
          || len != 4096) return -8;
      for (int i = 0; i < 4096; i++) if (restored[i] != input[i]) return -9;
      len = 4095;
      restored[4095] = 42;
      if (uncompress(restored, &len, dest, size) != -5 || restored[4095] != 42) return -15;
      dest[size - 1] ^= 1; // Corrupt the Adler checksum, expect Z_DATA_ERROR.
      len = sizeof restored;
      if (uncompress(restored, &len, dest, size) != -3) return -16;
      return size;
    }
    default: return -1;
  }
  return sum;
}
