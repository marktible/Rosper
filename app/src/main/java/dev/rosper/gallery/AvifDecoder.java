package dev.rosper.gallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.util.Size;
import com.radzivon.bartoshyk.avif.coder.Coder;
import com.radzivon.bartoshyk.avif.coder.PreferredColorConfig;
import com.radzivon.bartoshyk.avif.coder.ScaleMode;
import com.radzivon.bartoshyk.avif.coder.ScalingQuality;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * Software AV1 / AV2 / HEIF / VVC decoder backed by {@code io.github.awxkee:avif-coder} for
 * formats or encodings unsupported by Android's built-in {@code ImageDecoder}.
 */
final class AvifDecoder {
  private static final int MAX_FILE_BYTES = 128 * 1024 * 1024;
  private static volatile Coder coder;
  private static volatile boolean coderFailed;

  private AvifDecoder() {}

  private static Coder getCoder() {
    Coder existing = coder;
    if (existing != null) return existing;
    if (coderFailed) return null;
    synchronized (AvifDecoder.class) {
      if (coder != null) return coder;
      if (coderFailed) return null;
      try {
        coder = new Coder();
        return coder;
      } catch (Throwable ignored) {
        coderFailed = true;
        return null;
      }
    }
  }

  static boolean isAvifOrAv2Name(String mime, String name) {
    if (mime != null) {
      String m = mime.toLowerCase(Locale.ROOT);
      if ("image/avif".equals(m) || "image/av2".equals(m) || "image/avif-sequence".equals(m)) {
        return true;
      }
    }
    if (name == null) return false;
    String lower = name.toLowerCase(Locale.ROOT);
    return lower.endsWith(".avif") || lower.endsWith(".av2") || lower.endsWith(".av2f");
  }

  static boolean isHeifFamily(String mime, String name) {
    if (isAvifOrAv2Name(mime, name)) return true;
    if (mime != null) {
      String m = mime.toLowerCase(Locale.ROOT);
      if ("image/heif".equals(m) || "image/heic".equals(m) || "image/heif-sequence".equals(m)) {
        return true;
      }
    }
    if (name == null) return false;
    String lower = name.toLowerCase(Locale.ROOT);
    return lower.endsWith(".heif") || lower.endsWith(".heic") || lower.endsWith(".hif");
  }

  static int[] computeTargetSize(int srcW, int srcH, int maxEdge) {
    if (srcW <= 0 || srcH <= 0) return new int[] {0, 0};
    int longest = Math.max(srcW, srcH);
    if (maxEdge <= 0 || longest <= maxEdge) {
      return new int[] {srcW, srcH};
    }
    float scale = (float) maxEdge / longest;
    int w = Math.max(1, Math.round(srcW * scale));
    int h = Math.max(1, Math.round(srcH * scale));
    return new int[] {w, h};
  }

