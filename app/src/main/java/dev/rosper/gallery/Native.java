package dev.rosper.gallery;

import android.graphics.Bitmap;
import java.io.IOException;

final class Native {
  static {
    System.loadLibrary("rosper");
  }

  static native long open(int fd, String name, int edge, int display) throws IOException;

  static native String info(long id) throws IOException;

  static native long frame(long id, int index, int channel, Bitmap out) throws IOException;

  static native void region(
      long id, int left, int top, int width, int height, int w, int h, Bitmap out)
      throws IOException;

  static native void gainmap(long id, Bitmap out) throws IOException;

  static native byte[] thumbnailJpeg(long id) throws IOException;

  static native void close(long id);

  static native void exportJpeg(long id, int fd) throws IOException;

  static native String group(String rows) throws IOException;
}
