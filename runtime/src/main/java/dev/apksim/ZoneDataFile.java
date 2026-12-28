package dev.apksim;

import android.system.ErrnoException;
import android.system.OsConstants;
import com.android.i18n.timezone.TimeZoneDataFiles;
import com.android.i18n.timezone.internal.BufferIterator;
import java.io.IOException;
import org.robolectric.shadows.ShadowMemoryMappedFileS;

/** The Android framework's own tzdata for ZoneInfoDb, on both hosts. Its uninstrumented
 * MemoryMappedFile otherwise opens a missing system module and calls Android-only Memory.peek natives. */
public final class ZoneDataFile implements AutoCloseable {
  private final Data data;

  private static final class Data extends ShadowMemoryMappedFileS {
    Data(byte[] content) { bytes = content; }
    @Override public void close() { bytes = null; }
  }

  private ZoneDataFile(byte[] bytes) {
    data = new Data(bytes);
  }

  public static ZoneDataFile mmapRO(String file) throws ErrnoException {
    if (!TimeZoneDataFiles.getTimeZoneModuleTzFile("tzdata").equals(file))
      throw new ErrnoException("open", OsConstants.ENOENT);
    try (var in = ZoneDataFile.class.getResourceAsStream("/usr/share/zoneinfo/tzdata")) {
      if (in == null) throw new ErrnoException("open", OsConstants.ENOENT);
      return new ZoneDataFile(in.readAllBytes());
    } catch (IOException e) {
      throw new ErrnoException("read", OsConstants.EIO, e);
    }
  }

  public BufferIterator bigEndianIterator() {
    return data.bigEndianIterator();
  }

  public int size() { return data.size(); }

  @Override public void close() { data.close(); }
}
