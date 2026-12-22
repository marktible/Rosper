package dev.rosper.gallery;

import static org.junit.Assert.*;

import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import androidx.exifinterface.media.ExifInterface;
import org.junit.Test;

public class ImagesTest {
  @Test
  public void cacheBucketQuantizesEdgesPredictably() {
    assertEquals(192, Images.cacheBucket(58));
    assertEquals(192, Images.cacheBucket(173));
    assertEquals(192, Images.cacheBucket(192));
    assertEquals(256, Images.cacheBucket(193));
    assertEquals(256, Images.cacheBucket(256));
    assertEquals(384, Images.cacheBucket(360));
    assertEquals(512, Images.cacheBucket(500));
    assertEquals(768, Images.cacheBucket(640));
    assertEquals(768, Images.cacheBucket(2000));
  }

  @Test
  public void shouldDiskCacheCoversJxlRawSlowFormatsAndSafUris() {
    var jxl = new Library.Item(null, "photo.jxl", "image/jxl", "DCIM/", 0, 100, 0, false);
    var raw = new Library.Item(null, "shot.cr3", "image/x-canon-cr3", "DCIM/", 0, 100, 0, false);
    var dng = new Library.Item(null, "shot.dng", "image/x-adobe-dng", "DCIM/", 0, 100, 0, false);
    var jp2 = new Library.Item(null, "scan.jp2", "image/jp2", "DCIM/", 0, 100, 0, false);
    var exr = new Library.Item(null, "hdr.exr", "", "DCIM/", 0, 100, 0, false);
    var tiff = new Library.Item(null, "print.TIFF", "image/tiff", "DCIM/", 0, 100, 0, false);
    var avif = new Library.Item(null, "shot.avif", "image/avif", "DCIM/", 0, 100, 0, false);
    var av2 = new Library.Item(null, "shot.av2", "image/av2", "DCIM/", 0, 100, 0, false);
    var av2f = new Library.Item(null, "shot.av2f", "", "DCIM/", 0, 100, 0, false);
    var jpg = new Library.Item(null, "pic.jpg", "image/jpeg", "DCIM/", 0, 100, 0, false);
    var heic = new Library.Item(null, "pic.heic", "image/heic", "DCIM/", 0, 100, 0, false);
    var largePng =
        new Library.Item(null, "tall.png", "image/png", "DCIM/", 0, 12L * 1024 * 1024, 0, false);
    var largeJpg =
        new Library.Item(null, "tall.jpg", "image/jpeg", "DCIM/", 0, 8L * 1024 * 1024, 0, false);
    var smallPng = new Library.Item(null, "small.png", "image/png", "DCIM/", 0, 1024, 0, false);
    var largeVideo =
        new Library.Item(null, "clip.mp4", "video/mp4", "DCIM/", 0, 50L * 1024 * 1024, 0, true);

    assertTrue(Images.shouldDiskCache(jxl));
    assertTrue(Images.shouldDiskCache(raw));
    assertTrue(Images.shouldDiskCache(dng));
    assertTrue(Images.shouldDiskCache(jp2));
    assertTrue(Images.shouldDiskCache(exr));
    assertTrue(Images.shouldDiskCache(tiff));
    assertTrue(Images.shouldDiskCache(avif));
    assertTrue(Images.shouldDiskCache(av2));
    assertTrue(Images.shouldDiskCache(av2f));
    assertTrue(Images.shouldDiskCache(largePng));
    assertTrue(Images.shouldDiskCache(largeJpg));
    assertFalse(Images.shouldDiskCache(smallPng));
    assertFalse(Images.shouldDiskCache(largeVideo));
    assertFalse(Images.shouldDiskCache(jpg));
    assertFalse(Images.shouldDiskCache(heic));

    // SAF / non-MediaStore URIs must be disk-cached even for JPEG/HEIC; MediaStore JPEG/HEIC stay
    // hardware-only without disk caching.
    assertTrue(Images.shouldDiskCache(jpg, true));
    assertTrue(Images.shouldDiskCache(heic, true));
    assertFalse(Images.shouldDiskCache(jpg, false));
    assertFalse(Images.shouldDiskCache(heic, false));
    assertTrue(Images.shouldDiskCache(dng, false));
    assertTrue(Images.shouldDiskCache(tiff, false));
  }

