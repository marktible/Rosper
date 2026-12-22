package dev.rosper.gallery;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Bitmap;
import java.io.IOException;

final class Native {
  static {
    System.loadLibrary("rosper");
  }

  private static volatile boolean jxlBudgetConfigured;

  static void configureJxlBudget(Context context) {
    if (jxlBudgetConfigured) return;
    synchronized (Native.class) {
      if (jxlBudgetConfigured) return;
      ActivityManager manager = context.getSystemService(ActivityManager.class);
      if (manager != null) {
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        setJxlBudget(memory.totalMem, manager.isLowRamDevice());
      }
      jxlBudgetConfigured = true;
    }
  }

  private static native void setJxlBudget(long totalMemory, boolean lowRam);

  static native void purgeMemory();

  static void tryPurgeMemory() {
    try {
      purgeMemory();
    } catch (Throwable ignored) {
    }
  }

  static native long open(int fd, String name, int edge, int display) throws IOException;

  static native long openProgressive(int fd, String name, int edge, int display) throws IOException;

  static native boolean finishLoading(long id) throws IOException;

  static native String info(long id) throws IOException;

  static native boolean fastPreview(long id, Bitmap out) throws IOException;

  static native long frame(long id, int index, int channel, Bitmap out) throws IOException;

  static native void region(
      long id, int left, int top, int width, int height, int w, int h, Bitmap out)
      throws IOException;

  static native void gainmap(long id, Bitmap out) throws IOException;

  static native byte[] thumbnailJpeg(long id) throws IOException;

  static native byte[] reconstructJpeg(long id) throws IOException;

  static native byte[] exifBytes(long id) throws IOException;

  static native void close(long id);

  static native void exportJpeg(long id, int fd) throws IOException;

  static native int[] buildPngStrips(int fd, String outDir, int stripHeight) throws IOException;

  static native int[] buildJxlStrips(int fd, String outDir, int stripHeight) throws IOException;

  static native int[] buildJxlStripsFromSession(long id, String outDir, int stripHeight)
      throws IOException;
}
