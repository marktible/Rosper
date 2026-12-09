package dev.rosper.gallery;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import java.util.Locale;

/** Non-destructive photo edit parameters, pure geometry/color transforms, and export renderer. */
final class PhotoEdit {
  enum Filter {
    ORIGINAL("Original"),
    VIVID("Vivid"),
    WARM("Warm"),
    COOL("Cool"),
    BW("B&W"),
    NOIR("Noir"),
    FADE("Fade"),
    SEPIA("Sepia");

    final String label;

    Filter(String label) {
      this.label = label;
    }
  }

  static final float MIN_CROP_SIZE = 0.08f;

  int rotationDegrees;
  boolean flipHorizontal;
  float cropLeft = 0f;
  float cropTop = 0f;
  float cropRight = 1f;
  float cropBottom = 1f;
  float brightness = 0f;
  float contrast = 0f;
  float saturation = 0f;
  float warmth = 0f;
  Filter filter = Filter.ORIGINAL;

  PhotoEdit copy() {
    PhotoEdit out = new PhotoEdit();
    out.rotationDegrees = rotationDegrees;
    out.flipHorizontal = flipHorizontal;
    out.cropLeft = cropLeft;
    out.cropTop = cropTop;
    out.cropRight = cropRight;
    out.cropBottom = cropBottom;
    out.brightness = brightness;
    out.contrast = contrast;
    out.saturation = saturation;
    out.warmth = warmth;
    out.filter = filter;
    return out;
  }

  void reset() {
    rotationDegrees = 0;
    flipHorizontal = false;
    cropLeft = 0f;
    cropTop = 0f;
    cropRight = 1f;
    cropBottom = 1f;
    brightness = 0f;
    contrast = 0f;
    saturation = 0f;
    warmth = 0f;
    filter = Filter.ORIGINAL;
  }

  boolean hasCropOrOrientationEdits() {
    return rotationDegrees != 0
        || flipHorizontal
        || Math.abs(cropLeft) > 0.002f
        || Math.abs(cropTop) > 0.002f
        || Math.abs(cropRight - 1f) > 0.002f
        || Math.abs(cropBottom - 1f) > 0.002f;
  }

  boolean hasColorEdits() {
    return Math.abs(brightness) > 0.002f
        || Math.abs(contrast) > 0.002f
        || Math.abs(saturation) > 0.002f
        || Math.abs(warmth) > 0.002f
        || filter != Filter.ORIGINAL;
  }

  boolean hasEdits() {
    return hasCropOrOrientationEdits() || hasColorEdits();
  }

  void rotate90() {
    rotationDegrees = (rotationDegrees + 90) % 360;
    float nextLeft = 1f - cropBottom;
    float nextTop = cropLeft;
    float nextRight = 1f - cropTop;
    float nextBottom = cropRight;
    float[] clamped = clampCropRect(nextLeft, nextTop, nextRight, nextBottom, MIN_CROP_SIZE);
    cropLeft = clamped[0];
    cropTop = clamped[1];
    cropRight = clamped[2];
    cropBottom = clamped[3];
  }

  void toggleFlipHorizontal() {
    flipHorizontal = !flipHorizontal;
    float nextLeft = 1f - cropRight;
    float nextRight = 1f - cropLeft;
    float[] clamped = clampCropRect(nextLeft, cropTop, nextRight, cropBottom, MIN_CROP_SIZE);
    cropLeft = clamped[0];
    cropTop = clamped[1];
    cropRight = clamped[2];
    cropBottom = clamped[3];
  }

  static float[] clampCropRect(float l, float t, float r, float b, float minSize) {
    float min = Math.max(0.02f, Math.min(0.95f, minSize));
    float cl = Math.max(0f, Math.min(1f - min, l));
    float ct = Math.max(0f, Math.min(1f - min, t));
    float cr = Math.max(cl + min, Math.min(1f, r));
    float cb = Math.max(ct + min, Math.min(1f, b));
    if (cr - cl < min) cl = Math.max(0f, cr - min);
    if (cb - ct < min) ct = Math.max(0f, cb - min);
    return new float[] {cl, ct, cr, cb};
  }