  @Test
  public void tileAllocatorUsesSoftwareOnlyWhenPersistingToDisk() {
    assertEquals(ImageDecoder.ALLOCATOR_SOFTWARE, Images.tileAllocator(true));
    assertEquals(ImageDecoder.ALLOCATOR_DEFAULT, Images.tileAllocator(false));

    assertTrue(Images.shouldPersistDiskTile(true, false, Bitmap.Config.ARGB_8888));
    assertFalse(Images.shouldPersistDiskTile(true, false, Bitmap.Config.HARDWARE));
    assertFalse(Images.shouldPersistDiskTile(true, true, Bitmap.Config.ARGB_8888));
    assertFalse(Images.shouldPersistDiskTile(false, false, Bitmap.Config.ARGB_8888));
  }

  @Test
  public void viewerSampleSizeNeverExceeds4096TextureLimit() {
    // 16000px image with ratio 0.25 -> sample 4 -> 4000 <= 4096 (allowed)
    assertEquals(4, Images.viewerSampleSize(16000, 0.25f));
    // 24000px panorama with ratio 4096/24000 = 0.1706 -> highestOneBit(5) = 4 -> 24000/4 = 6000 >
    // 4096 -> returns 0 (fall back to exact setTargetSize(4096))
    assertEquals(0, Images.viewerSampleSize(24000, 4096f / 24000f));
    // 32000px panorama with ratio 4096/32000 = 0.128 -> highestOneBit(7) = 4 -> 8000 > 4096 -> 0
    assertEquals(0, Images.viewerSampleSize(32000, 4096f / 32000f));
    // Normal ratio > 0.25 -> returns 1 (exact scale)
    assertEquals(1, Images.viewerSampleSize(4000, 0.5f));
  }

  @Test
  public void detailRegionSampleSizeCapsExtremeAspectCropsWithoutGivingUp() {
    // 1272x24901 zoomed in: viewport region 1272x2800 at 1x -> fits under 3584 -> sample 1
    assertEquals(1, Images.detailRegionSampleSize(1272, 2800, 1.0f, 3584));
    // Tall region 1272x8000 at 0.8x -> sample 1 gives 8000 > 3584, bumps to 4 -> 318x2000 <= 3584
    assertEquals(4, Images.detailRegionSampleSize(1272, 8000, 0.8f, 3584));
    // Very tall full strip 1272x24901 at 0.25x -> sample 4 gives 6226 > 3584, bumps to 8 -> 159x3113
    assertEquals(8, Images.detailRegionSampleSize(1272, 24901, 0.25f, 3584));
    // Normal zoomed-out crop 4000x3000 at 0.25x -> sample 4 -> 1000x750
    assertEquals(4, Images.detailRegionSampleSize(4000, 3000, 0.25f, 3584));
  }

  @Test
  public void fitDetailOutputSizePreservesAspectAndClampsToMaxEdge() {
    // Normal 1:1 region within cap
    assertArrayEquals(new int[] {1272, 2800}, Images.fitDetailOutputSize(1272, 2800, 1.0f, 4096));
    // Oversized tall region clamped proportionally to 4096 max edge
    int[] tall = Images.fitDetailOutputSize(1272, 24901, 1.0f, 4096);
    assertEquals(4096, tall[1]);
    assertEquals(Math.round(1272f * 4096f / 24901f), tall[0]);
    // Scale > 1 never upscales past area dimensions
    assertArrayEquals(new int[] {200, 300}, Images.fitDetailOutputSize(200, 300, 2.5f, 4096));
  }

