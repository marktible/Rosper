package dev.rosper.gallery;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

public class SettingsTest {
  private static Library.Item item(String name, String mime, boolean video) {
    return new Library.Item(null, name, mime, "DCIM/Camera/", 0L, 1024L, 0L, video);
  }

  @Test
  public void categoryFromNameHandlesValidNullAndUnknown() {
    assertEquals(GallerySettings.Category.HOME, GallerySettings.Category.fromName(null));
    assertEquals(GallerySettings.Category.HOME, GallerySettings.Category.fromName("NOPE"));
    assertEquals(
        GallerySettings.Category.APPEARANCE, GallerySettings.Category.fromName("APPEARANCE"));
    assertEquals(GallerySettings.Category.GRID, GallerySettings.Category.fromName("GRID"));
    assertEquals(GallerySettings.Category.VIEWER, GallerySettings.Category.fromName("VIEWER"));
    assertEquals(GallerySettings.Category.SHARING, GallerySettings.Category.fromName("SHARING"));
    assertEquals(GallerySettings.Category.LIBRARY, GallerySettings.Category.fromName("LIBRARY"));
  }

  @Test
  public void shareQualityValuesAndLabelsClampSafely() {
    assertEquals(85, GallerySettings.shareQualityValue(-5));
    assertEquals(85, GallerySettings.shareQualityValue(0));
    assertEquals(92, GallerySettings.shareQualityValue(1));
    assertEquals(97, GallerySettings.shareQualityValue(2));
    assertEquals(97, GallerySettings.shareQualityValue(99));
    assertEquals("Balanced (85%)", GallerySettings.shareQualityLabel(0));
    assertEquals("High (92%)", GallerySettings.shareQualityLabel(1));
    assertEquals("Maximum (97%)", GallerySettings.shareQualityLabel(2));
  }

  @Test
  public void needsJxlConversionRespectsToggleAndMimeTypes() {
    var jpg = item("photo.jpg", "image/jpeg", false);
    var mp4 = item("clip.mp4", "video/mp4", true);
    var jxl = item("pic.jxl", "image/jxl", false);
    var jpxl = item("alt.JPXL", "application/octet-stream", false);

    assertFalse(GallerySettings.needsJxlConversion(List.of(jxl), false));
    assertFalse(GallerySettings.needsJxlConversion(List.of(jpg, mp4), true));
    assertFalse(GallerySettings.needsJxlConversion(List.of(), true));
    assertFalse(GallerySettings.needsJxlConversion(null, true));
    assertTrue(GallerySettings.needsJxlConversion(List.of(jxl), true));
    assertTrue(GallerySettings.needsJxlConversion(List.of(jpg, jxl), true));
    assertTrue(GallerySettings.needsJxlConversion(List.of(jpxl), true));
  }

  @Test
  public void sharedJpegFileNameSanitizesStripsAndDeduplicates() {
    Set<String> used = new HashSet<>();
    assertEquals("IMG_001.jpg", GallerySettings.sharedJpegFileName("IMG_001.jxl", used));
    assertEquals("IMG_001_2.jpg", GallerySettings.sharedJpegFileName("IMG_001.JXL", used));
    assertEquals("img_001_3.jpg", GallerySettings.sharedJpegFileName("img_001.jpxl", used));
    assertEquals("a_b_c.jpg", GallerySettings.sharedJpegFileName("a/b:c*.jxl", used));
    assertEquals("photo.jpg", GallerySettings.sharedJpegFileName("...jxl", used));
    assertEquals("photo_2.jpg", GallerySettings.sharedJpegFileName("", used));

    String longName = "x".repeat(120) + ".jxl";
    String result = GallerySettings.sharedJpegFileName(longName, used);
    assertTrue(result.endsWith(".jpg"));
    assertTrue(result.length() <= 84);
  }

  @Test
  public void isStaleSharedFileUsesTtlBoundary() {
    long ttl = GallerySettings.SHARED_FILE_TTL_MS;
    assertFalse(GallerySettings.isStaleSharedFile(1000L, 1000L, ttl));
    assertFalse(GallerySettings.isStaleSharedFile(1000L, 500L, ttl));
    assertFalse(GallerySettings.isStaleSharedFile(1000L, 1000L + ttl - 1L, ttl));
    assertTrue(GallerySettings.isStaleSharedFile(1000L, 1000L + ttl, ttl));
    assertTrue(GallerySettings.isStaleSharedFile(1000L, 1000L + ttl + 60_000L, ttl));
  }