  static float[] fitAspectCrop(float orientedAspect, float targetAspect) {
    if (orientedAspect <= 0f || targetAspect <= 0f) {
      return new float[] {0f, 0f, 1f, 1f};
    }
    float rel = targetAspect / orientedAspect;
    float nw;
    float nh;
    if (rel >= 1f) {
      nw = 1f;
      nh = 1f / rel;
    } else {
      nh = 1f;
      nw = rel;
    }
    nw = Math.max(MIN_CROP_SIZE, Math.min(1f, nw));
    nh = Math.max(MIN_CROP_SIZE, Math.min(1f, nh));
    float l = (1f - nw) * 0.5f;
    float t = (1f - nh) * 0.5f;
    return new float[] {l, t, l + nw, t + nh};
  }

  static String editedFileName(String originalName, long epochSec) {
    String base = originalName == null ? "" : originalName.trim();
    int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
    if (slash >= 0) base = base.substring(slash + 1);
    int dot = base.lastIndexOf('.');
    if (dot > 0) base = base.substring(0, dot);
    base = base.replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^_+|_+$", "");
    if (base.isEmpty()) base = "photo";
    if (base.toLowerCase(Locale.ROOT).endsWith("_edited")) {
      base = base.substring(0, base.length() - "_edited".length());
      if (base.isEmpty()) base = "photo";
    }
    return base + "_edited_" + Math.max(0L, epochSec) + ".jpg";
  }

  /** Builds a standard 4x5 row-major RGBA color matrix encoding filter + adjustments. */
  float[] buildColorMatrixValues() {
    float[] m = identityMatrix();
    applyFilter(m, filter);
    if (Math.abs(warmth) > 0.002f) {
      float w = Math.max(-1f, Math.min(1f, warmth));
      postConcat(m, scaleMatrix(1f + 0.16f * w, 1f + 0.02f * w, 1f - 0.16f * w));
    }
    if (Math.abs(saturation) > 0.002f) {
      float s = Math.max(0f, 1f + Math.max(-1f, Math.min(1f, saturation)));
      postConcat(m, saturationMatrix(s));
    }
    if (Math.abs(contrast) > 0.002f) {
      float c = Math.max(0.25f, 1f + Math.max(-1f, Math.min(1f, contrast)) * 0.75f);
      postConcat(m, contrastMatrix(c));
    }
    if (Math.abs(brightness) > 0.002f) {
      float b = Math.max(-1f, Math.min(1f, brightness)) * 90f;
      postConcat(m, brightnessMatrix(b));
    }
    return m;
  }

