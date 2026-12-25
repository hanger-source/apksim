// Synchronous libmediandk decoder calls. Included by nativegl.c for its thread attachment
// and ANativeWindow ownership. Each call drops local references even on native worker threads.
#include <stdbool.h>
#include <limits.h>

static jclass decoder_class, format_class;
static int media_trace;
static void media_init(JNIEnv *env) {
  media_trace = getenv("APKSIM_TRACE_MEDIA") != NULL;
  jclass decoder = (*env)->FindClass(env, "dev/apksim/video/NdkDecoder");
  jclass format = decoder ? (*env)->FindClass(env, "android/media/MediaFormat") : NULL;
  if (threw(env, "libmediandk classes") || !format) return;
  decoder_class = (*env)->NewGlobalRef(env, decoder);
  format_class = (*env)->NewGlobalRef(env, format);
  (*env)->DeleteLocalRef(env, decoder);
  (*env)->DeleteLocalRef(env, format);
}

typedef struct MediaValue {
  struct MediaValue *next;
  char *key;
  void *data;
} MediaValue;
typedef struct {
  jobject object;
  MediaValue *values;
} NdkFormat;

// The caller owns the enclosing JNI exception. Keep it across all NDK operations.
#define MEDIA_BEGIN(failure) \
  static _Atomic unsigned calls; \
  if (media_trace) { \
    unsigned n = ++calls; \
    if (n <= 2 || !(n & (n-1))) fprintf(stderr, "NDKMedia %s %u\n", __func__, n); \
  } \
  JNIEnv *env = env_for_call(); \
  if (!env || !decoder_class || !format_class) return failure; \
  jthrowable pending = hold(env); \
  if ((*env)->PushLocalFrame(env, 16) < 0) { threw(env, __func__); let_go(env, pending); return failure; }
#define MEDIA_END() \
  int failed = threw(env, __func__); \
  (*env)->PopLocalFrame(env, NULL); \
  let_go(env, pending)
#define DEC(method, sig) (*env)->GetMethodID(env, decoder_class, method, sig)
#define FMT(method, sig) (*env)->GetMethodID(env, format_class, method, sig)
#define KEY (*env)->NewStringUTF(env, key)
enum { NDK_FAILURE = -10000 };

