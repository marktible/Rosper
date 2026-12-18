package dev.rosper.gallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import androidx.exifinterface.media.ExifInterface;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayDeque;
import java.util.HashSet;

/**
 * Fast, seek-based embedded JPEG preview extractor for Camera RAW files (DNG, CR2, CR3, NEF, NRW,
 * ARW, ORF, PEF, SRW, RAF, RW2). Reads only container headers/IFDs rather than full sensor data.
 */
final class RawPreview {
  private static final int MAX_PREVIEW_BYTES = 24 * 1024 * 1024;
  private static final int MIN_PREVIEW_BYTES = 1024;
  private static final int MAX_IFDS = 32;
  private static final int MAX_IFD_ENTRIES = 256;
  private static final int MAX_BOXES = 256;
  private static final int MAX_BOX_DEPTH = 5;

  private static final byte[] CANON_CR3_UUID = {
    (byte) 0x85,
    (byte) 0xc0,
    (byte) 0xb6,
    (byte) 0x87,
    (byte) 0x82,
    (byte) 0x0f,
    (byte) 0x11,
    (byte) 0xe0,
    (byte) 0x81,
    (byte) 0x11,
    (byte) 0xf4,
    (byte) 0xce,
    (byte) 0x46,
    (byte) 0x2b,
    (byte) 0x6a,
    (byte) 0x48
  };

  record Location(long offset, int length, int orientation) {}

  private RawPreview() {}

