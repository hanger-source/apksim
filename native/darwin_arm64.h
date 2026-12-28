#pragma once
#include <stdint.h>
#include <string.h>

// The Android arm64 ABI allows older binaries to keep values in x18. Darwin
// reserves it and can clear it on preemption. A .text section may contain data
// which decodes as register accesses, so only translate reviewed code ranges.
typedef struct { uint32_t begin, end; } X18Range;  // ELF virtual addresses, end exclusive
typedef struct {
  const char *library, *build_id;
  enum { NATIVE_X18, DART_X18 } kind;
  const X18Range *ranges;  // terminated by {0, 0}
} DarwinArm64Image;

// An ordinary compiled .text has one range. In mixed sections keep literal
// pools outside the translator and include each register's whole live range.
#define X18_TEXT(start, size) (const X18Range[]){{start, (start) + (size)}, {0, 0}}
static const DarwinArm64Image darwin_images[] = {
#ifdef APKSIM_DARWIN_IMAGES
#include APKSIM_DARWIN_IMAGES
#endif
  {0},
};
#undef X18_TEXT

// One PT_NOTE segment may hold several notes. GNU build IDs have no fixed
// offset or size. Neither a matching filename alone nor a partial ID suffices.
static const DarwinArm64Image *darwin_arm64_image(const char *library, const uint8_t *note, size_t bytes) {
  while (bytes >= 12) {
    uint32_t header[3];
    memcpy(header, note, sizeof header);
    size_t namesz = (header[0] + 3ull) & ~3ull, descsz = (header[1] + 3ull) & ~3ull;
    size_t size = sizeof header + namesz + descsz;
    if (size > bytes) break;
    if (header[2] == 3 /* NT_GNU_BUILD_ID */ && header[0] == 4 && !memcmp(note + sizeof header, "GNU", 4)) {
      const uint8_t *id = note + sizeof header + namesz;
      static const char hex[] = "0123456789abcdef";
      for (size_t i = 0; darwin_images[i].library; i++) {
        const DarwinArm64Image *entry = &darwin_images[i];
        if (strcmp(library, entry->library) || strlen(entry->build_id) != 2ull * header[1]) continue;
        size_t j = 0;
        while (j < header[1] && entry->build_id[2*j] == hex[id[j] >> 4] && entry->build_id[2*j+1] == hex[id[j] & 15]) j++;
        if (j == header[1]) return entry;
      }
      return NULL;
    }
    note += size;
    bytes -= size;
  }
  return NULL;
}
