// FindClass and NewObjectArray as ART has them. HotSpot's initialize the class; ART's leave that to whoever uses it. The
// difference is a deadlock when native code that holds a lock looks up a class whose initializer, on another thread,
// waits for that lock (issue 1131: React Native registers most of its natives so). Both JNI bridges (jnibridge.c,
// linux/jnibridge_linux.c) include this file. HotSpot's FromReflectedMethod and FromReflectedField still initialize.
#pragma once
#include <jni.h>
#include <string.h>

// The loader of the library whose JNI_OnLoad this thread runs, NULL when it runs none (nativeOnLoad sets it).
static __thread jobject onload_loader;

// ElfLoader owns initialization per module handle. This dynamic scope supplies
// the loader for FindClass, including nested loads by a library initializer.
static void jni_on_load(JNIEnv *env, JavaVM *vm, jobject loader, jint (*onload)(JavaVM *, void *)) {
  if (!onload) return;
  jobject outer = onload_loader;
  onload_loader = loader;
  jint result = onload(vm, NULL);
  onload_loader = outer;
  if (result == JNI_ERR && !(*env)->ExceptionCheck(env)) {
    jclass type = (*env)->FindClass(env, "java/lang/UnsatisfiedLinkError");
    if (type) (*env)->ThrowNew(env, type, "JNI_OnLoad returned JNI_ERR");
  }
}

static struct {
  jclass elf_loader, array, file_descriptor;
  jfieldID(JNICALL *hotspot_field)(JNIEnv *, jclass, const char *, const char *);
  jmethodID find, new_array;  // ElfLoader.findFromNative, which picks the loader, and java.lang.reflect.Array.newInstance
  jclass(JNICALL *hotspot_find)(JNIEnv *, const char *);
} jni_classes;

static jclass JNICALL s_find_class(JNIEnv *env, const char *name) {
  // java/... is the same class for every loader, and no app code runs in its initializer: HotSpot's own, without the
  // calls into Java. So are nearly all the names the JDK's libraries, which share this table, look up.
  if (name && strncmp(name, "java/", 5)) {
    jstring n = (*env)->NewStringUTF(env, name);
    jclass found = n ? (*env)->CallStaticObjectMethod(env, jni_classes.elf_loader, jni_classes.find, onload_loader, n) : NULL;
    (*env)->DeleteLocalRef(env, n);
    if (found) return found;
  }
  return jni_classes.hotspot_find(env, name);
}

static jobjectArray JNICALL s_new_object_array(JNIEnv *env, jsize length, jclass of, jobject initial) {
  jobjectArray a = (*env)->CallStaticObjectMethod(env, jni_classes.array, jni_classes.new_array, of, length);
  for (jsize i = 0; a && initial && i < length; i++) (*env)->SetObjectArrayElement(env, a, i, initial);
  return a;
}

// Android's FileDescriptor.descriptor and the Unix JDK's FileDescriptor.fd hold the same OS descriptor.
// Resolve before calling HotSpot: a failed lookup leaves NoSuchFieldError pending in the decoder's JNI_OnLoad.
static jfieldID JNICALL s_get_field_id(JNIEnv *env, jclass cls, const char *name, const char *sig) {
  if (!strcmp(name, "descriptor") && !strcmp(sig, "I") && (*env)->IsSameObject(env, cls, jni_classes.file_descriptor))
    name = "fd";
  return jni_classes.hotspot_field(env, cls, name, sig);
}

// Install into a copy of HotSpot's table. Leave the table unchanged if anything is missing.
static int jni_classes_install(JNIEnv *env, jclass elf_loader, struct JNINativeInterface_ *table) {
  jclass array = (*env)->FindClass(env, "java/lang/reflect/Array");
  jclass fd = array ? (*env)->FindClass(env, "java/io/FileDescriptor") : NULL;
  if (!fd ||
      !(jni_classes.find = (*env)->GetStaticMethodID(env, elf_loader, "findFromNative", "(Ljava/lang/ClassLoader;Ljava/lang/String;)Ljava/lang/Class;")) ||
      !(jni_classes.new_array = (*env)->GetStaticMethodID(env, array, "newInstance", "(Ljava/lang/Class;I)Ljava/lang/Object;")) ||
      !(jni_classes.file_descriptor = (*env)->NewGlobalRef(env, fd)) ||
      !(jni_classes.elf_loader = (*env)->NewGlobalRef(env, elf_loader)) || !(jni_classes.array = (*env)->NewGlobalRef(env, array))) return 0;
  jni_classes.hotspot_field = table->GetFieldID;
  table->GetFieldID = s_get_field_id;
  jni_classes.hotspot_find = table->FindClass;
  table->FindClass = s_find_class;
  table->NewObjectArray = s_new_object_array;
  return 1;
}