  private static byte[] readBytes(Context ctx, Uri uri, int maxBytes) {
    if (ctx == null || uri == null) return null;
    try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
      if (in == null) return null;
      ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
      byte[] buf = new byte[32 * 1024];
      int total = 0;
      int n;
      while ((n = in.read(buf)) >= 0) {
        if (n == 0) continue;
        total += n;
        if (total > maxBytes) return null;
        out.write(buf, 0, n);
      }
      return total > 0 ? out.toByteArray() : null;
    } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
      return null;
    }
  }

  static Size probeSize(Context ctx, Uri uri) {
    Coder c = getCoder();
    if (c == null) return null;
    byte[] bytes = readBytes(ctx, uri, MAX_FILE_BYTES);
    if (bytes == null) return null;
    try {
      return c.getSize(bytes);
    } catch (Throwable ignored) {
      return null;
    }
  }

  static Bitmap decodeThumbnail(Context ctx, Library.Item item, int edge, int[] outDims) {
    if (item == null || item.video() || !isHeifFamily(item.mime(), item.name())) return null;
    Coder c = getCoder();
    if (c == null) return null;
    byte[] bytes = readBytes(ctx, item.uri(), MAX_FILE_BYTES);
    if (bytes == null) return null;
    try {
      Size size = c.getSize(bytes);
      if (size == null || size.getWidth() <= 0 || size.getHeight() <= 0) return null;
      int sw = size.getWidth(), sh = size.getHeight();
      if (outDims != null && outDims.length >= 2) {
        outDims[0] = sw;
        outDims[1] = sh;
      }
      int safeEdge = Math.max(48, edge);
      int maxSrc = Math.max(sw, sh);
      int minSrc = Math.max(1, Math.min(sw, sh));
      int targetEdge =
          Images.isExtremeAspect(sw, sh)
              ? Math.min(4096, maxSrc)
              : Math.min(
                  safeEdge * 4,
                  Math.max(safeEdge, (int) Math.ceil((double) safeEdge * maxSrc / minSrc)));
      int[] dst = computeTargetSize(sw, sh, targetEdge);
      Bitmap decoded =
          dst[0] == sw && dst[1] == sh
              ? c.decode(bytes, PreferredColorConfig.RGBA_8888)
              : c.decodeSampled(
                  bytes,
                  dst[0],
                  dst[1],
                  PreferredColorConfig.RGBA_8888,
                  ScaleMode.FIT,
                  ScalingQuality.DEFAULT);
      if (decoded == null) return null;
      if (Images.isExtremeAspect(sw, sh)) {
        int dw = decoded.getWidth(), dh = decoded.getHeight();
        int side = Math.min(dw, dh);
        int left = (dw - side) / 2;
        int top = (dh - side) / 2;
        Bitmap cropped = Bitmap.createBitmap(decoded, left, top, side, side);
        if (cropped != decoded) decoded.recycle();
        if (side > safeEdge) {
          Bitmap scaled = Bitmap.createScaledBitmap(cropped, safeEdge, safeEdge, true);
          if (scaled != cropped) cropped.recycle();
          return scaled;
        }
        return cropped;
      }
      return decoded;
    } catch (Throwable ignored) {
      return null;
    }
  }

  static Bitmap decodeForViewer(
      Context ctx,
      Library.Item item,
      int viewportW,
      int viewportH,
      boolean hdrDisabled,
      int[] outDims) {
    if (item == null || item.video() || !isHeifFamily(item.mime(), item.name())) return null;
    Coder c = getCoder();
    if (c == null) return null;
    byte[] bytes = readBytes(ctx, item.uri(), MAX_FILE_BYTES);
    if (bytes == null) return null;
    try {
      Size size = c.getSize(bytes);
      if (size == null || size.getWidth() <= 0 || size.getHeight() <= 0) return null;
      int sw = size.getWidth(), sh = size.getHeight();
      if (outDims != null && outDims.length >= 2) {
        outDims[0] = sw;
        outDims[1] = sh;
      }
      int maxEdge =
          Images.isExtremeAspect(sw, sh)
              ? 4096
              : Images.viewerEdge(viewportW, viewportH, sw, sh);
      int[] dst = computeTargetSize(sw, sh, maxEdge);
      return dst[0] == sw && dst[1] == sh
          ? c.decode(bytes, PreferredColorConfig.RGBA_8888)
          : c.decodeSampled(
              bytes,
              dst[0],
              dst[1],
              PreferredColorConfig.RGBA_8888,
              ScaleMode.FIT,
              ScalingQuality.DEFAULT);
    } catch (Throwable ignored) {
      return null;
    }
  }

  static Bitmap decodeFullSoftware(Context ctx, Library.Item item, int maxEdge, int[] outDims) {
    if (item == null || item.video() || !isHeifFamily(item.mime(), item.name())) return null;
    Coder c = getCoder();
    if (c == null) return null;
    byte[] bytes = readBytes(ctx, item.uri(), MAX_FILE_BYTES);
    if (bytes == null) return null;
    try {
      Size size = c.getSize(bytes);
      if (size == null || size.getWidth() <= 0 || size.getHeight() <= 0) return null;
      int sw = size.getWidth(), sh = size.getHeight();
      if (outDims != null && outDims.length >= 2) {
        outDims[0] = sw;
        outDims[1] = sh;
      }
      int[] dst = computeTargetSize(sw, sh, maxEdge);
      return dst[0] == sw && dst[1] == sh
          ? c.decode(bytes, PreferredColorConfig.RGBA_8888)
          : c.decodeSampled(
              bytes,
              dst[0],
              dst[1],
              PreferredColorConfig.RGBA_8888,
              ScaleMode.FIT,
              ScalingQuality.DEFAULT);
    } catch (Throwable ignored) {
      return null;
    }
  }
}