static NdkFormat *format_ref(JNIEnv *env, jobject object) {
  if (!object) return NULL;
  NdkFormat *f = calloc(1, sizeof *f);
  if (f && !(f->object = (*env)->NewGlobalRef(env, object))) { free(f); return NULL; }
  return f;
}
static NdkFormat *ndkf_new(void) {
  MEDIA_BEGIN(NULL);
  jmethodID m = FMT("<init>", "()V");
  NdkFormat *f = m ? format_ref(env, (*env)->NewObject(env, format_class, m)) : NULL;
  MEDIA_END();
  return failed ? NULL : f;
}
static int ndkf_delete(NdkFormat *f) {
  if (!f) return 0;
  JNIEnv *env = env_for_call();
  if (!env) return NDK_FAILURE;
  (*env)->DeleteGlobalRef(env, f->object);
  while (f->values) {
    MediaValue *v = f->values;
    f->values = v->next;
    free(v->data); free(v->key); free(v);
  }
  free(f);
  return 0;
}
// Returned C strings and byte arrays must outlive the JNI frame, including for heap ByteBuffers.
static void *format_copy(NdkFormat *f, const char *key, const void *bytes, size_t size) {
  MediaValue *v = f->values;
  while (v && strcmp(v->key, key)) v = v->next;
  if (!v) {
    v = calloc(1, sizeof *v);
    if (!v || !(v->key = strdup(key))) { free(v); return NULL; }
    v->next = f->values; f->values = v;
  }
  if (!v->data) {
    v->data = malloc(size ? size : 1);
    if (v->data && size) memcpy(v->data, bytes, size);
  }
  return v->data;
}
static void format_changed(NdkFormat *f, const char *key) {
  for (MediaValue *v = f->values; v; v = v->next)
    if (!strcmp(v->key, key) || !v->key[0]) { free(v->data); v->data = NULL; }
}
static void ndkf_setInt32(NdkFormat *f, const char *key, int value) {
  MEDIA_BEGIN();
  jmethodID m = FMT("setInteger", "(Ljava/lang/String;I)V");
  if (m) (*env)->CallVoidMethod(env, f->object, m, KEY, value);
  MEDIA_END();
  if (!failed) format_changed(f,key);
}
static void ndkf_setString(NdkFormat *f, const char *key, const char *value) {
  MEDIA_BEGIN();
  jmethodID m = FMT("setString", "(Ljava/lang/String;Ljava/lang/String;)V");
  if (m) (*env)->CallVoidMethod(env, f->object, m, KEY, (*env)->NewStringUTF(env, value));
  MEDIA_END();
  if (!failed) format_changed(f,key);
}
static void ndkf_setBuffer(NdkFormat *f, const char *key, void *data, size_t size) {
  if (size > INT_MAX || (!data && size)) return;
  MEDIA_BEGIN();
  jmethodID m = (*env)->GetStaticMethodID(env, decoder_class, "setBuffer", "(Landroid/media/MediaFormat;Ljava/lang/String;Ljava/nio/ByteBuffer;)V");
  if (m) (*env)->CallStaticVoidMethod(env, decoder_class, m, f->object, KEY, (*env)->NewDirectByteBuffer(env, data, size));
  MEDIA_END();
  if (!failed) format_changed(f,key);
}
static bool has_key(JNIEnv *env, NdkFormat *f, jstring key) {
  jmethodID m = FMT("containsKey", "(Ljava/lang/String;)Z");
  return m && (*env)->CallBooleanMethod(env, f->object, m, key);
}
static bool ndkf_getInt32(NdkFormat *f, const char *key, int *out) {
  MEDIA_BEGIN(false);
  jstring k = KEY;
  jmethodID m = has_key(env,f,k) ? FMT("getInteger", "(Ljava/lang/String;)I") : NULL;
  int value = m ? (*env)->CallIntMethod(env, f->object, m, k) : 0;
  MEDIA_END();
  if (failed || !m) return false;
  *out = value;
  return true;
}
static bool ndkf_getString(NdkFormat *f, const char *key, const char **out) {
  MEDIA_BEGIN(false);
  jstring k = KEY;
  jmethodID m = *key ? (has_key(env,f,k) ? FMT("getString", "(Ljava/lang/String;)Ljava/lang/String;") : NULL)
                     : FMT("toString", "()Ljava/lang/String;");
  jstring s = m ? (*env)->CallObjectMethod(env, f->object, m, k) : NULL;
  const char *chars = s ? (*env)->GetStringUTFChars(env, s, NULL) : NULL;
  const char *value = chars ? format_copy(f,key,chars,strlen(chars)+1) : NULL;
  if (chars) (*env)->ReleaseStringUTFChars(env, s, chars);
  MEDIA_END();
  if (failed || !value) return false;
  *out = value;
  return true;
}
static const char *ndkf_toString(NdkFormat *f) {
  const char *s = NULL;
  ndkf_getString(f, "", &s);
  return s;
}
static bool ndkf_getBuffer(NdkFormat *f, const char *key, void **out, size_t *size) {
  MEDIA_BEGIN(false);
  jstring k = KEY;
  jmethodID m = has_key(env,f,k) ? (*env)->GetStaticMethodID(env, decoder_class, "buffer", "(Landroid/media/MediaFormat;Ljava/lang/String;)Ljava/nio/ByteBuffer;") : NULL;
  jobject b = m ? (*env)->CallStaticObjectMethod(env, decoder_class, m, f->object, k) : NULL;
  jlong n = b ? (*env)->GetDirectBufferCapacity(env, b) : -1;
  void *value = n >= 0 ? format_copy(f,key,(*env)->GetDirectBufferAddress(env,b),n) : NULL;
  MEDIA_END();
  if (failed || !value) return false;
  *out = value; *size = n;
  return true;
}

static jobject ndkc_createDecoderByType(const char *mime) {
  if (media_trace) fprintf(stderr, "NDKMedia decoder %.32s\n", mime);
  MEDIA_BEGIN(NULL);
  jmethodID m = DEC("<init>", "(Ljava/lang/String;)V");
  jobject obj = m ? (*env)->NewObject(env, decoder_class, m, (*env)->NewStringUTF(env, mime)) : NULL;
  jobject codec = obj ? (*env)->NewGlobalRef(env, obj) : NULL;
  MEDIA_END();
  return failed ? NULL : codec;
}
static int ndkc_configure(jobject codec, NdkFormat *f, Window *w, void *crypto, unsigned flags) {
  if (media_trace) fprintf(stderr, "NDKMedia configure surface=%d crypto=%d flags=%u\n", !!w, !!crypto, flags);
  if (!codec || !f || crypto || flags) return NDK_FAILURE;
  MEDIA_BEGIN(NDK_FAILURE);
  jobject surface = w ? w_to_surface(env,w) : NULL;
  jmethodID m = DEC("configure", "(Landroid/media/MediaFormat;Landroid/view/Surface;)V");
  if (m && (!w || surface)) (*env)->CallVoidMethod(env, codec, m, f->object, surface);
  MEDIA_END();
  return failed || (w && !surface) ? NDK_FAILURE : 0;
}
static int codec_action(jobject codec, const char *method, int destroy) {
  if (!codec) return NDK_FAILURE;
  MEDIA_BEGIN(NDK_FAILURE);
  jmethodID m = DEC(method, "()V");
  if (m) (*env)->CallVoidMethod(env, codec, m);
  if (destroy) (*env)->DeleteGlobalRef(env, codec);
  MEDIA_END();
  return failed ? NDK_FAILURE : 0;
}
static int ndkc_delete(jobject codec) { return codec_action(codec,"release",1); }
static int ndkc_start(jobject codec) { return codec_action(codec,"start",0); }
static int ndkc_flush(jobject codec) { return codec_action(codec,"flush",0); }
static int ndkc_stop(jobject codec) { return codec_action(codec,"stop",0); }