  @Test
  public void mapOrientedRectToRawRoundTripsAllEightExifOrientations() {
    int rawW = 100, rawH = 60;
    // Test a single non-symmetric pixel (rx=17, ry=9) transformed forward into display space,
    // then mapped back to raw space via mapOrientedRectToRaw.
    int rx = 17, ry = 9;
    int[][] forwardDisplayCoords = {
      // orientation -> {dx, dy}
      {0, 0},
      {rx, ry}, // 1: NORMAL
      {rawW - 1 - rx, ry}, // 2: FLIP_HORIZONTAL
      {rawW - 1 - rx, rawH - 1 - ry}, // 3: ROTATE_180
      {rx, rawH - 1 - ry}, // 4: FLIP_VERTICAL
      {ry, rx}, // 5: TRANSPOSE
      {rawH - 1 - ry, rx}, // 6: ROTATE_90
      {rawH - 1 - ry, rawW - 1 - rx}, // 7: TRANSVERSE
      {ry, rawW - 1 - rx}, // 8: ROTATE_270
    };
    int[] orientations = {
      ExifInterface.ORIENTATION_NORMAL,
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
      ExifInterface.ORIENTATION_ROTATE_180,
      ExifInterface.ORIENTATION_FLIP_VERTICAL,
      ExifInterface.ORIENTATION_TRANSPOSE,
      ExifInterface.ORIENTATION_ROTATE_90,
      ExifInterface.ORIENTATION_TRANSVERSE,
      ExifInterface.ORIENTATION_ROTATE_270
    };
    for (int ori : orientations) {
      int dx = forwardDisplayCoords[ori][0];
      int dy = forwardDisplayCoords[ori][1];
      int[] mapped = Images.mapOrientedRectToRaw(dx, dy, dx + 1, dy + 1, rawW, rawH, ori);
      assertArrayEquals(
          "orientation " + ori + " failed round-trip",
          new int[] {rx, ry, rx + 1, ry + 1},
          mapped);
    }
    // Out-of-bounds rects clamp safely to [0..rawW, 0..rawH].
    assertArrayEquals(
        new int[] {0, 0, rawW, rawH},
        Images.mapOrientedRectToRaw(-50, -20, 500, 400, rawW, rawH, ExifInterface.ORIENTATION_NORMAL));
  }

  @Test
  public void extremeAspectCenterCropAndBlurryTileDetection() {
    assertTrue(Images.isExtremeAspect(1272, 61826));
    assertTrue(Images.isExtremeAspect(61826, 1272));
    assertFalse(Images.isExtremeAspect(4000, 3000));
    assertFalse(Images.isExtremeAspect(1600, 400)); // exactly 4:1 is not > 4:1
    assertFalse(Images.isExtremeAspect(0, 100));

    assertArrayEquals(
        new int[] {0, 30277, 1272, 31549}, Images.extremeAspectCenterCropBounds(1272, 61826));
    assertArrayEquals(
        new int[] {30277, 0, 31549, 1272}, Images.extremeAspectCenterCropBounds(61826, 1272));
    assertArrayEquals(new int[] {0, 0, 0, 0}, Images.extremeAspectCenterCropBounds(0, 100));

    assertTrue(Images.isBlurryExtremeAspectTile(31, 1536, 384));
    assertTrue(Images.isBlurryExtremeAspectTile(1536, 31, 384));
    assertFalse(Images.isBlurryExtremeAspectTile(384, 384, 384));
    assertFalse(Images.isBlurryExtremeAspectTile(64, 64, 384));
    assertFalse(Images.isBlurryExtremeAspectTile(240, 1200, 384));

    assertArrayEquals(
        new int[] {1272, 61826}, Images.parseOverviewDims("abc-def_1272x61826.webp"));
    assertArrayEquals(
        new int[] {1272, 61826}, Images.parseOverviewDims("abc-def_1272x61826.dims"));
    assertNull(Images.parseOverviewDims("abc-def.webp"));
    assertNull(Images.parseOverviewDims("abc-def_1272x61826.txt"));
    assertNull(Images.parseOverviewDims("abc-def_0x100.webp"));
  }

