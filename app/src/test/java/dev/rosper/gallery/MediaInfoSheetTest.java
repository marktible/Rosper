package dev.rosper.gallery;

import static org.junit.Assert.*;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class MediaInfoSheetTest {
  @Test
  public void computeHistogramFromPixelsBinsRgbAndLuminanceAccurately() {
    int[] pixels = {
      0xFFFF0000, // pure red: r=255->63, g=0->0, b=0->0, lum=(54*255)>>8=53->13
      0xFF00FF00, // pure green: r=0->0, g=255->63, b=0->0, lum=(183*255)>>8=182->45
      0xFF0000FF, // pure blue: r=0->0, g=0->0, b=255->63, lum=(19*255)>>8=18->4
      0xFF000000, // opaque black: all -> 0
      0xFFFFFFFF // opaque white: all -> 63
    };
    int[][] bins = MediaInfoSheet.computeHistogramFromPixels(pixels);
    assertNotNull(bins);
    assertEquals(4, bins.length);
    for (int ch = 0; ch < 4; ch++) {
      assertEquals(MediaInfoSheet.HISTOGRAM_BINS, bins[ch].length);
      int sum = 0;
      for (int count : bins[ch]) sum += count;
      assertEquals(pixels.length, sum);
    }

    // Red channel: 3 zeros (G, B, black), 2 max (R, white).
    assertEquals(3, bins[0][0]);
    assertEquals(2, bins[0][63]);
    // Green channel: 3 zeros (R, B, black), 2 max (G, white).
    assertEquals(3, bins[1][0]);
    assertEquals(2, bins[1][63]);
    // Blue channel: 3 zeros (R, G, black), 2 max (B, white).
    assertEquals(3, bins[2][0]);
    assertEquals(2, bins[2][63]);
    // Luminance bins: black=0, blue=4, red=13, green=45, white=63.
    assertEquals(1, bins[3][0]);
    assertEquals(1, bins[3][4]);
    assertEquals(1, bins[3][13]);
    assertEquals(1, bins[3][45]);
    assertEquals(1, bins[3][63]);
  }

  @Test
  public void computeHistogramFromPixelsSkipsFullyTransparentPixels() {
    int[] pixels = {
      0x00000000, // fully transparent black -> skipped
      0x00FF8040, // fully transparent color -> skipped
      0x01FFFFFF, // barely visible white -> counted
      0xFFFFFFFF // opaque white -> counted
    };
    int[][] bins = MediaInfoSheet.computeHistogramFromPixels(pixels);
    assertNotNull(bins);
    // Transparent pixels must NOT create a false spike in bin 0.
    for (int ch = 0; ch < 4; ch++) {
      assertEquals(0, bins[ch][0]);
      assertEquals(2, bins[ch][63]);
    }
  }

  @Test
  public void computeHistogramFromPixelsReturnsNullForEmptyOrAllTransparentInputs() {
    assertNull(MediaInfoSheet.computeHistogramFromPixels(null));
    assertNull(MediaInfoSheet.computeHistogramFromPixels(new int[0]));
    assertNull(
        MediaInfoSheet.computeHistogramFromPixels(new int[] {0x00000000, 0x00FFFFFF, 0x00123456}));
  }

  @Test
  public void accumulateHistogramPixelsRespectsStepAndWidth() {
    int[][] bins = new int[4][MediaInfoSheet.HISTOGRAM_BINS];
    int[] row = {0xFFFFFFFF, 0xFF000000, 0x00000000, 0xFF000000, 0xFFFFFFFF};
    // step=2 visits indices 0 (white), 2 (transparent -> skipped), 4 (white).
    int counted = MediaInfoSheet.accumulateHistogramPixels(row, row.length, 2, bins);
    assertEquals(2, counted);
    assertEquals(0, bins[0][0]);
    assertEquals(2, bins[0][63]);
  }

  @Test
  public void executeSafelyHandlesShutdownAndRejectedExecutorsWithoutThrowing() {
    AtomicInteger ran = new AtomicInteger();
    ExecutorService active = Executors.newSingleThreadExecutor();
    try {
      MediaInfoSheet.executeSafely(active, ran::incrementAndGet);
    } finally {
      active.shutdown();
    }
    while (!active.isTerminated()) {
      Thread.yield();
    }
    assertEquals(1, ran.get());

    // Shut-down executor must not throw.
    MediaInfoSheet.executeSafely(active, ran::incrementAndGet);
    assertEquals(1, ran.get());

    // Executor that throws RejectedExecutionException despite isShutdown() == false.
    ExecutorService rejecting =
        new java.util.concurrent.AbstractExecutorService() {
          @Override
          public void shutdown() {}

          @Override
          public java.util.List<Runnable> shutdownNow() {
            return java.util.List.of();
          }

          @Override
          public boolean isShutdown() {
            return false;
          }

          @Override
          public boolean isTerminated() {
            return false;
          }

          @Override
          public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) {
            return true;
          }

          @Override
          public void execute(Runnable command) {
            throw new RejectedExecutionException("full");
          }
        };
    MediaInfoSheet.executeSafely(rejecting, ran::incrementAndGet);
    MediaInfoSheet.executeSafely(null, ran::incrementAndGet);
    assertEquals(1, ran.get());
  }

  @Test
  public void formatFileLocationResolvesMediaStoreAndFallbacks() {
    assertEquals(
        "/storage/emulated/0/DCIM/Camera/photo.jxl",
        MediaInfoSheet.formatFileLocation(
            "/storage/emulated/0/DCIM/Camera/photo.jxl",
            "DCIM/Camera/",
            "external_primary",
            "external_primary/DCIM/Camera/",
            "photo.jxl"));
    assertEquals(
        "/storage/emulated/0/DCIM/Camera/photo.jpg",
        MediaInfoSheet.formatFileLocation(
            null, "DCIM/Camera/", "external_primary", null, "photo.jpg"));
    assertEquals(
        "/storage/1234-5678/Pictures/photo.jpg",
        MediaInfoSheet.formatFileLocation(null, "Pictures/", "1234-5678", null, "photo.jpg"));
    assertEquals(
        "/storage/emulated/0/pictures/Screenshot.jpg",
        MediaInfoSheet.formatFileLocation(
            null, null, null, "external_primary/pictures/", "Screenshot.jpg"));
    assertEquals(
        "/storage/emulated/0/root.jpg",
        MediaInfoSheet.formatFileLocation(null, null, null, "external_primary/", "root.jpg"));
    assertEquals(
        "Opened files/sample.jxl",
        MediaInfoSheet.formatFileLocation(
            null,
            null,
            null,
            "com.android.externalstorage.documents/Opened files/",
            "sample.jxl"));
    assertEquals(
        "solo.png", MediaInfoSheet.formatFileLocation(null, null, null, "", "solo.png"));
  }
}