static ssize_t ndkc_dequeueInputBuffer(jobject codec, int64_t timeout) {
  MEDIA_BEGIN(NDK_FAILURE);
  jmethodID m = DEC("dequeueInput", "(J)I");
  int index = m ? (*env)->CallIntMethod(env, codec, m, (jlong)timeout) : NDK_FAILURE;
  MEDIA_END();
  return failed ? NDK_FAILURE : index;
}
static void *codec_buffer(jobject codec, size_t index, size_t *size, const char *method) {
  if (size) *size = 0;
  if (index > INT_MAX) return NULL;
  MEDIA_BEGIN(NULL);
  jmethodID m = DEC(method, "(I)Ljava/nio/ByteBuffer;");
  jobject buffer = m ? (*env)->CallObjectMethod(env, codec, m, (jint)index) : NULL;
  void *address = buffer ? (*env)->GetDirectBufferAddress(env,buffer) : NULL;
  if (address && size) *size = (*env)->GetDirectBufferCapacity(env,buffer);
  MEDIA_END();
  return failed ? NULL : address;
}
static void *ndkc_getInputBuffer(jobject codec, size_t index, size_t *size) { return codec_buffer(codec,index,size,"input"); }
static void *ndkc_getOutputBuffer(jobject codec, size_t index, size_t *size) { return codec_buffer(codec,index,size,"output"); }
static int ndkc_queueInputBuffer(jobject codec, size_t index, int64_t offset, size_t size, uint64_t time, uint32_t flags) {
  if (index > INT_MAX || offset < 0 || offset > INT_MAX || size > INT_MAX-offset) return NDK_FAILURE;
  MEDIA_BEGIN(NDK_FAILURE);
  jmethodID m = DEC("queue", "(IIIJI)V");
  if (m) (*env)->CallVoidMethod(env, codec, m, (jint)index, (jint)offset, (jint)size, (jlong)time, (jint)flags);
  MEDIA_END();
  return failed ? NDK_FAILURE : 0;
}
static ssize_t ndkc_dequeueOutputBuffer(jobject codec, void *info, int64_t timeout) {
  if (!info) return NDK_FAILURE;
  MEDIA_BEGIN(NDK_FAILURE);
  jmethodID m = DEC("dequeueOutput", "(Ljava/nio/ByteBuffer;J)I");
  jobject b = m ? (*env)->NewDirectByteBuffer(env, info, 20) : NULL;
  int index = b ? (*env)->CallIntMethod(env, codec, m, b, (jlong)timeout) : NDK_FAILURE;
  MEDIA_END();
  return failed ? NDK_FAILURE : index;
}
static NdkFormat *ndkc_getOutputFormat(jobject codec) {
  MEDIA_BEGIN(NULL);
  jmethodID m = DEC("format", "()Landroid/media/MediaFormat;");
  NdkFormat *f = m ? format_ref(env, (*env)->CallObjectMethod(env, codec, m)) : NULL;
  MEDIA_END();
  return failed ? NULL : f;
}
static int ndkc_releaseOutputBuffer(jobject codec, size_t index, bool render) {
  if (index > INT_MAX) return NDK_FAILURE;
  MEDIA_BEGIN(NDK_FAILURE);
  jmethodID m = DEC("releaseOutput", "(IZ)V");
  if (m) (*env)->CallVoidMethod(env, codec, m, (jint)index, (jboolean)render);
  MEDIA_END();
  return failed ? NDK_FAILURE : 0;
}
#undef MEDIA_BEGIN
#undef MEDIA_END
#undef DEC
#undef FMT
#undef KEY