  @Test
  public void viewerJxlEdgeAndPngStripEligibility() {
    // Normal 3:4 photo (3072x4096) on 1260x2800 viewport fits comfortably within 2560 px (not 3780!).
    int edge12mp = Images.viewerJxlEdge(1260, 2800, 3072, 4096);
    assertTrue("expected <= 2800 && >= 2100, got " + edge12mp, edge12mp <= 2800 && edge12mp >= 2100);
    // Tablet landscape viewport (3504x2190) for portrait 3072x4096 scales to 2738px (1.25x display).
    assertEquals(2738, Images.viewerEdge(3504, 2190, 3072, 4096));
    // Landscape 4096x3072 on 3504x2190 scales to 3650px (1.25x fitted, capped only at 4096 GPU limit).
    assertEquals(3650, Images.viewerEdge(3504, 2190, 4096, 3072));
    // Extreme-aspect tall image keeps 4096 overview cap.
    assertEquals(4096, Images.viewerJxlEdge(1260, 2800, 1272, 61826));
    // Unknown dims capped to 2560 (fits inside nearby cache cleanly).
    assertEquals(2560, Images.viewerJxlEdge(1260, 2800, 0, 0));

    // Tall / high-res PNG uses single-pass strip cache; normal PNG and JPEG/JXL do not.
    assertTrue(Images.shouldUsePngStripCache("image/png", "tall.png", 1272, 61826));
    assertTrue(Images.shouldUsePngStripCache(null, "UPPER.PNG", 5000, 3000));
    assertFalse(Images.shouldUsePngStripCache("image/png", "small.png", 1080, 1920));
    assertFalse(Images.shouldUsePngStripCache("image/jpeg", "tall.jpg", 1272, 61826));
    assertFalse(Images.shouldUsePngStripCache("image/jxl", "tall.jxl", 1272, 61826));

    // Extreme-aspect JXL uses unified detail strip cache; normal JXL does not.
    assertTrue(Images.shouldUseJxlStripCache(true, 1272, 61826));
    assertTrue(Images.shouldUseJxlStripCache(true, 61826, 1272));
    assertFalse(Images.shouldUseJxlStripCache(true, 3072, 4096));
    assertFalse(Images.shouldUseJxlStripCache(false, 1272, 61826));

    var tallJxl = new Library.Item(null, "tall.jxl", "image/jxl", "DCIM/", 0, 100, 0, false);
    var scheduleJxl =
        new Library.Item(null, "schedule_lossless.jxl", "image/jxl", "DCIM/", 0, 100, 0, false);
    var normalJxl = new Library.Item(null, "n.jxl", "image/jxl", "DCIM/", 0, 100, 0, false);
    var tallPng = new Library.Item(null, "tall.png", "image/png", "DCIM/", 0, 100, 0, false);
    var tallJpg = new Library.Item(null, "tall.jpg", "image/jpeg", "DCIM/", 0, 100, 0, false);
    var tallWebp = new Library.Item(null, "tall.webp", "image/webp", "DCIM/", 0, 100, 0, false);
    var tallHeic = new Library.Item(null, "tall.heic", "image/heic", "DCIM/", 0, 100, 0, false);
    var largeAvif = new Library.Item(null, "shot.avif", "image/avif", "DCIM/", 0, 100, 0, false);
    var tallGif = new Library.Item(null, "anim.gif", "image/gif", "DCIM/", 0, 100, 0, false);
    var tallVideo = new Library.Item(null, "v.mp4", "video/mp4", "DCIM/", 0, 100, 0, true);

    assertTrue(Images.isExtremeAspect(1200, 5527));
    assertTrue(Images.shouldUseDetailStripCache(scheduleJxl, 1200, 5527));
    assertTrue(Images.shouldUseDetailStripCache(tallJxl, 1272, 61826));
    assertFalse(Images.shouldUseDetailStripCache(normalJxl, 3072, 4096));
    assertTrue(Images.shouldUseDetailStripCache(tallPng, 1272, 61826));
    assertTrue(Images.shouldUseAndroidStripCache("image/jpeg", "tall.jpg", 1272, 61826));
    assertTrue(Images.shouldUseAndroidStripCache("image/webp", "tall.webp", 1272, 24901));
    assertTrue(Images.shouldUseAndroidStripCache("image/heic", "tall.heic", 1272, 10000));
    assertTrue(Images.shouldUseAndroidStripCache("image/avif", "shot.avif", 4096, 3072));
    assertFalse(Images.shouldUseAndroidStripCache("image/jpeg", "normal.jpg", 4096, 3072));
    assertFalse(Images.shouldUseAndroidStripCache("image/jpeg", "banner.jpg", 1272, 309));
    assertFalse(Images.shouldUseAndroidStripCache("image/gif", "anim.gif", 1272, 10000));
    assertTrue(Images.shouldUseDetailStripCache(tallJpg, 1272, 61826));
    assertTrue(Images.shouldUseDetailStripCache(tallWebp, 1272, 24901));
    assertTrue(Images.shouldUseDetailStripCache(tallHeic, 1272, 10000));
    assertTrue(Images.shouldUseDetailStripCache(largeAvif, 4096, 3072));
    assertTrue(Images.shouldUseAndroidStripCache("image/av2", "shot.av2f", 4096, 3072));
    assertFalse(Images.shouldUseDetailStripCache(tallGif, 1272, 10000));
    assertFalse(Images.shouldUseDetailStripCache(tallVideo, 1272, 61826));
  }