  @Test
  public void injectExifApp1InsertsAfterSoiAndReplacesExistingExif() {
    byte[] jpeg = {
      (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xDB, 0x00, 0x04, 0x01, 0x02,
      (byte) 0xFF, (byte) 0xD9
    };
    byte[] tiffLE = {'I', 'I', 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00};
    byte[] out = GallerySettings.injectExifApp1(jpeg, tiffLE);
    assertNotSame(jpeg, out);
    assertEquals(0xFF, out[0] & 0xFF);
    assertEquals(0xD8, out[1] & 0xFF);
    assertEquals(0xFF, out[2] & 0xFF);
    assertEquals(0xE1, out[3] & 0xFF);
    int segLen = ((out[4] & 0xFF) << 8) | (out[5] & 0xFF);
    assertEquals(2 + 6 + tiffLE.length, segLen);
    assertEquals("Exif\0\0", new String(out, 6, 6, StandardCharsets.US_ASCII));
    for (int i = 0; i < tiffLE.length; i++) assertEquals(tiffLE[i], out[12 + i]);
    // Original body follows immediately.
    assertEquals(0xFF, out[12 + tiffLE.length] & 0xFF);
    assertEquals(0xDB, out[13 + tiffLE.length] & 0xFF);

    // Replacing existing APP1 Exif with big-endian TIFF must not duplicate APP1.
    byte[] tiffBE = {'M', 'M', 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08, 0x01, 0x02, 0x03, 0x04};
    byte[] replaced = GallerySettings.injectExifApp1(out, tiffBE);
    int replacedLen = ((replaced[4] & 0xFF) << 8) | (replaced[5] & 0xFF);
    assertEquals(2 + 6 + tiffBE.length, replacedLen);
    assertEquals('M', replaced[12]);
    assertEquals(0xFF, replaced[12 + tiffBE.length] & 0xFF);
    assertEquals(0xDB, replaced[13 + tiffBE.length] & 0xFF);
  }

  @Test
  public void injectExifApp1RejectsInvalidInputs() {
    byte[] notJpeg = {0x00, 0x01, 0x02, 0x03, 0x04};
    byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};
    byte[] validTiff = {'I', 'I', 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00};
    byte[] badTiff = {'X', 'X', 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
    byte[] hugeTiff = new byte[GallerySettings.MAX_EXIF_TIFF_BYTES + 1];
    hugeTiff[0] = 'I';
    hugeTiff[1] = 'I';
    hugeTiff[2] = 0x2A;

    assertSame(notJpeg, GallerySettings.injectExifApp1(notJpeg, validTiff));
    assertSame(jpeg, GallerySettings.injectExifApp1(jpeg, null));
    assertSame(jpeg, GallerySettings.injectExifApp1(jpeg, badTiff));
    assertSame(jpeg, GallerySettings.injectExifApp1(jpeg, hugeTiff));
  }

  @Test
  public void categorySummariesFormatClearly() {
    assertEquals(
        "System default · Dynamic color",
        GallerySettings.appearanceSummary(1, false, true, false));
    assertEquals(
        "Dark · Pure black · Black viewer",
        GallerySettings.appearanceSummary(2, true, true, true));
    assertEquals("Auto columns · Standard · Day", GallerySettings.gridSummary(0, 1, false));
    assertEquals(0, GallerySettings.DEFAULT_SIZE_CHOICE);
    assertEquals(
        "Auto columns · Small · Day",
        GallerySettings.gridSummary(0, GallerySettings.DEFAULT_SIZE_CHOICE, false));
    assertEquals("4 columns · Month", GallerySettings.gridSummary(3, 1, true));
    assertEquals("2.5× zoom · Autoplay · HDR Full", GallerySettings.viewerSummary(1, true, 0));
    assertEquals("4× zoom · Manual play · HDR Low", GallerySettings.viewerSummary(2, false, 2));
    assertEquals("Share original JPEG XL files", GallerySettings.sharingSummary(false, 1));
    assertEquals("Convert JXL to JPEG (92%)", GallerySettings.sharingSummary(true, 1));
    assertEquals("Folders, cache & Trash", GallerySettings.librarySummary(0, 0, 0, "Calculating…"));
    assertEquals(
        "2 folders · 1 hidden · 3 in Trash · 12 MB cache",
        GallerySettings.librarySummary(2, 1, 3, "12 MB"));
  }

  @Test
  public void scaledDurationMatchesExpectations() {
    assertEquals(0, GallerySettings.scaledDuration(200, false, 1f));
    assertEquals(0, GallerySettings.scaledDuration(0, true, 1f));
    assertEquals(200, GallerySettings.scaledDuration(200, true, 1f));
    assertEquals(100, GallerySettings.scaledDuration(200, true, 2f));
    assertEquals(400, GallerySettings.scaledDuration(200, true, 0.5f));
  }
}
