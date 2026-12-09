package dev.rosper.gallery;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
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
  static final float MAX_STRAIGHTEN_DEG = 45f;

  int rotationDegrees;
  boolean flipHorizontal;
  boolean flipVertical;
  float straightenDegrees = 0f;
  float cropLeft = 0f;
  float cropTop = 0f;
  float cropRight = 1f;
  float cropBottom = 1f;
  float exposure = 0f;
  float brightness = 0f;
  float contrast = 0f;
  float saturation = 0f;
  float warmth = 0f;
  float tint = 0f;
  float fade = 0f;
  float vignette = 0f;
  Filter filter = Filter.ORIGINAL;
  float filterStrength = 1f;

  PhotoEdit copy() {
    PhotoEdit out = new PhotoEdit();
    out.rotationDegrees = rotationDegrees;
    out.flipHorizontal = flipHorizontal;
    out.flipVertical = flipVertical;
    out.straightenDegrees = straightenDegrees;
    out.cropLeft = cropLeft;
    out.cropTop = cropTop;
    out.cropRight = cropRight;
    out.cropBottom = cropBottom;
    out.exposure = exposure;
    out.brightness = brightness;
    out.contrast = contrast;
    out.saturation = saturation;
    out.warmth = warmth;
    out.tint = tint;
    out.fade = fade;
    out.vignette = vignette;
    out.filter = filter;
    out.filterStrength = filterStrength;
    return out;
  }

  void copyFrom(PhotoEdit other) {
    if (other == null) return;
    rotationDegrees = other.rotationDegrees;
    flipHorizontal = other.flipHorizontal;
    flipVertical = other.flipVertical;
    straightenDegrees = other.straightenDegrees;
    cropLeft = other.cropLeft;
    cropTop = other.cropTop;
    cropRight = other.cropRight;
    cropBottom = other.cropBottom;
    exposure = other.exposure;
    brightness = other.brightness;
    contrast = other.contrast;
    saturation = other.saturation;
    warmth = other.warmth;
    tint = other.tint;
    fade = other.fade;
    vignette = other.vignette;
    filter = other.filter;
    filterStrength = other.filterStrength;
  }

  boolean equalsEdit(PhotoEdit o) {
    if (o == null) return false;
    return rotationDegrees == o.rotationDegrees
        && flipHorizontal == o.flipHorizontal
        && flipVertical == o.flipVertical
        && Math.abs(straightenDegrees - o.straightenDegrees) < 0.01f
        && Math.abs(cropLeft - o.cropLeft) < 0.001f
        && Math.abs(cropTop - o.cropTop) < 0.001f
        && Math.abs(cropRight - o.cropRight) < 0.001f
        && Math.abs(cropBottom - o.cropBottom) < 0.001f
        && Math.abs(exposure - o.exposure) < 0.002f
        && Math.abs(brightness - o.brightness) < 0.002f
        && Math.abs(contrast - o.contrast) < 0.002f
        && Math.abs(saturation - o.saturation) < 0.002f
        && Math.abs(warmth - o.warmth) < 0.002f
        && Math.abs(tint - o.tint) < 0.002f
        && Math.abs(fade - o.fade) < 0.002f
        && Math.abs(vignette - o.vignette) < 0.002f
        && filter == o.filter
        && (filter == Filter.ORIGINAL || Math.abs(filterStrength - o.filterStrength) < 0.002f);
  }

  void reset() {
    rotationDegrees = 0;
    flipHorizontal = false;
    flipVertical = false;
    straightenDegrees = 0f;
    cropLeft = 0f;
    cropTop = 0f;
    cropRight = 1f;
    cropBottom = 1f;
    exposure = 0f;
    brightness = 0f;
    contrast = 0f;
    saturation = 0f;
    warmth = 0f;
    tint = 0f;
    fade = 0f;
    vignette = 0f;
    filter = Filter.ORIGINAL;
    filterStrength = 1f;
  }

  boolean hasCropOrOrientationEdits() {
    return rotationDegrees != 0
        || flipHorizontal
        || flipVertical
        || Math.abs(straightenDegrees) > 0.05f
        || Math.abs(cropLeft) > 0.002f
        || Math.abs(cropTop) > 0.002f
        || Math.abs(cropRight - 1f) > 0.002f
        || Math.abs(cropBottom - 1f) > 0.002f;
  }

  boolean hasColorEdits() {
    return Math.abs(exposure) > 0.002f
        || Math.abs(brightness) > 0.002f
        || Math.abs(contrast) > 0.002f
        || Math.abs(saturation) > 0.002f
        || Math.abs(warmth) > 0.002f
        || Math.abs(tint) > 0.002f
        || Math.abs(fade) > 0.002f
        || (filter != Filter.ORIGINAL && filterStrength > 0.002f);
  }

  boolean hasVignette() {
    return vignette > 0.002f;
  }

  boolean hasEdits() {
    return hasCropOrOrientationEdits() || hasColorEdits() || hasVignette();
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
    straightenDegrees = -straightenDegrees;
    float nextLeft = 1f - cropRight;
    float nextRight = 1f - cropLeft;
    float[] clamped = clampCropRect(nextLeft, cropTop, nextRight, cropBottom, MIN_CROP_SIZE);
    cropLeft = clamped[0];
    cropTop = clamped[1];
    cropRight = clamped[2];
    cropBottom = clamped[3];
  }

  void toggleFlipVertical() {
    flipVertical = !flipVertical;
    straightenDegrees = -straightenDegrees;
    float nextTop = 1f - cropBottom;
    float nextBottom = 1f - cropTop;
    float[] clamped = clampCropRect(cropLeft, nextTop, cropRight, nextBottom, MIN_CROP_SIZE);
    cropLeft = clamped[0];
    cropTop = clamped[1];
    cropRight = clamped[2];
    cropBottom = clamped[3];
  }

  /**
   * Returns the minimum uniform scale >= 1 so an image rotated by {@code angleDeg} still covers the
   * entire unrotated frame with zero black corner triangles.
   */
  static float straightenScale(float orientedW, float orientedH, float angleDeg) {
    if (orientedW <= 0f || orientedH <= 0f || Math.abs(angleDeg) < 0.01f) return 1f;
    double rad = Math.toRadians(Math.max(-MAX_STRAIGHTEN_DEG, Math.min(MAX_STRAIGHTEN_DEG, angleDeg)));
    double cos = Math.abs(Math.cos(rad));
    double sin = Math.abs(Math.sin(rad));
    double sx = cos + sin * (orientedH / orientedW);
    double sy = cos + sin * (orientedW / orientedH);
    return (float) Math.max(1.0, Math.max(sx, sy));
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

  /**
   * Computes conservative {@code {exposure, brightness, contrast, saturation}} adjustments in
   * {@code [-1, 1]} from a 256-bin Rec.709 luminance histogram.
   */
  static float[] computeAutoEnhance(int[] lumaHist, int totalPixels) {
    if (lumaHist == null || lumaHist.length < 256 || totalPixels <= 0) {
      return new float[] {0f, 0f, 0f, 0f};
    }
    int t02 = Math.max(1, Math.round(totalPixels * 0.02f));
    int t50 = Math.max(1, totalPixels / 2);
    int t98 = Math.max(1, Math.round(totalPixels * 0.98f));
    int acc = 0;
    int p02 = 0, p50 = 127, p98 = 255;
    boolean got02 = false, got50 = false, got98 = false;
    for (int i = 0; i < 256; i++) {
      acc += Math.max(0, lumaHist[i]);
      if (!got02 && acc >= t02) {
        p02 = i;
        got02 = true;
      }
      if (!got50 && acc >= t50) {
        p50 = i;
        got50 = true;
      }
      if (!got98 && acc >= t98) {
        p98 = i;
        got98 = true;
        break;
      }
    }
    float range = (p98 - p02) / 255f;
    float median = p50 / 255f;
    float midShift = Math.max(-0.22f, Math.min(0.32f, 0.46f - median));
    if (midShift > 0f && p98 > 235) {
      midShift *= Math.max(0.25f, (255f - p98) / 20f);
    }
    float exposure = Math.max(-0.25f, Math.min(0.30f, midShift * 0.65f));
    float brightness = Math.max(-0.15f, Math.min(0.18f, midShift * 0.35f));
    float contrast = 0f;
    if (range < 0.80f) {
      contrast = Math.max(0f, Math.min(0.30f, (0.80f - range) * 0.62f));
    }
    float saturation = range < 0.70f ? 0.14f : 0.08f;
    return new float[] {exposure, brightness, contrast, saturation};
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

  static float[] filterMatrixValues(Filter filter, float strength) {
    float[] id = identityMatrix();
    float s = Math.max(0f, Math.min(1f, strength));
    if (filter == null || filter == Filter.ORIGINAL || s <= 0.002f) return id;
    float[] target = identityMatrix();
    applyFilter(target, filter);
    if (s >= 0.998f) return target;
    for (int i = 0; i < 20; i++) {
      id[i] = id[i] + (target[i] - id[i]) * s;
    }
    return id;
  }

  /** Builds a standard 4x5 row-major RGBA color matrix encoding filter + adjustments. */
  float[] buildColorMatrixValues() {
    float[] m = filterMatrixValues(filter, filterStrength);
    if (Math.abs(exposure) > 0.002f) {
      float gain = (float) Math.pow(2.0, Math.max(-1f, Math.min(1f, exposure)) * 1.15);
      postConcat(m, scaleMatrix(gain, gain, gain));
    }
    if (Math.abs(warmth) > 0.002f || Math.abs(tint) > 0.002f) {
      float w = Math.max(-1f, Math.min(1f, warmth));
      float ti = Math.max(-1f, Math.min(1f, tint));
      postConcat(
          m,
          scaleMatrix(
              Math.max(0.4f, 1f + 0.16f * w + 0.06f * ti),
              Math.max(0.4f, 1f + 0.02f * w - 0.14f * ti),
              Math.max(0.4f, 1f - 0.16f * w + 0.06f * ti)));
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
    if (fade > 0.002f) {
      float f = Math.max(0f, Math.min(1f, fade));
      float scale = 1f - 0.18f * f;
      float lift = 38f * f;
      postConcat(
          m,
          new float[] {
            scale, 0f, 0f, 0f, lift,
            0f, scale, 0f, 0f, lift,
            0f, 0f, scale, 0f, lift,
            0f, 0f, 0f, 1f, 0f
          });
    }
    return m;
  }

  static Shader buildVignetteShader(RectF bounds, float vignette) {
    float clamped = Math.max(0f, Math.min(1f, vignette));
    float maxAlpha = clamped * 0.78f;
    int edgeColor = Color.argb(Math.round(maxAlpha * 255f), 0, 0, 0);
    int midColor = Color.argb(Math.round(maxAlpha * 0.36f * 255f), 0, 0, 0);
    float radius =
        Math.max(
            1f, (float) Math.hypot(bounds.width() * 0.5f, bounds.height() * 0.5f) * 1.05f);
    return new RadialGradient(
        bounds.centerX(),
        bounds.centerY(),
        radius,
        new int[] {0x00000000, 0x00000000, midColor, edgeColor},
        new float[] {0f, 0.45f, 0.76f, 1f},
        Shader.TileMode.CLAMP);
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
      float sx = edit.flipHorizontal ? -1f : 1f;
      float sy = edit.flipVertical ? -1f : 1f;
      float strScale =
          Math.abs(edit.straightenDegrees) > 0.01f
              ? straightenScale(orientedW, orientedH, edit.straightenDegrees)
              : 1f;
      matrix.postScale(sx * strScale, sy * strScale);
      if (Math.abs(edit.straightenDegrees) > 0.01f) {
        matrix.postRotate(edit.straightenDegrees);
      }
      matrix.postTranslate(orientedW * 0.5f - cl, orientedH * 0.5f - ct);
      Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
      if (edit.hasColorEdits()) {
        paint.setColorFilter(
            new ColorMatrixColorFilter(new ColorMatrix(edit.buildColorMatrixValues())));
      }
      canvas.drawBitmap(drawSource, matrix, paint);
      if (edit.hasVignette()) {
        RectF bounds = new RectF(0f, 0f, outW, outH);
        Paint vigPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        vigPaint.setShader(buildVignetteShader(bounds, edit.vignette));
        canvas.drawRect(bounds, vigPaint);
      }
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
