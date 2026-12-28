package dev.apksim;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * The guest linker's dlsym looks through a library's local group, but cannot enumerate it.
 * Read just the names from the same files. The guest linker alone supplies the addresses.
 * Called under ElfLoader's lock.
 */
final class Arm64Libraries {
  private static final Map<ClassLoader, Set<Path>> BOUND = new WeakHashMap<>();
  private static final Set<Long> LOADED = new HashSet<>();

  private Arm64Libraries() {}

  static boolean firstLoad(long handle) {
    return LOADED.add(handle);
  }

  static void bind(long handle, Path library, Path appDir, ClassLoader loader) {
    Set<Path> bound = BOUND.computeIfAbsent(loader, k -> new HashSet<>());
    List<Path> files = new ArrayList<>();
    Set<String> exports = new LinkedHashSet<>();
    files.add(library);
    try {
      for (int i = 0; i < files.size(); i++) {
        Path file = files.get(i);
        if (bound.contains(file)) continue;
        List<String> needed = new ArrayList<>();
        read(file, exports, needed);
        for (String name : needed) {
          if (name.isEmpty() || name.contains("/") || !name.endsWith(".so")) continue;
          Path dep = file.resolveSibling(name);
          if (!Files.isRegularFile(dep)) dep = appDir.resolve(name);
          if (Files.isRegularFile(dep) && !files.contains(dep)) files.add(dep);
        }
      }
    } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException | ArithmeticException e) {
      throw new UnsatisfiedLinkError("Cannot enumerate ARM64 JNI exports of " + library + ": " + e);
    }
    ElfLoader.bindSymbols(handle, loader, exports);
    bound.addAll(files);
  }

  // Use the runtime linker's view of an ELF. Section headers describe the link editor's
  // input and can be stripped or stale. Only PT_LOAD bytes back a dynamic virtual address.
  private static void read(Path file, Set<String> exports, List<String> needed) throws IOException {
    try (FileChannel ch = FileChannel.open(file); Arena arena = Arena.ofConfined()) {
      ByteBuffer elf = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena)
          .asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
      if (elf.getInt(0) != 0x464c457f || elf.get(4) != 2 || elf.get(5) != 1 || elf.getShort(18) != 183
          || elf.getShort(54) != 56) throw new IOException("not an ARM64 ELF: " + file);
      ByteBuffer ph = part(elf, elf.getLong(32), Short.toUnsignedInt(elf.getShort(56)) * 56);
      ByteBuffer dyn = null;
      for (int p = 0; p < ph.limit(); p += 56) {
        if (ph.getInt(p) == 2) dyn = part(elf, ph.getLong(p + 8), ph.getLong(p + 32)); // PT_DYNAMIC
      }
      if (dyn == null) throw new IOException("missing PT_DYNAMIC in " + file);

      long names = 0, length = 0, syms = 0, hash = 0, gnuHash = 0;
      for (int i = 0; i < dyn.limit() && dyn.getLong(i) != 0; i += 16) {
        long tag = dyn.getLong(i), value = dyn.getLong(i + 8);
        if (tag == 4) hash = value;     // DT_HASH
        if (tag == 5) names = value;    // DT_STRTAB
        if (tag == 6) syms = value;     // DT_SYMTAB
        if (tag == 10) length = value;  // DT_STRSZ
        if (tag == 11 && value != 24) throw new IOException("invalid DT_SYMENT in " + file);
        if (tag == 0x6ffffef5) gnuHash = value;  // DT_GNU_HASH
      }
      if (names == 0 || syms == 0 || length <= 0 || (hash == 0 && gnuHash == 0))
        throw new IOException("incomplete dynamic symbol table in " + file);
      ByteBuffer strings = part(mapped(elf, ph, names), 0, length);
      for (int i = 0; i < dyn.limit() && dyn.getLong(i) != 0; i += 16) {
        if (dyn.getLong(i) == 1) needed.add(string(strings, Math.toIntExact(dyn.getLong(i + 8)))); // DT_NEEDED
      }
      int count = hash != 0 ? mapped(elf, ph, hash).getInt(4) : symbolCount(mapped(elf, ph, gnuHash));
      ByteBuffer table = part(mapped(elf, ph, syms), 0, Math.multiplyExact(count, 24));
      for (int j = 0; j < table.limit(); j += 24) {
        if (table.getShort(j + 6) == 0) continue; // SHN_UNDEF
        int name = table.getInt(j);
        if (strings.get(name) != 'J') continue;
        String symbol = string(strings, name);
        if (symbol.startsWith("Java_")) exports.add(symbol);
      }
    }
  }

  private static ByteBuffer part(ByteBuffer bytes, long start, long size) {
    return bytes.slice(Math.toIntExact(start), Math.toIntExact(size)).order(bytes.order());
  }

  private static ByteBuffer mapped(ByteBuffer elf, ByteBuffer ph, long address) throws IOException {
    for (int p = 0; p < ph.limit(); p += 56) {
      if (ph.getInt(p) != 1) continue; // PT_LOAD
      long offset = Math.subtractExact(address, ph.getLong(p + 16)), size = ph.getLong(p + 32);
      if (offset >= 0 && offset < size)
        return part(elf, Math.addExact(ph.getLong(p + 8), offset), size - offset);
    }
    throw new IOException("unmapped dynamic address");
  }

  // As in elfloader.c, the highest nonempty bucket begins the last GNU hash chain.
  private static int symbolCount(ByteBuffer hash) throws IOException {
    int buckets = hash.getInt(0), first = hash.getInt(4), words = hash.getInt(8);
    if (buckets <= 0 || first < 0 || words <= 0) throw new IOException("invalid DT_GNU_HASH");
    int start = Math.toIntExact(16L + words * 8L);
    int end = Math.toIntExact(start + buckets * 4L);
    int last = 0;
    for (int pos = start; pos < end; pos += 4) last = Math.max(last, hash.getInt(pos));
    if (last < first) return first;
    int pos = Math.toIntExact(end + (last - first) * 4L);
    while ((hash.getInt(pos) & 1) == 0) {
      pos += 4;
      last++;
    }
    return Math.incrementExact(last);
  }

  private static String string(ByteBuffer names, int at) {
    int end = at;
    while (names.get(end) != 0) end++;
    return StandardCharsets.UTF_8.decode(names.slice(at, end - at)).toString();
  }
}
