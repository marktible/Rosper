package dev.rosper.gallery;

import static org.junit.Assert.*;

import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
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
    var jpg = new Library.Item(null, "pic.jpg", "image/jpeg", "DCIM/", 0, 100, 0, false);
    var heic = new Library.Item(null, "pic.heic", "image/heic", "DCIM/", 0, 100, 0, false);

    assertTrue(Images.shouldDiskCache(jxl));
    assertTrue(Images.shouldDiskCache(raw));
    assertTrue(Images.shouldDiskCache(dng));
    assertTrue(Images.shouldDiskCache(jp2));
    assertTrue(Images.shouldDiskCache(exr));
    assertTrue(Images.shouldDiskCache(tiff));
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
}