  static Bitmap decode(Context ctx, Uri uri, int maxEdge) throws IOException {
    Location location = null;
    byte[] jpegBytes = null;
    try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r")) {
      if (pfd != null) {
        try (ParcelFileDescriptor.AutoCloseInputStream stream =
            new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
          FileChannel ch = stream.getChannel();
          location = locate(ch);
          if (location != null) {
            jpegBytes = readRange(ch, location.offset(), location.length());
          }
        } catch (IOException | RuntimeException ignored) {
          // Non-seekable stream or unsupported provider; fall back to ExifInterface below.
        }
      }
    }
    if (jpegBytes != null) {
      Bitmap b = decodeJpeg(jpegBytes, maxEdge, location.orientation());
      if (b != null) return b;
    }
    return decodeExifThumbnail(ctx, uri);
  }

  private static Bitmap decodeJpeg(byte[] jpeg, int maxEdge, int containerOrientation) {
    BitmapFactory.Options opts = new BitmapFactory.Options();
    opts.inJustDecodeBounds = true;
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opts);
    if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
    int longest = Math.max(opts.outWidth, opts.outHeight);
    int sample = 1;
    if (maxEdge > 0 && longest > maxEdge) {
      while (longest / (sample * 2) >= maxEdge) sample *= 2;
    }
    opts.inJustDecodeBounds = false;
    opts.inSampleSize = sample;
    Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opts);
    if (bitmap == null) return null;
    int orientation = containerOrientation;
    if (orientation <= 1) {
      try {
        ExifInterface exif = new ExifInterface(new ByteArrayInputStream(jpeg));
        orientation =
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
      } catch (IOException | RuntimeException ignored) {
      }
    }
    return applyOrientation(bitmap, orientation);
  }

  private static Bitmap decodeExifThumbnail(Context ctx, Uri uri) throws IOException {
    try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
      if (in == null) return null;
      ExifInterface exif = new ExifInterface(in);
      Bitmap b = exif.getThumbnailBitmap();
      if (b == null) return null;
      return applyOrientation(
          b, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL));
    }
  }

  private static Bitmap applyOrientation(Bitmap b, int orientation) {
    Matrix transform = new Matrix();
    switch (orientation) {
      case ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.postScale(-1f, 1f);
      case ExifInterface.ORIENTATION_ROTATE_180 -> transform.postRotate(180f);
      case ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.postScale(1f, -1f);
      case ExifInterface.ORIENTATION_TRANSPOSE -> {
        transform.postRotate(90f);
        transform.postScale(-1f, 1f);
      }
      case ExifInterface.ORIENTATION_ROTATE_90 -> transform.postRotate(90f);
      case ExifInterface.ORIENTATION_TRANSVERSE -> {
        transform.postRotate(270f);
        transform.postScale(-1f, 1f);
      }
      case ExifInterface.ORIENTATION_ROTATE_270 -> transform.postRotate(270f);
      default -> {
        return b;
      }
    }
    Bitmap rotated = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), transform, true);
    if (rotated != b) b.recycle();
    return rotated;
  }

  static Location locate(FileChannel ch) throws IOException {
    long fileSize = ch.size();
    if (fileSize < 32) return null;
    byte[] head = readRange(ch, 0, 16);
    if (head == null) return null;
    if (matchesAscii(head, 0, "FUJIFILMCCD-RAW ")) {
      return locateRaf(ch, fileSize);
    }
    if (matchesAscii(head, 4, "ftyp")
        && (matchesAscii(head, 8, "crx ") || matchesAscii(head, 8, "CR3 "))) {
      return locateCr3(ch, fileSize);
    }
    if ((head[0] == 'I' && head[1] == 'I') || (head[0] == 'M' && head[1] == 'M')) {
      boolean le = head[0] == 'I';
      int magic = u16(head, 2, le);
      if (magic == 0x002A || (le && (magic == 0x4F52 || magic == 0x5352 || magic == 0x0055))) {
        return locateTiff(ch, fileSize, le, u32(head, 4, le));
      }
    }
    return null;
  }

  private static Location locateRaf(FileChannel ch, long fileSize) throws IOException {
    byte[] table = readRange(ch, 84, 8);
    if (table == null) return null;
    long offset = u32(table, 0, false);
    long length = u32(table, 4, false);
    if (!validJpeg(ch, fileSize, offset, length)) return null;
    return new Location(offset, (int) length, 0);
  }

  private static Location locateCr3(FileChannel ch, long fileSize) throws IOException {
    ArrayDeque<long[]> stack = new ArrayDeque<>();
    stack.push(new long[] {0L, fileSize, 0L});
    Location best = null;
    int orientation = 0;
    int boxesSeen = 0;
    byte[] header = new byte[8];
    byte[] extSize = new byte[8];
    while (!stack.isEmpty() && boxesSeen < MAX_BOXES) {
      long[] frame = stack.pop();
      long pos = frame[0];
      long end = frame[1];
      long depth = frame[2];
      while (pos + 8 <= end && boxesSeen < MAX_BOXES) {
        boxesSeen++;
        int hdrLen = readInto(ch, pos, header, 8);
        if (hdrLen < 8) break;
        long boxSize = u32(header, 0, false);
        long headerSize = 8;
        if (boxSize == 1) {
          if (pos + 16 > end || readInto(ch, pos + 8, extSize, 8) < 8) break;
          boxSize = u64(extSize, 0);
          headerSize = 16;
        } else if (boxSize == 0) {
          boxSize = end - pos;
        }
        if (boxSize < headerSize || pos + boxSize > end) break;
        long payloadStart = pos + headerSize;
        long payloadEnd = pos + boxSize;
        if (matchesAscii(header, 4, "PRVW") || matchesAscii(header, 4, "THMB")) {
          Location found = extractCr3Jpeg(ch, fileSize, payloadStart, payloadEnd);
          if (found != null && (best == null || found.length() > best.length())) {
            best = found;
          }
        } else if (matchesAscii(header, 4, "CMT1") && orientation == 0) {
          orientation = readTiffOrientation(ch, payloadStart, payloadEnd);
        } else if (depth < MAX_BOX_DEPTH) {
          if (matchesAscii(header, 4, "moov")
              || matchesAscii(header, 4, "trak")
              || matchesAscii(header, 4, "mdia")
              || matchesAscii(header, 4, "minf")
              || matchesAscii(header, 4, "stbl")) {
            stack.push(new long[] {payloadStart, payloadEnd, depth + 1});
          } else if (matchesAscii(header, 4, "uuid") && payloadStart + 16 < payloadEnd) {
            byte[] uuid = readRange(ch, payloadStart, 16);
            if (uuid != null && bytesEqual(uuid, CANON_CR3_UUID)) {
              stack.push(new long[] {payloadStart + 16, payloadEnd, depth + 1});
            }
          }
        }
        pos = payloadEnd;
      }
    }
    if (best != null && best.orientation() == 0 && orientation != 0) {
      return new Location(best.offset(), best.length(), orientation);
    }
    return best;
  }

  private static int readTiffOrientation(FileChannel ch, long tiffStart, long tiffEnd)
      throws IOException {
    long tiffLen = tiffEnd - tiffStart;
    if (tiffLen < 16) return 0;
    byte[] head = readRange(ch, tiffStart, 8);
    if (head == null) return 0;
    boolean le;
    if (head[0] == 'I' && head[1] == 'I') le = true;
    else if (head[0] == 'M' && head[1] == 'M') le = false;
    else return 0;
    if (u16(head, 2, le) != 0x002A) return 0;
    long ifdRel = u32(head, 4, le);
    if (ifdRel < 8 || ifdRel + 2 > tiffLen) return 0;
    long ifdOffset = tiffStart + ifdRel;
    byte[] countBuf = readRange(ch, ifdOffset, 2);
    if (countBuf == null) return 0;
    int rawCount = u16(countBuf, 0, le);
    int maxEntries = (int) Math.min(MAX_IFD_ENTRIES, (tiffEnd - ifdOffset - 2) / 12L);
    int entryCount = Math.min(rawCount, Math.max(0, maxEntries));
    if (entryCount == 0) return 0;
    byte[] table = readRange(ch, ifdOffset + 2, entryCount * 12);
    if (table == null) return 0;
    for (int i = 0; i < entryCount; i++) {
      int base = i * 12;
      int tag = u16(table, base, le);
      if (tag != 0x0112) continue;
      int type = u16(table, base + 2, le);
      long count = u32(table, base + 4, le);
      if (count == 1) {
        int val = readScalar(table, base + 8, type, le);
        if (val >= 1 && val <= 8) return val;
      }
      return 0;
    }
    return 0;
  }

  private static Location extractCr3Jpeg(
      FileChannel ch, long fileSize, long payloadStart, long payloadEnd) throws IOException {
    long payloadLen = payloadEnd - payloadStart;
    if (payloadLen < 20) return null;
    int probeLen = (int) Math.min(36L, payloadLen);
    byte[] probe = readRange(ch, payloadStart, probeLen);
    if (probe == null) return null;
    for (int i = 0; i + 2 < probe.length; i++) {
      if ((probe[i] & 0xff) == 0xff
          && (probe[i + 1] & 0xff) == 0xd8
          && (probe[i + 2] & 0xff) == 0xff) {
        long jpegStart = payloadStart + i;
        long declaredLen = i >= 4 ? u32(probe, i - 4, false) : 0L;
        long remaining = payloadEnd - jpegStart;
        long jpegLen =
            declaredLen >= MIN_PREVIEW_BYTES && declaredLen <= remaining ? declaredLen : remaining;
        if (jpegLen >= MIN_PREVIEW_BYTES
            && jpegLen <= MAX_PREVIEW_BYTES
            && jpegStart + jpegLen <= fileSize) {
          return new Location(jpegStart, (int) jpegLen, 0);
        }
      }
    }
    return null;
  }

  private static Location locateTiff(FileChannel ch, long fileSize, boolean le, long firstIfd)
      throws IOException {
    ArrayDeque<Long> queue = new ArrayDeque<>();
    HashSet<Long> visited = new HashSet<>();
    if (firstIfd >= 8 && firstIfd < fileSize) queue.add(firstIfd);
    Location best = null;
    int orientation = 0;
    int ifdsVisited = 0;
    while (!queue.isEmpty() && ifdsVisited < MAX_IFDS) {
      long ifdOffset = queue.removeFirst();
      if (ifdOffset < 8 || ifdOffset + 2 > fileSize || !visited.add(ifdOffset)) continue;
      ifdsVisited++;
      byte[] countBuf = readRange(ch, ifdOffset, 2);
      if (countBuf == null) continue;
      int rawCount = u16(countBuf, 0, le);
      int entryCount = Math.min(rawCount, MAX_IFD_ENTRIES);
      boolean readNextInline = rawCount == entryCount && entryCount > 0;
      long tableBytes = (long) entryCount * 12L + (readNextInline ? 4L : 0L);
      if (ifdOffset + 2 + tableBytes > fileSize) {
        entryCount = (int) Math.max(0L, (fileSize - ifdOffset - 2) / 12L);
        readNextInline = false;
        tableBytes = (long) entryCount * 12L;
      }
      if (entryCount > 0) {
        byte[] table = readRange(ch, ifdOffset + 2, (int) tableBytes);
        if (table == null) continue;
        long jpegOff = -1L;
        long jpegLen = -1L;
        long stripOff = -1L;
        long stripLen = -1L;
        int compression = 0;
        for (int i = 0; i < entryCount; i++) {
          int base = i * 12;
          int tag = u16(table, base, le);
          int type = u16(table, base + 2, le);
          long count = u32(table, base + 4, le);
          long valOrOff = u32(table, base + 8, le);
          switch (tag) {
            case 0x0112 -> { // Orientation
              if (orientation == 0 && count == 1) {
                orientation = readScalar(table, base + 8, type, le);
              }
            }
            case 0x0103 -> { // Compression
              if (count == 1) compression = readScalar(table, base + 8, type, le);
            }
            case 0x0201 -> { // JPEGInterchangeFormat
              if (count == 1) jpegOff = readScalarLong(table, base + 8, type, le);
            }
            case 0x0202 -> { // JPEGInterchangeFormatLength
              if (count == 1) jpegLen = readScalarLong(table, base + 8, type, le);
            }
            case 0x0111 -> { // StripOffsets
              if (count == 1) stripOff = readScalarLong(table, base + 8, type, le);
            }
            case 0x0117 -> { // StripByteCounts
              if (count == 1) stripLen = readScalarLong(table, base + 8, type, le);
            }
            case 0x002E -> { // Panasonic RW2 JpgFromRaw (UNDEFINED byte array)
              if (count >= MIN_PREVIEW_BYTES && count <= MAX_PREVIEW_BYTES) {
                if (validJpeg(ch, fileSize, valOrOff, count)
                    && (best == null || count > best.length())) {
                  best = new Location(valOrOff, (int) count, orientation);
                }
              }
            }
            case 0x014A -> { // SubIFDs
              if (count == 1) {
                queue.add(valOrOff);
              } else if (count > 1 && count <= 16 && valOrOff + count * 4L <= fileSize) {
                byte[] sub = readRange(ch, valOrOff, (int) (count * 4L));
                if (sub != null) {
                  for (int s = 0; s < count; s++) queue.add(u32(sub, s * 4, le));
                }
              }
            }
            default -> {}
          }
        }
        if (jpegOff > 0 && jpegLen > 0 && validJpeg(ch, fileSize, jpegOff, jpegLen)) {
          if (best == null || jpegLen > best.length()) {
            best = new Location(jpegOff, (int) jpegLen, orientation);
          }
        }
        if (stripOff > 0
            && stripLen >= 4096
            && (compression == 6 || compression == 7 || compression == 0)
            && validJpeg(ch, fileSize, stripOff, stripLen)) {
          if (best == null || stripLen > best.length()) {
            best = new Location(stripOff, (int) stripLen, orientation);
          }
        }
        if (readNextInline && table.length >= entryCount * 12 + 4) {
          long nextIfd = u32(table, entryCount * 12, le);
          if (nextIfd >= 8 && nextIfd < fileSize) queue.add(nextIfd);
        }
      }
      if (!readNextInline) {
        long nextIfdPos = ifdOffset + 2L + (long) rawCount * 12L;
        if (nextIfdPos >= 8L && nextIfdPos <= fileSize - 4L) {
          byte[] nextBuf = readRange(ch, nextIfdPos, 4);
          if (nextBuf != null) {
            long nextIfd = u32(nextBuf, 0, le);
            if (nextIfd >= 8 && nextIfd < fileSize) queue.add(nextIfd);
          }
        }
      }
    }
    if (best != null && best.orientation() == 0 && orientation != 0) {
      return new Location(best.offset(), best.length(), orientation);
    }
    return best;
  }

  private static boolean validJpeg(FileChannel ch, long fileSize, long offset, long length)
      throws IOException {
    if (offset < 0
        || length < MIN_PREVIEW_BYTES
        || length > MAX_PREVIEW_BYTES
        || offset + length > fileSize) {
      return false;
    }
    byte[] soi = readRange(ch, offset, 3);
    return soi != null
        && (soi[0] & 0xff) == 0xff
        && (soi[1] & 0xff) == 0xd8
        && (soi[2] & 0xff) == 0xff;
  }

  private static int readScalar(byte[] buf, int pos, int type, boolean le) {
    return type == 3 ? u16(buf, pos, le) : (int) u32(buf, pos, le);
  }

  private static long readScalarLong(byte[] buf, int pos, int type, boolean le) {
    return type == 3 ? u16(buf, pos, le) : u32(buf, pos, le);
  }

  private static byte[] readRange(FileChannel ch, long offset, int length) throws IOException {
    if (offset < 0 || length <= 0 || offset + length > ch.size()) return null;
    byte[] out = new byte[length];
    return readInto(ch, offset, out, length) == length ? out : null;
  }

  private static int readInto(FileChannel ch, long offset, byte[] out, int length)
      throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(out, 0, length);
    long pos = offset;
    int total = 0;
    while (total < length) {
      int n = ch.read(buf, pos);
      if (n <= 0) break;
      pos += n;
      total += n;
    }
    return total;
  }

  private static int u16(byte[] b, int off, boolean le) {
    return le
        ? (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
        : ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
  }

  private static long u32(byte[] b, int off, boolean le) {
    return le
        ? (b[off] & 0xffL)
            | ((b[off + 1] & 0xffL) << 8)
            | ((b[off + 2] & 0xffL) << 16)
            | ((b[off + 3] & 0xffL) << 24)
        : ((b[off] & 0xffL) << 24)
            | ((b[off + 1] & 0xffL) << 16)
            | ((b[off + 2] & 0xffL) << 8)
            | (b[off + 3] & 0xffL);
  }

  private static long u64(byte[] b, int off) {
    return (u32(b, off, false) << 32) | u32(b, off + 4, false);
  }

  private static boolean matchesAscii(byte[] b, int off, String ascii) {
    if (off + ascii.length() > b.length) return false;
    for (int i = 0; i < ascii.length(); i++) {
      if ((b[off + i] & 0xff) != ascii.charAt(i)) return false;
    }
    return true;
  }

  private static boolean bytesEqual(byte[] a, byte[] b) {
    if (a.length != b.length) return false;
    for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
    return true;
  }
}
