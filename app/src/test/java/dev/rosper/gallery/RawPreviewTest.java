package dev.rosper.gallery;

import static org.junit.Assert.*;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RawPreviewTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  private static byte[] fakeJpeg(int size) {
    byte[] buf = new byte[size];
    buf[0] = (byte) 0xff;
    buf[1] = (byte) 0xd8;
    buf[2] = (byte) 0xff;
    buf[3] = (byte) 0xe1;
    buf[size - 2] = (byte) 0xff;
    buf[size - 1] = (byte) 0xd9;
    return buf;
  }

  @Test
  public void locatesFujifilmRafPreview() throws Exception {
    File f = tmp.newFile("sample.raf");
    int jpegOffset = 160;
    int jpegLength = 4096;
    byte[] data = new byte[jpegOffset + jpegLength];
    byte[] magic = "FUJIFILMCCD-RAW ".getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(magic, 0, data, 0, magic.length);
    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
    bb.putInt(84, jpegOffset);
    bb.putInt(88, jpegLength);
    System.arraycopy(fakeJpeg(jpegLength), 0, data, jpegOffset, jpegLength);
    try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
      raf.write(data);
    }
    try (FileChannel ch = FileChannel.open(f.toPath(), StandardOpenOption.READ)) {
      RawPreview.Location loc = RawPreview.locate(ch);
      assertNotNull(loc);
      assertEquals(jpegOffset, loc.offset());
      assertEquals(jpegLength, loc.length());
    }
  }

  @Test
  public void locatesLargestJpegAcrossTiffIfdAndSubIfdWithOrientation() throws Exception {
    File f = tmp.newFile("sample.dng");
    // Layout:
    // 0..8: TIFF header (II, 42, IFD0 @ 8)
    // 8..74: IFD0 (5 entries: Orientation=6, JPEGInterchangeFormat, JPEGInterchangeFormatLength,
    // SubIFDs, nextIFD=0)
    // 100..150: SubIFD (2 entries: JPEGInterchangeFormat, JPEGInterchangeFormatLength)
    // 200..2248: small thumb (2048 bytes)
    // 2400..10592: large preview (8192 bytes)
    int smallOff = 200, smallLen = 2048;
    int largeOff = 2400, largeLen = 8192;
    int subIfdOff = 100;
    byte[] data = new byte[largeOff + largeLen];
    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    bb.put((byte) 'I').put((byte) 'I');
    bb.putShort((short) 0x002A);
    bb.putInt(8);

    // IFD0 at 8: 4 entries
    bb.position(8);
    bb.putShort((short) 4);
    // Orientation = 6 (ROTATE_90)
    putIfdEntry(bb, 0x0112, 3, 1, 6);
    // Small thumbnail in IFD0
    putIfdEntry(bb, 0x0201, 4, 1, smallOff);
    putIfdEntry(bb, 0x0202, 4, 1, smallLen);
    // SubIFDs pointing to subIfdOff
    putIfdEntry(bb, 0x014A, 4, 1, subIfdOff);
    bb.putInt(0); // next IFD

    // SubIFD at 100: 2 entries pointing to large preview
    bb.position(subIfdOff);
    bb.putShort((short) 2);
    putIfdEntry(bb, 0x0201, 4, 1, largeOff);
    putIfdEntry(bb, 0x0202, 4, 1, largeLen);
    bb.putInt(0);

    System.arraycopy(fakeJpeg(smallLen), 0, data, smallOff, smallLen);
    System.arraycopy(fakeJpeg(largeLen), 0, data, largeOff, largeLen);
    try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
      raf.write(data);
    }
    try (FileChannel ch = FileChannel.open(f.toPath(), StandardOpenOption.READ)) {
      RawPreview.Location loc = RawPreview.locate(ch);
      assertNotNull(loc);
      assertEquals(largeOff, loc.offset());
      assertEquals(largeLen, loc.length());
      assertEquals(6, loc.orientation());
    }
  }

  @Test
  public void locatesPanasonicRw2JpgFromRawTag() throws Exception {
    File f = tmp.newFile("sample.rw2");
    int jpegOff = 64, jpegLen = 3072;
    byte[] data = new byte[jpegOff + jpegLen];
    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    bb.put((byte) 'I').put((byte) 'I');
    bb.putShort((short) 0x0055);
    bb.putInt(8);
    bb.position(8);
    bb.putShort((short) 1);
    putIfdEntry(bb, 0x002E, 7, jpegLen, jpegOff);
    bb.putInt(0);
    System.arraycopy(fakeJpeg(jpegLen), 0, data, jpegOff, jpegLen);
    try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
      raf.write(data);
    }
    try (FileChannel ch = FileChannel.open(f.toPath(), StandardOpenOption.READ)) {
      RawPreview.Location loc = RawPreview.locate(ch);
      assertNotNull(loc);
      assertEquals(jpegOff, loc.offset());
      assertEquals(jpegLen, loc.length());
    }
  }

  @Test
  public void locatesCanonCr3PrvwBoxInsideUuid() throws Exception {
    File f = tmp.newFile("sample.cr3");
    int jpegLen = 2500;
    byte[] jpeg = fakeJpeg(jpegLen);

    // Build PRVW box: 8 header + 16 PRVW meta (including u32 jpegLen at +12) + jpeg
    int prvwSize = 8 + 16 + jpegLen;
    // Build uuid box: 8 header + 16 Canon UUID + PRVW
    int uuidSize = 8 + 16 + prvwSize;
    // Build moov box: 8 header + uuid
    int moovSize = 8 + uuidSize;
    // Build ftyp box: 16 bytes (4 size + 4 "ftyp" + 4 "crx " + 4 version)
    int ftypSize = 16;

    byte[] data = new byte[ftypSize + moovSize];
    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
    // ftyp
    bb.putInt(ftypSize);
    bb.put("ftypcrx \0\0\0\0".getBytes(StandardCharsets.US_ASCII));
    // moov
    bb.putInt(moovSize);
    bb.put("moov".getBytes(StandardCharsets.US_ASCII));
    // uuid
    bb.putInt(uuidSize);
    bb.put("uuid".getBytes(StandardCharsets.US_ASCII));
    bb.put(
        new byte[] {
          (byte) 0x85, (byte) 0xc0, (byte) 0xb6, (byte) 0x87,
          (byte) 0x82, (byte) 0x0f, (byte) 0x11, (byte) 0xe0,
          (byte) 0x81, (byte) 0x11, (byte) 0xf4, (byte) 0xce,
          (byte) 0x46, (byte) 0x2b, (byte) 0x6a, (byte) 0x48
        });
    // PRVW
    bb.putInt(prvwSize);
    bb.put("PRVW".getBytes(StandardCharsets.US_ASCII));
    bb.putInt(0);
    bb.putShort((short) 1620);
    bb.putShort((short) 1080);
    bb.putInt(0);
    bb.putInt(jpegLen);
    int expectedOffset = bb.position();
    bb.put(jpeg);

    try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
      raf.write(data);
    }
    try (FileChannel ch = FileChannel.open(f.toPath(), StandardOpenOption.READ)) {
      RawPreview.Location loc = RawPreview.locate(ch);
      assertNotNull(loc);
      assertEquals(expectedOffset, loc.offset());
      assertEquals(jpegLen, loc.length());
    }
  }

  @Test
  public void rejectsTruncatedAndUnknownInputsSafely() throws Exception {
    File f = tmp.newFile("bad.raw");
    try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
      raf.write(new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
    }
    try (FileChannel ch = FileChannel.open(f.toPath(), StandardOpenOption.READ)) {
      assertNull(RawPreview.locate(ch));
    }
  }

  private static void putIfdEntry(ByteBuffer bb, int tag, int type, int count, int value) {
    bb.putShort((short) tag);
    bb.putShort((short) type);
    bb.putInt(count);
    if (type == 3 && count == 1) {
      bb.putShort((short) value);
      bb.putShort((short) 0);
    } else {
      bb.putInt(value);
    }
  }
}