  static Bitmap renderEditedBitmap(Bitmap source, PhotoEdit edit) {
    if (source == null || source.isRecycled()) return null;
    Bitmap drawSource = source;
    boolean copiedHardware = false;
    if (source.getConfig() == Bitmap.Config.HARDWARE) {
      drawSource = source.copy(Bitmap.Config.ARGB_8888, false);
      if (drawSource == null) return null;
      copiedHardware = true;
    }
    try {
      int sw = drawSource.getWidth();
      int sh = drawSource.getHeight();
      if (sw <= 0 || sh <= 0) return null;
      int rot = ((edit.rotationDegrees % 360) + 360) % 360;
      boolean swapped = rot % 180 != 0;
      int orientedW = swapped ? sh : sw;
      int orientedH = swapped ? sw : sh;
      int cl = Math.max(0, Math.min(orientedW - 1, Math.round(edit.cropLeft * orientedW)));
      int ct = Math.max(0, Math.min(orientedH - 1, Math.round(edit.cropTop * orientedH)));
      int cr = Math.max(cl + 1, Math.min(orientedW, Math.round(edit.cropRight * orientedW)));
      int cb = Math.max(ct + 1, Math.min(orientedH, Math.round(edit.cropBottom * orientedH)));
      int outW = Math.max(1, cr - cl);
      int outH = Math.max(1, cb - ct);
      Bitmap out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
      Canvas canvas = new Canvas(out);
      Matrix matrix = new Matrix();
      matrix.postTranslate(-sw * 0.5f, -sh * 0.5f);
      if (rot != 0) matrix.postRotate(rot);
      if (edit.flipHorizontal) matrix.postScale(-1f, 1f);
      matrix.postTranslate(orientedW * 0.5f - cl, orientedH * 0.5f - ct);
      Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
      if (edit.hasColorEdits()) {
        paint.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(edit.buildColorMatrixValues())));
      }
      canvas.drawBitmap(drawSource, matrix, paint);
      return out;
    } finally {
      if (copiedHardware) drawSource.recycle();
    }
  }

  private static void applyFilter(float[] m, Filter filter) {
    switch (filter) {
      case ORIGINAL -> {}
      case VIVID -> {
        postConcat(m, saturationMatrix(1.32f));
        postConcat(m, contrastMatrix(1.10f));
      }
      case WARM -> {
        postConcat(m, scaleMatrix(1.09f, 1.01f, 0.90f));
        postConcat(m, saturationMatrix(1.06f));
      }
      case COOL -> {
        postConcat(m, scaleMatrix(0.91f, 1.00f, 1.11f));
        postConcat(m, contrastMatrix(1.04f));
      }
      case BW -> {
        postConcat(m, saturationMatrix(0f));
        postConcat(m, contrastMatrix(1.08f));
      }
      case NOIR -> {
        postConcat(m, saturationMatrix(0f));
        postConcat(m, contrastMatrix(1.32f));
        postConcat(m, brightnessMatrix(-14f));
      }
      case FADE -> {
        postConcat(m, saturationMatrix(0.78f));
        postConcat(m, contrastMatrix(0.86f));
        postConcat(m, brightnessMatrix(16f));
      }
      case SEPIA ->
          postConcat(
              m,
              new float[] {
                0.393f, 0.769f, 0.189f, 0f, 0f,
                0.349f, 0.686f, 0.168f, 0f, 0f,
                0.272f, 0.534f, 0.131f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
              });
    }
  }

  private static float[] identityMatrix() {
    return new float[] {
      1f, 0f, 0f, 0f, 0f,
      0f, 1f, 0f, 0f, 0f,
      0f, 0f, 1f, 0f, 0f,
      0f, 0f, 0f, 1f, 0f
    };
  }

  private static float[] scaleMatrix(float r, float g, float b) {
    return new float[] {
      r, 0f, 0f, 0f, 0f,
      0f, g, 0f, 0f, 0f,
      0f, 0f, b, 0f, 0f,
      0f, 0f, 0f, 1f, 0f
    };
  }

  private static float[] brightnessMatrix(float offset) {
    return new float[] {
      1f, 0f, 0f, 0f, offset,
      0f, 1f, 0f, 0f, offset,
      0f, 0f, 1f, 0f, offset,
      0f, 0f, 0f, 1f, 0f
    };
  }

  private static float[] contrastMatrix(float scale) {
    float t = 127.5f * (1f - scale);
    return new float[] {
      scale, 0f, 0f, 0f, t,
      0f, scale, 0f, 0f, t,
      0f, 0f, scale, 0f, t,
      0f, 0f, 0f, 1f, 0f
    };
  }

  private static float[] saturationMatrix(float sat) {
    float invSat = 1f - sat;
    float r = 0.213f * invSat;
    float g = 0.715f * invSat;
    float b = 0.072f * invSat;
    return new float[] {
      r + sat, g, b, 0f, 0f,
      r, g + sat, b, 0f, 0f,
      r, g, b + sat, 0f, 0f,
      0f, 0f, 0f, 1f, 0f
    };
  }

  private static void postConcat(float[] dst, float[] left) {
    float[] right = dst.clone();
    for (int row = 0; row < 4; row++) {
      int ro = row * 5;
      for (int col = 0; col < 5; col++) {
        float sum =
            left[ro] * right[col]
                + left[ro + 1] * right[col + 5]
                + left[ro + 2] * right[col + 10]
                + left[ro + 3] * right[col + 15];
        if (col == 4) sum += left[ro + 4];
        dst[ro + col] = sum;
      }
    }
  }
}