  @Test
  public void avifDecoderAndViewerDiskCacheHelpers() {
    assertTrue(AvifDecoder.isAvifOrAv2Name("image/avif", "a.avif"));
    assertTrue(AvifDecoder.isAvifOrAv2Name("image/av2", "a.bin"));
    assertTrue(AvifDecoder.isAvifOrAv2Name("", "photo.AV2F"));
    assertTrue(AvifDecoder.isAvifOrAv2Name("", "photo.av2"));
    assertFalse(AvifDecoder.isAvifOrAv2Name("image/heic", "a.heic"));
    assertTrue(AvifDecoder.isHeifFamily("image/heic", "a.heic"));
    assertTrue(AvifDecoder.isHeifFamily("", "a.hif"));
    assertTrue(AvifDecoder.isHeifFamily("image/avif", "a.avif"));
    assertFalse(AvifDecoder.isHeifFamily("image/jpeg", "a.jpg"));

    assertArrayEquals(new int[] {2560, 1920}, AvifDecoder.computeTargetSize(4096, 3072, 2560));
    assertArrayEquals(new int[] {1080, 1440}, AvifDecoder.computeTargetSize(1080, 1440, 2560));
    assertArrayEquals(new int[] {0, 0}, AvifDecoder.computeTargetSize(0, 100, 2560));

    var jxl = new Library.Item(null, "a.jxl", "image/jxl", "DCIM/", 0, 100, 0, false);
    var av2 = new Library.Item(null, "a.av2f", "image/avif", "DCIM/", 0, 100, 0, false);
    var tiff = new Library.Item(null, "a.tiff", "image/tiff", "DCIM/", 0, 100, 0, false);
    var jpg = new Library.Item(null, "a.jpg", "image/jpeg", "DCIM/", 0, 100, 0, false);
    var png = new Library.Item(null, "a.png", "image/png", "DCIM/", 0, 100, 0, false);
    var webp = new Library.Item(null, "a.webp", "image/webp", "DCIM/", 0, 100, 0, false);
    var heic = new Library.Item(null, "a.heic", "image/heic", "DCIM/", 0, 100, 0, false);
    var gif = new Library.Item(null, "a.gif", "image/gif", "DCIM/", 0, 100, 0, false);
    var video = new Library.Item(null, "v.mp4", "video/mp4", "DCIM/", 0, 100, 0, true);
    assertTrue(Images.shouldDiskCacheViewer(jxl));
    assertTrue(Images.shouldDiskCacheViewer(av2));
    assertTrue(Images.shouldDiskCacheViewer(tiff));
    assertTrue(Images.shouldDiskCacheViewer(jpg));
    assertTrue(Images.shouldDiskCacheViewer(png));
    assertTrue(Images.shouldDiskCacheViewer(webp));
    assertTrue(Images.shouldDiskCacheViewer(heic));
    assertFalse(Images.shouldDiskCacheViewer(gif));
    assertFalse(Images.shouldDiskCacheViewer(video));

    assertArrayEquals(
        new int[] {4096, 3072},
        Images.parseViewerDiskDims("12345678-1234-1234-1234-1234567890ab_4096x3072_P3.webp"));
    assertTrue(
        Images.isViewerDiskP3("12345678-1234-1234-1234-1234567890ab_4096x3072_P3.webp"));
    assertFalse(
        Images.isViewerDiskP3("12345678-1234-1234-1234-1234567890ab_4096x3072_SRGB.webp"));
    assertNull(Images.parseViewerDiskDims("bad.webp"));
  }
}
