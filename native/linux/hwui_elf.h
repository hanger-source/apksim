// Included by hwuipatch.c. Robolectric 17-16653203, host CPU pipeline.
// Addresses are ELF virtual addresses before relocation. Vtable addresses point at
// method zero. Require the build ID AND the four relocated entries. No code pages
// are modified. The two tables are in GNU_RELRO.
#if defined(__x86_64__)
static const unsigned char build_id[] = {
    0x67,0xf0,0xc2,0xf0,0x9e,0x66,0x1a,0xa2,0x7e,0x6b,0xe1,0x62,0x26,0x62,0x6d,0x61};
static const uintptr_t offsets[COUNT] = {
    0x1b45568, 0x9827b0, 0x9285e0, 0x1b3fa20, 0x8c1f00, 0x713f50,
    0x982f20, 0x983240, 0x6237b0, 0x12f3e80, 0x983200};
#elif defined(__aarch64__)
static const unsigned char build_id[] = {
    0x49,0x4d,0x9f,0x08,0x99,0x89,0x2a,0x71,0x5b,0xaa,0x31,0x88,0xa3,0x81,0x31,0x2d};
static const uintptr_t offsets[COUNT] = {
    0x16a75c8, 0x8c587c, 0x874268, 0x16a1b10, 0x815198, 0x69745c,
    0x8c5e84, 0x8c6220, 0x5fbdbc, 0xecd6b4, 0x8c61f8};
#else
#error Unsupported HWUI host
#endif

static int locate_image(struct dl_phdr_info *image, size_t size, void *out) {
  const char *name = strrchr(image->dlpi_name, '/');
  if (strcmp(name ? name + 1 : image->dlpi_name, "libandroid_runtime.so")) return 0;
  uintptr_t base = image->dlpi_addr;
  bool known = false;
  for (int i = 0; i < image->dlpi_phnum; i++) {
    const ElfW(Phdr) *p = image->dlpi_phdr + i;
    if (p->p_type != PT_NOTE) continue;
    const unsigned char *data = (const unsigned char *)(base + p->p_vaddr);
    size_t left = p->p_filesz;
    while (left >= sizeof(ElfW(Nhdr))) {
      ElfW(Nhdr) note;
      memcpy(&note, data, sizeof note);
      size_t n = sizeof note + ((note.n_namesz + 3ul) & ~3ul) + ((note.n_descsz + 3ul) & ~3ul);
      if (n > left) break;
      if (note.n_type == NT_GNU_BUILD_ID && note.n_namesz == 4 && note.n_descsz == sizeof build_id
          && !memcmp(data + sizeof note, "GNU", 4)
          && !memcmp(data + sizeof note + 4, build_id, sizeof build_id)) known = true;
      data += n;
      left -= n;
    }
  }
  if (!known) return 0;
  uintptr_t *pipeline = (uintptr_t *)(base + offsets[PIPELINE_VTABLE]);
  uintptr_t *blur = (uintptr_t *)(base + offsets[BLUR_VTABLE]);
  if (pipeline[1] != base + offsets[GET_FRAME] || pipeline[3] != base + offsets[SWAP_BUFFERS]
      || pipeline[25] != base + offsets[GET_SURFACE] || pipeline[33] != base + offsets[RENDER_LAYERS]
      || blur[8] != base + offsets[FILTER_MASK]) return 0;
  uintptr_t *found = out;
  for (int i = 0; i < COUNT; i++) found[i] = base + offsets[i];
  return 1;
}

static void locate(uintptr_t *found) {
  dl_iterate_phdr(locate_image, found);
}

static bool replace(uintptr_t table, uintptr_t method, void *replacement) {
  if (!table || !method) return false;
  uintptr_t *entry = (uintptr_t *)table;
  // locate_image validated the slots before installation.
  int count = method == (uintptr_t)filter_mask ? 15 : 34;
  while (count && *entry != method) { entry++; count--; }
  if (!count) return false;
  long size = sysconf(_SC_PAGESIZE);
  if (size <= 0) return false;
  void *page = (void *)((uintptr_t)entry & ~(uintptr_t)(size - 1));
  if (mprotect(page, size, PROT_READ | PROT_WRITE)) return false;
  __atomic_store_n(entry, (uintptr_t)replacement, __ATOMIC_RELEASE);
  if (mprotect(page, size, PROT_READ)) abort();
  return true;
}
