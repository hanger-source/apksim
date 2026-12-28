#pragma once

#if defined(__linux__) && defined(__x86_64__)
#include <jni.h>
#include <stddef.h>

// Only an explicitly bridged x86_64 app has guest linker handles. Never hand one to elfloader.c.
int arm64_enabled(void);
void *arm64_load(JavaVM *vm, const char *path, char *error, size_t size);
void *arm64_symbol(void *handle, const char *symbol);
void *arm64_on_load(void *handle);
void *arm64_activity(void *handle, const char *symbol);
#endif
