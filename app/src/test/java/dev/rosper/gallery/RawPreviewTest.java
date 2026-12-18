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
  public void locatesCanonCr3PortraitOrientationFromSiblingCmt1Box() throws Exception {
    byte[] canonUuid = {
      (byte) 0x85, (byte) 0xc0, (byte) 0xb6, (byte) 0x87,
      (byte) 0x82, (byte) 0x0f, (byte) 0x11, (byte) 0xe0,
      (byte) 0x81, (byte) 0x11, (byte) 0xf4, (byte) 0xce,
      (byte) 0x46, (byte) 0x2b, (byte) 0x6a, (byte) 0x48
    };

    // Case 1: Little-endian CMT1 (Orientation = 6 / ROTATE_90) BEFORE PRVW.
    byte[] cmt1Le = buildCmt1Box(ByteOrder.LITTLE_ENDIAN, 6);
    File leFile = tmp.newFile("portrait_le.cr3");
    int leExpectedOff = writeCr3WithCmt1(leFile, canonUuid, cmt1Le, 2500, true);
    try (FileChannel ch = FileChannel.open(leFile.toPath(), StandardOpenOption.READ)) {
      RawPreview.Location loc = RawPreview.locate(ch);
      assertNotNull(loc);
      assertEquals(leExpectedOff, loc.offset());
      assertEquals(2500, loc.length());
      assertEquals(6, loc.orientation());
    }

    // Case 2: Big-endian CMT1 (Orientation = 8 / ROTATE_270) AFTER PRVW.
    byte[] cmt1Be = buildCmt1Box(ByteOrder.BIG_ENDIAN, 8);
    File beFile = tmp.newFile("portrait_be.cr3");
    int beExpectedOff = writeCr3WithCmt1(beFile, canonUuid, cmt1Be, 3200, false);
    try (FileChannel ch = FileChannel.open(beFile.toPath(), StandardOpenOption.READ)) {
      RawPreview.Location loc = RawPreview.locate(ch);
      assertNotNull(loc);
      assertEquals(beExpectedOff, loc.offset());
      assertEquals(3200, loc.length());
      assertEquals(8, loc.orientation());
    }
  }

  @Test
  public void locatesChainedIfd1AfterIfd0Exceeding256Entries() throws Exception {
    File f = tmp.newFile("many_entries.dng");
    int rawCount = 300;
    int ifd0Offset = 8;
    int ifd1Offset = ifd0Offset + 2 + rawCount * 12 + 4 + 16;
    int smallOff = ifd1Offset + 64;
    int smallLen = 1536;
    int largeOff = smallOff + smallLen + 64;
    int largeLen = 6144;

    byte[] data = new byte[largeOff + largeLen];
    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    bb.put((byte) 'I').put((byte) 'I');
    bb.putShort((short) 0x002A);
    bb.putInt(ifd0Offset);

    // IFD0: 300 entries (> MAX_IFD_ENTRIES = 256). Entry 0 has Orientation=6, entries 1..2 have a
    // small thumbnail, entry 256 has a decoy value that would misdirect a buggy clamped nextIfd,
    // and the real nextIfd after entry 299 points to IFD1.
    bb.position(ifd0Offset);
    bb.putShort((short) rawCount);
    putIfdEntry(bb, 0x0112, 3, 1, 6);
    putIfdEntry(bb, 0x0201, 4, 1, smallOff);
    putIfdEntry(bb, 0x0202, 4, 1, smallLen);
    for (int i = 3; i < rawCount; i++) {
      putIfdEntry(bb, 0x9000 + i, 4, 1, i);
    }
    bb.putInt(ifd1Offset);

    // IFD1: points to the full-size preview JPEG.
    bb.position(ifd1Offset);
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

  private static byte[] buildCmt1Box(ByteOrder tiffOrder, int orientation) {
    // 8-byte box header + 8-byte TIFF header + 2-byte count + 2x12-byte IFD entries + 4-byte nextIFD
    int tiffLen = 8 + 2 + 24 + 4;
    int boxSize = 8 + tiffLen;
    byte[] box = new byte[boxSize];
    ByteBuffer header = ByteBuffer.wrap(box, 0, 8).order(ByteOrder.BIG_ENDIAN);
    header.putInt(boxSize);
    header.put("CMT1".getBytes(StandardCharsets.US_ASCII));

    ByteBuffer tiff = ByteBuffer.wrap(box, 8, tiffLen).order(tiffOrder);
    if (tiffOrder == ByteOrder.LITTLE_ENDIAN) {
      tiff.put((byte) 'I').put((byte) 'I');
    } else {
      tiff.put((byte) 'M').put((byte) 'M');
    }
    tiff.putShort((short) 0x002A);
    tiff.putInt(8);
    tiff.putShort((short) 2);
    putIfdEntry(tiff, 0x0100, 4, 1, 6000); // ImageWidth
    putIfdEntry(tiff, 0x0112, 3, 1, orientation); // Orientation (SHORT, left-justified in value field)
    tiff.putInt(0);
    return box;
  }

  private static int writeCr3WithCmt1(
      File out, byte[] canonUuid, byte[] cmt1Box, int jpegLen, boolean cmt1First) throws Exception {
    byte[] jpeg = fakeJpeg(jpegLen);
    int prvwSize = 8 + 16 + jpegLen;
    int uuidSize = 8 + 16 + cmt1Box.length + prvwSize;
    int moovSize = 8 + uuidSize;
    int ftypSize = 16;

    byte[] data = new byte[ftypSize + moovSize];
    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
    bb.putInt(ftypSize);
    bb.put("ftypcrx \0\0\0\0".getBytes(StandardCharsets.US_ASCII));
    bb.putInt(moovSize);
    bb.put("moov".getBytes(StandardCharsets.US_ASCII));
    bb.putInt(uuidSize);
    bb.put("uuid".getBytes(StandardCharsets.US_ASCII));
    bb.put(canonUuid);
    if (cmt1First) bb.put(cmt1Box);
    bb.putInt(prvwSize);
    bb.put("PRVW".getBytes(StandardCharsets.US_ASCII));
    bb.putInt(0);
    bb.putShort((short) 1620);
    bb.putShort((short) 1080);
    bb.putInt(0);
    bb.putInt(jpegLen);
    int expectedOffset = bb.position();
    bb.put(jpeg);
    if (!cmt1First) bb.put(cmt1Box);

    try (RandomAccessFile raf = new RandomAccessFile(out, "rw")) {
      raf.write(data);
    }
    return expectedOffset;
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
