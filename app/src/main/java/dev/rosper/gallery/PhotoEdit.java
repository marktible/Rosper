package dev.rosper.gallery;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.ColorSpace;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Build;
import java.util.ArrayList;
import java.util.List;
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
  static final int MAX_EXPORT_EDGE = 4096;
  static final int MAX_EXPORT_DIMENSION = 65500;
  static final long MIN_EXPORT_PIXEL_BUDGET = 16_000_000L;
  static final long MAX_EXPORT_PIXEL_BUDGET = 64_000_000L;

  static final int HANDLE_NONE = 0;
  static final int HANDLE_TL = 1;
  static final int HANDLE_TR = 2;
  static final int HANDLE_BL = 3;
  static final int HANDLE_BR = 4;
  static final int HANDLE_LEFT = 5;
  static final int HANDLE_TOP = 6;
  static final int HANDLE_RIGHT = 7;
  static final int HANDLE_BOTTOM = 8;
  static final int HANDLE_MOVE = 9;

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
  /** Freehand markup stroke in normalized oriented frame coordinates {@code [0, 1]^2}. */
  static final class Stroke {
    final int color;
    final float widthFrac;
    final float[] points; // flat pairs: [x0, y0, x1, y1, ...]

    Stroke(int color, float widthFrac, float[] points) {
      this.color = color;
      this.widthFrac = Math.max(0.00005f, Math.min(0.5f, widthFrac));
      this.points = points == null ? new float[0] : points.clone();
    }

    Stroke copy() {
      return new Stroke(color, widthFrac, points);
    }

    boolean equalsStroke(Stroke o) {
      if (o == null) return false;
      if (color != o.color || Math.abs(widthFrac - o.widthFrac) > 0.00001f) return false;
      if (points.length != o.points.length) return false;
      for (int i = 0; i < points.length; i++) {
        if (Math.abs(points[i] - o.points[i]) > 0.0001f) return false;
      }
      return true;
    }

    Stroke rotate90() {
      float[] next = new float[points.length];
      for (int i = 0; i + 1 < points.length; i += 2) {
        next[i] = 1f - points[i + 1];
        next[i + 1] = points[i];
      }
      return new Stroke(color, widthFrac, next);
    }

    Stroke flipHorizontal() {
      float[] next = new float[points.length];
      for (int i = 0; i + 1 < points.length; i += 2) {
        next[i] = 1f - points[i];
        next[i + 1] = points[i + 1];
      }
      return new Stroke(color, widthFrac, next);
    }

    Stroke flipVertical() {
      float[] next = new float[points.length];
      for (int i = 0; i + 1 < points.length; i += 2) {
        next[i] = points[i];
        next[i + 1] = 1f - points[i + 1];
      }
      return new Stroke(color, widthFrac, next);
    }
  }

  Filter filter = Filter.ORIGINAL;
  float filterStrength = 1f;
  final List<Stroke> strokes = new ArrayList<>();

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
    for (Stroke s : strokes) {
      out.strokes.add(s.copy());
    }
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
    strokes.clear();
    for (Stroke s : other.strokes) {
      strokes.add(s.copy());
    }
  }

  boolean equalsEdit(PhotoEdit o) {
    if (o == null) return false;
    if (strokes.size() != o.strokes.size()) return false;
    for (int i = 0; i < strokes.size(); i++) {
      if (!strokes.get(i).equalsStroke(o.strokes.get(i))) return false;
    }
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
    strokes.clear();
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

  boolean hasMarkup() {
    return !strokes.isEmpty();
  }

  boolean hasEdits() {
    return hasCropOrOrientationEdits() || hasColorEdits() || hasVignette() || hasMarkup();
  }

  /** Returns true when a bipolar slider transition lands on or crosses zero. */
  static boolean crossedZero(int prev, int next) {
    return prev != next && (next == 0 || (prev < 0 && next > 0) || (prev > 0 && next < 0));
  }

  void rotate90() {
    rotationDegrees = (rotationDegrees + 90) % 360;
    // Both preview and export apply postRotate(rot) before postScale(fx, fy).
    // Since R(90) * F(fx, fy) = F(fy, fx) * R(90), swap horizontal/vertical flips so
    // rotating a flipped photo turns 90 deg CW in screen space in lockstep with the crop rect.
    boolean prevFlipH = flipHorizontal;
    flipHorizontal = flipVertical;
    flipVertical = prevFlipH;
    float prevSpan = Math.min(cropRight - cropLeft, cropBottom - cropTop);
    float floor = Math.max(0.005f, Math.min(MIN_CROP_SIZE, prevSpan));
    float nextLeft = 1f - cropBottom;
    float nextTop = cropLeft;
    float nextRight = 1f - cropTop;
    float nextBottom = cropRight;
    float[] clamped = clampCropRect(nextLeft, nextTop, nextRight, nextBottom, floor);
    cropLeft = clamped[0];
    cropTop = clamped[1];
    cropRight = clamped[2];
    cropBottom = clamped[3];
    for (int i = 0; i < strokes.size(); i++) {
      strokes.set(i, strokes.get(i).rotate90());
    }
  }

  void toggleFlipHorizontal() {
    flipHorizontal = !flipHorizontal;
    straightenDegrees = -straightenDegrees;
    float floor = Math.max(0.005f, Math.min(MIN_CROP_SIZE, cropRight - cropLeft));
    float nextLeft = 1f - cropRight;
    float nextRight = 1f - cropLeft;
    float[] clamped = clampCropRect(nextLeft, cropTop, nextRight, cropBottom, floor);
    cropLeft = clamped[0];
    cropTop = clamped[1];
    cropRight = clamped[2];
    cropBottom = clamped[3];
    for (int i = 0; i < strokes.size(); i++) {
      strokes.set(i, strokes.get(i).flipHorizontal());
    }
  }

  void toggleFlipVertical() {
    flipVertical = !flipVertical;
    straightenDegrees = -straightenDegrees;
    float floor = Math.max(0.005f, Math.min(MIN_CROP_SIZE, cropBottom - cropTop));
    float nextTop = 1f - cropBottom;
    float nextBottom = 1f - cropTop;
    float[] clamped = clampCropRect(cropLeft, nextTop, cropRight, nextBottom, floor);
    cropLeft = clamped[0];
    cropTop = clamped[1];
    cropRight = clamped[2];
    cropBottom = clamped[3];
    for (int i = 0; i < strokes.size(); i++) {
      strokes.set(i, strokes.get(i).flipVertical());
    }
  }

  /**
   * Maps a normalized source coordinate {@code (u, v)} in {@code [0, 1]^2} into normalized oriented
   * (post-rotation, post-flip) frame coordinates matching {@link #renderEditedBitmap}.
   */
  float[] mapSourcePointToOriented(float u, float v) {
    float x = u - 0.5f;
    float y = v - 0.5f;
    int rot = ((rotationDegrees % 360) + 360) % 360;
    float rx;
    float ry;
    switch (rot) {
      case 90 -> {
        rx = -y;
        ry = x;
      }
      case 180 -> {
        rx = -x;
        ry = -y;
      }
      case 270 -> {
        rx = y;
        ry = -x;
      }
      default -> {
        rx = x;
        ry = y;
      }
    }
    if (flipHorizontal) rx = -rx;
    if (flipVertical) ry = -ry;
    return new float[] {rx + 0.5f, ry + 0.5f};
  }

  /**
   * Computes a safe maximum export pixel count derived from the process Java heap limit. When
   * editing without crop/orientation changes, {@code singleBuffer} can filter in-place and budget
   * more pixels safely.
   */
  static long maxExportPixelsForHeap(long maxHeapBytes, boolean singleBuffer) {
    double fraction = singleBuffer ? 0.42 : 0.28;
    long usable = Math.round(Math.max(0L, maxHeapBytes) * fraction / 4.0);
    return Math.max(MIN_EXPORT_PIXEL_BUDGET, Math.min(MAX_EXPORT_PIXEL_BUDGET, usable));
  }

  /**
   * Computes the base dimensions for export capped by both a maximum single dimension (e.g.
   * {@link #MAX_EXPORT_DIMENSION}) and total pixel budget, preserving native resolution on tall or
   * wide extreme-aspect photos instead of crushing them to a 4096 px longest edge.
   */
  static int[] exportSourceDimensionsForBudget(
      int rawWidth, int rawHeight, int maxEdge, long maxPixels) {
    if (rawWidth <= 0 || rawHeight <= 0) return new int[] {0, 0};
    int capEdge = Math.max(1, maxEdge);
    long capPixels = Math.max(1L, maxPixels);
    double scale = 1.0;
    int longest = Math.max(rawWidth, rawHeight);
    if (longest > capEdge) {
      scale = Math.min(scale, (double) capEdge / longest);
    }
    double pixels = (double) rawWidth * (double) rawHeight;
    if (pixels * scale * scale > capPixels) {
      scale = Math.min(scale, Math.sqrt((double) capPixels / pixels));
    }
    if (scale >= 0.999999) {
      return new int[] {rawWidth, rawHeight};
    }
    return new int[] {
      Math.max(1, (int) Math.round(rawWidth * scale)),
      Math.max(1, (int) Math.round(rawHeight * scale))
    };
  }

  /**
   * Computes the expected exported output dimensions after orientation, crop, single-edge cap, and
   * pixel budget cap.
   */
  static int[] computeExportOutputDimensions(
      int rawWidth, int rawHeight, PhotoEdit edit, int maxEdge, long maxPixels) {
    if (rawWidth <= 0 || rawHeight <= 0) return new int[] {0, 0};
    if (edit == null) {
      return exportSourceDimensionsForBudget(rawWidth, rawHeight, maxEdge, maxPixels);
    }
    int rot = ((edit.rotationDegrees % 360) + 360) % 360;
    boolean swapped = rot % 180 != 0;
    int ow = swapped ? rawHeight : rawWidth;
    int oh = swapped ? rawWidth : rawHeight;
    int cl = Math.max(0, Math.min(ow - 1, Math.round(edit.cropLeft * ow)));
    int ct = Math.max(0, Math.min(oh - 1, Math.round(edit.cropTop * oh)));
    int cr = Math.max(cl + 1, Math.min(ow, Math.round(edit.cropRight * ow)));
    int cb = Math.max(ct + 1, Math.min(oh, Math.round(edit.cropBottom * oh)));
    return exportSourceDimensionsForBudget(
        Math.max(1, cr - cl), Math.max(1, cb - ct), maxEdge, maxPixels);
  }

  /**
   * Returns a normalized minimum crop span tailored to the image's longest axis so extreme-aspect
   * scrolling screenshots (e.g. 1272x61826) can be cropped down to normal screen-sized slices.
   */
  static float minCropSizeForLongestAxis(int longestAxisPx) {
    if (longestAxisPx <= 4000) return MIN_CROP_SIZE;
    return Math.max(0.008f, Math.min(MIN_CROP_SIZE, 320f / longestAxisPx));
  }

  /**
   * Computes the minimal axis-aligned source rectangle {@code {left, top, right, bottom}} in
   * EXIF-oriented source pixels {@code [0..rawW] x [0..rawH]} required to render {@code edit}'s
   * crop region (accounting for rotation, flips, and straighten angle) plus {@code padPx}.
   */
  static int[] computeSourceRegionForCrop(int rawW, int rawH, PhotoEdit edit, int padPx) {
    if (rawW <= 0 || rawH <= 0) return new int[] {0, 0, 0, 0};
    if (edit == null) return new int[] {0, 0, rawW, rawH};
    int rot = ((edit.rotationDegrees % 360) + 360) % 360;
    boolean swapped = rot % 180 != 0;
    float orientedW = swapped ? rawH : rawW;
    float orientedH = swapped ? rawW : rawH;
    float fx = edit.flipHorizontal ? -1f : 1f;
    float fy = edit.flipVertical ? -1f : 1f;
    float strScale =
        Math.abs(edit.straightenDegrees) > 0.01f
            ? straightenScale(orientedW, orientedH, edit.straightenDegrees)
            : 1f;
    double rad = -Math.toRadians(Math.abs(edit.straightenDegrees) > 0.01f ? edit.straightenDegrees : 0f);
    double cos = Math.cos(rad);
    double sin = Math.sin(rad);

    float cl = edit.cropLeft * orientedW;
    float ct = edit.cropTop * orientedH;
    float cr = edit.cropRight * orientedW;
    float cb = edit.cropBottom * orientedH;
    float[] xs = {cl, cr, cr, cl};
    float[] ys = {ct, ct, cb, cb};

    float minX = Float.POSITIVE_INFINITY;
    float minY = Float.POSITIVE_INFINITY;
    float maxX = Float.NEGATIVE_INFINITY;
    float maxY = Float.NEGATIVE_INFINITY;
    for (int i = 0; i < 4; i++) {
      // Inverse of forward transform:
      // 1) subtract oriented center
      double x = xs[i] - orientedW * 0.5;
      double y = ys[i] - orientedH * 0.5;
      // 2) inverse straighten rotation
      double ux = x * cos - y * sin;
      double uy = x * sin + y * cos;
      // 3) inverse flip and straighten scale
      double sx = ux / (fx * strScale);
      double sy = uy / (fy * strScale);
      // 4) inverse 90-degree rotation
      double rx;
      double ry;
      switch (rot) {
        case 90 -> {
          rx = sy;
          ry = -sx;
        }
        case 180 -> {
          rx = -sx;
          ry = -sy;
        }
        case 270 -> {
          rx = -sy;
          ry = sx;
        }
        default -> {
          rx = sx;
          ry = sy;
        }
      }
      // 5) add source center
      float srcX = (float) (rx + rawW * 0.5);
      float srcY = (float) (ry + rawH * 0.5);
      if (srcX < minX) minX = srcX;
      if (srcY < minY) minY = srcY;
      if (srcX > maxX) maxX = srcX;
      if (srcY > maxY) maxY = srcY;
    }

    int pad = Math.max(2, padPx);
    int left = Math.max(0, Math.min(rawW - 1, (int) Math.floor(minX) - pad));
    int top = Math.max(0, Math.min(rawH - 1, (int) Math.floor(minY) - pad));
    int right = Math.max(left + 1, Math.min(rawW, (int) Math.ceil(maxX) + pad));
    int bottom = Math.max(top + 1, Math.min(rawH, (int) Math.ceil(maxY) + pad));
    return new int[] {left, top, right, bottom};
  }

  /**
   * Computes the oriented base dimensions used for export after applying {@code maxEdge} capping
   * (matching {@code PhotoEditor.decodeSourceForSave()}).
   */
  static int[] exportSourceDimensions(int rawWidth, int rawHeight, int maxEdge) {
    if (rawWidth <= 0 || rawHeight <= 0) return new int[] {0, 0};
    int cap = Math.max(1, maxEdge);
    int longest = Math.max(rawWidth, rawHeight);
    if (longest <= cap) return new int[] {rawWidth, rawHeight};
    float scale = (float) cap / longest;
    return new int[] {
      Math.max(1, Math.round(rawWidth * scale)), Math.max(1, Math.round(rawHeight * scale))
    };
  }

  /**
   * Applies a normalized crop handle drag delta {@code (dx, dy)} to {@code [left, top, right,
   * bottom]}. When {@code targetAspect > 0}, corner handles project onto the target aspect diagonal
   * (incorporating both {@code dx} and {@code dy}) and edge handles shift the opposite
   * perpendicular boundary within {@code [0, 1]} instead of freezing symmetrically around center.
   */
  static float[] dragCropRect(
      float left,
      float top,
      float right,
      float bottom,
      int handle,
      float dx,
      float dy,
      float orientedAspect,
      float targetAspect,
      float minSize) {
    float min = Math.max(0.005f, Math.min(0.95f, minSize));
    if (handle == HANDLE_MOVE) {
      float w = Math.max(min, Math.min(1f, right - left));
      float h = Math.max(min, Math.min(1f, bottom - top));
      float nextLeft = Math.max(0f, Math.min(1f - w, left + dx));
      float nextTop = Math.max(0f, Math.min(1f - h, top + dy));
      return new float[] {nextLeft, nextTop, nextLeft + w, nextTop + h};
    }

    if (targetAspect <= 0f || orientedAspect <= 0f) {
      float l = left;
      float t = top;
      float r = right;
      float b = bottom;
      switch (handle) {
        case HANDLE_TL -> {
          l = Math.max(0f, Math.min(r - min, l + dx));
          t = Math.max(0f, Math.min(b - min, t + dy));
        }
        case HANDLE_TR -> {
          r = Math.min(1f, Math.max(l + min, r + dx));
          t = Math.max(0f, Math.min(b - min, t + dy));
        }
        case HANDLE_BL -> {
          l = Math.max(0f, Math.min(r - min, l + dx));
          b = Math.min(1f, Math.max(t + min, b + dy));
        }
        case HANDLE_BR -> {
          r = Math.min(1f, Math.max(l + min, r + dx));
          b = Math.min(1f, Math.max(t + min, b + dy));
        }
        case HANDLE_LEFT -> l = Math.max(0f, Math.min(r - min, l + dx));
        case HANDLE_RIGHT -> r = Math.min(1f, Math.max(l + min, r + dx));
        case HANDLE_TOP -> t = Math.max(0f, Math.min(b - min, t + dy));
        case HANDLE_BOTTOM -> b = Math.min(1f, Math.max(t + min, b + dy));
        default -> {
          return new float[] {left, top, right, bottom};
        }
      }
      return clampCropRect(l, t, r, b, min);
    }

    float safeOriented = Math.max(0.01f, orientedAspect);
    float normRatio = targetAspect / safeOriented;
    float l = left;
    float t = top;
    float r = right;
    float b = bottom;

    if (handle == HANDLE_LEFT || handle == HANDLE_RIGHT) {
      float cy = (top + bottom) * 0.5f;
      float anchorX = handle == HANDLE_LEFT ? right : left;
      float availW = handle == HANDLE_LEFT ? anchorX : 1f - anchorX;
      float rawSpanW = handle == HANDLE_LEFT ? (anchorX - (left + dx)) : ((right + dx) - anchorX);
      float maxSpanW = Math.max(0f, Math.min(availW, normRatio));
      float minSpanW = Math.min(maxSpanW, Math.max(min, min * normRatio));
      float spanW = Math.max(minSpanW, Math.min(maxSpanW, rawSpanW));
      float spanH = spanW / normRatio;
      if (handle == HANDLE_LEFT) {
        l = anchorX - spanW;
        r = anchorX;
      } else {
        l = anchorX;
        r = anchorX + spanW;
      }
      t = cy - spanH * 0.5f;
      b = cy + spanH * 0.5f;
      if (t < 0f) {
        t = 0f;
        b = spanH;
      } else if (b > 1f) {
        b = 1f;
        t = 1f - spanH;
      }
    } else if (handle == HANDLE_TOP || handle == HANDLE_BOTTOM) {
      float cx = (left + right) * 0.5f;
      float anchorY = handle == HANDLE_TOP ? bottom : top;
      float availH = handle == HANDLE_TOP ? anchorY : 1f - anchorY;
      float rawSpanH = handle == HANDLE_TOP ? (anchorY - (top + dy)) : ((bottom + dy) - anchorY);
      float maxSpanH = Math.max(0f, Math.min(availH, 1f / normRatio));
      float minSpanH = Math.min(maxSpanH, Math.max(min, min / normRatio));
      float spanH = Math.max(minSpanH, Math.min(maxSpanH, rawSpanH));
      float spanW = spanH * normRatio;
      if (handle == HANDLE_TOP) {
        t = anchorY - spanH;
        b = anchorY;
      } else {
        t = anchorY;
        b = anchorY + spanH;
      }
      l = cx - spanW * 0.5f;
      r = cx + spanW * 0.5f;
      if (l < 0f) {
        l = 0f;
        r = spanW;
      } else if (r > 1f) {
        r = 1f;
        l = 1f - spanW;
      }
    } else if (handle == HANDLE_TL
        || handle == HANDLE_TR
        || handle == HANDLE_BL
        || handle == HANDLE_BR) {
      boolean dragLeft = handle == HANDLE_TL || handle == HANDLE_BL;
      boolean dragTop = handle == HANDLE_TL || handle == HANDLE_TR;
      float anchorX = dragLeft ? right : left;
      float anchorY = dragTop ? bottom : top;
      float availW = dragLeft ? anchorX : 1f - anchorX;
      float availH = dragTop ? anchorY : 1f - anchorY;
      float candW = dragLeft ? (anchorX - (left + dx)) : ((right + dx) - anchorX);
      float candH = dragTop ? (anchorY - (top + dy)) : ((bottom + dy) - anchorY);
      // Orthogonal projection of screen-proportional corner vector (candW * orientedAspect, candH)
      // onto the target aspect diagonal (targetAspect, 1), keeping dx and dy balanced.
      float projectedH =
          (candW * safeOriented * targetAspect + candH) / (targetAspect * targetAspect + 1f);
      float maxSpanH = Math.max(0f, Math.min(availH, availW / normRatio));
      float minSpanH = Math.min(maxSpanH, Math.max(min, min / normRatio));
      float spanH = Math.max(minSpanH, Math.min(maxSpanH, projectedH));
      float spanW = spanH * normRatio;
      if (dragLeft) {
        l = anchorX - spanW;
        r = anchorX;
      } else {
        l = anchorX;
        r = anchorX + spanW;
      }
      if (dragTop) {
        t = anchorY - spanH;
        b = anchorY;
      } else {
        t = anchorY;
        b = anchorY + spanH;
      }
    } else {
      return new float[] {left, top, right, bottom};
    }

    return new float[] {
      Math.max(0f, Math.min(1f, l)),
      Math.max(0f, Math.min(1f, t)),
      Math.max(0f, Math.min(1f, r)),
      Math.max(0f, Math.min(1f, b))
    };
  }

  /**
   * Returns whether an RGB color space is safe to preserve directly in an 8-bit SDR JPEG export
   * (e.g., Display P3, Adobe RGB, DCI-P3, sRGB), rejecting non-RGB, linear, extended-range, or
   * HDR transfer color spaces (PQ/HLG/scRGB).
   */
  static boolean isSafeExportRgbColorSpace(
      boolean isRgb,
      boolean hasTransferParams,
      double transferGamma,
      float minValue,
      float maxValue,
      String name) {
    if (!isRgb || !hasTransferParams) return false;
    if (!Double.isFinite(transferGamma) || transferGamma < 1.2 || transferGamma > 4.0) return false;
    if (!Float.isFinite(minValue) || !Float.isFinite(maxValue)) return false;
    if (minValue < -0.001f || maxValue > 1.001f) return false;
    if (name != null) {
      String lower = name.toLowerCase(Locale.ROOT);
      if (lower.contains("hlg")
          || lower.contains("hybrid log")
          || lower.contains("pq")
          || lower.contains("perceptual quantizer")
          || lower.contains("st2084")
          || lower.contains("scrgb")
          || lower.contains("extended")
          || lower.contains("linear")) {
        return false;
      }
    }
    return true;
  }

  static ColorSpace resolveExportColorSpace(ColorSpace sourceCs) {
    ColorSpace srgb = ColorSpace.get(ColorSpace.Named.SRGB);
    if (sourceCs == null || sourceCs.isSrgb()) return srgb;
    if (sourceCs.getModel() != ColorSpace.Model.RGB || !(sourceCs instanceof ColorSpace.Rgb rgb)) {
      return srgb;
    }
    if (Build.VERSION.SDK_INT >= 34) {
      if (sourceCs.equals(ColorSpace.get(ColorSpace.Named.BT2020_HLG))
          || sourceCs.equals(ColorSpace.get(ColorSpace.Named.BT2020_PQ))) {
        return srgb;
      }
    }
    ColorSpace.Rgb.TransferParameters tp = rgb.getTransferParameters();
    float minVal = Math.min(rgb.getMinValue(0), Math.min(rgb.getMinValue(1), rgb.getMinValue(2)));
    float maxVal = Math.max(rgb.getMaxValue(0), Math.max(rgb.getMaxValue(1), rgb.getMaxValue(2)));
    boolean safe =
        isSafeExportRgbColorSpace(
            true, tp != null, tp != null ? tp.g : Double.NaN, minVal, maxVal, rgb.getName());
    return safe ? sourceCs : srgb;
  }

  /** Returns whether the opaque JPEG export canvas should be pre-filled with white before draw. */
  static boolean shouldFillOpaqueBackground(boolean sourceHasAlpha) {
    return sourceHasAlpha;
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
    float min = Math.max(0.005f, Math.min(0.95f, minSize));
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
      ColorSpace targetCs = resolveExportColorSpace(drawSource.getColorSpace());
      Bitmap out;
      try {
        out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888, false, targetCs);
      } catch (IllegalArgumentException ignored) {
        out =
            Bitmap.createBitmap(
                outW, outH, Bitmap.Config.ARGB_8888, false, ColorSpace.get(ColorSpace.Named.SRGB));
      }
      Canvas canvas = new Canvas(out);
      if (shouldFillOpaqueBackground(drawSource.hasAlpha())) {
        canvas.drawColor(Color.WHITE);
      }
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
      if (edit.hasMarkup()) {
        drawStrokesOnCanvas(
            canvas, edit.strokes, orientedW, orientedH, -cl, -ct, Math.min(orientedW, orientedH));
      }
      return out;
    } finally {
      if (copiedHardware) drawSource.recycle();
    }
  }

  /**
   * Renders an edited bitmap from a cropped source region ({@code regionInRaw} inside a full
   * {@code fullRawW x fullRawH} EXIF-oriented source) directly at {@code outW x outH}. Avoids
   * allocating or downsampling the entire multi-megapixel source when exporting a crop.
   */
  static Bitmap renderEditedRegionBitmap(
      Bitmap regionSource,
      int fullRawW,
      int fullRawH,
      Rect regionInRaw,
      PhotoEdit edit,
      int outW,
      int outH) {
    if (regionSource == null
        || regionSource.isRecycled()
        || regionInRaw == null
        || regionInRaw.isEmpty()
        || fullRawW <= 0
        || fullRawH <= 0
        || outW <= 0
        || outH <= 0) {
      return null;
    }
    Bitmap drawSource = regionSource;
    boolean copiedHardware = false;
    if (regionSource.getConfig() == Bitmap.Config.HARDWARE) {
      drawSource = regionSource.copy(Bitmap.Config.ARGB_8888, false);
      if (drawSource == null) return null;
      copiedHardware = true;
    }
    try {
      int rot = ((edit.rotationDegrees % 360) + 360) % 360;
      boolean swapped = rot % 180 != 0;
      float orientedW = swapped ? fullRawH : fullRawW;
      float orientedH = swapped ? fullRawW : fullRawH;
      float cl = Math.max(0f, Math.min(orientedW - 1f, edit.cropLeft * orientedW));
      float ct = Math.max(0f, Math.min(orientedH - 1f, edit.cropTop * orientedH));
      float cr = Math.max(cl + 1f, Math.min(orientedW, edit.cropRight * orientedW));
      float cb = Math.max(ct + 1f, Math.min(orientedH, edit.cropBottom * orientedH));
      float cropW = Math.max(1f, cr - cl);
      float cropH = Math.max(1f, cb - ct);
      float outScaleX = outW / cropW;
      float outScaleY = outH / cropH;

      ColorSpace targetCs = resolveExportColorSpace(drawSource.getColorSpace());
      Bitmap out;
      try {
        out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888, false, targetCs);
      } catch (IllegalArgumentException ignored) {
        out =
            Bitmap.createBitmap(
                outW, outH, Bitmap.Config.ARGB_8888, false, ColorSpace.get(ColorSpace.Named.SRGB));
      }
      Canvas canvas = new Canvas(out);
      if (shouldFillOpaqueBackground(drawSource.hasAlpha())) {
        canvas.drawColor(Color.WHITE);
      }
      Matrix matrix = new Matrix();
      // 1) Map regionSource bitmap pixels into full EXIF-oriented source coordinates.
      float regScaleX = (float) regionInRaw.width() / Math.max(1, drawSource.getWidth());
      float regScaleY = (float) regionInRaw.height() / Math.max(1, drawSource.getHeight());
      matrix.postScale(regScaleX, regScaleY);
      matrix.postTranslate(regionInRaw.left, regionInRaw.top);
      // 2) Full-source centered orientation, flip, straighten, and crop translation.
      matrix.postTranslate(-fullRawW * 0.5f, -fullRawH * 0.5f);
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
      // 3) Scale cropped oriented space into output bitmap dimensions.
      matrix.postScale(outScaleX, outScaleY);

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
      if (edit.hasMarkup()) {
        float outScale = Math.min(outScaleX, outScaleY);
        drawStrokesOnCanvas(
            canvas,
            edit.strokes,
            orientedW * outScaleX,
            orientedH * outScaleY,
            -cl * outScaleX,
            -ct * outScaleY,
            Math.min(orientedW, orientedH) * outScale);
      }
      return out;
    } finally {
      if (copiedHardware) drawSource.recycle();
    }
  }

  /**
   * Applies color edits, vignette, and markup directly onto a mutable source bitmap (used only when
   * there are no crop/orientation changes), cutting peak export memory roughly in half for large
   * 30-50 MP photos. Returns {@code mutableSource} itself so callers must NOT double-recycle.
   */
  static Bitmap renderEditedBitmapInPlace(Bitmap mutableSource, PhotoEdit edit) {
    if (mutableSource == null || mutableSource.isRecycled() || !mutableSource.isMutable()) {
      return renderEditedBitmap(mutableSource, edit);
    }
    int sw = mutableSource.getWidth();
    int sh = mutableSource.getHeight();
    if (sw <= 0 || sh <= 0) return null;

    Canvas dstCanvas = new Canvas(mutableSource);
    if (edit.hasColorEdits()) {
      int stripH = Math.min(512, sh);
      Bitmap scratch = null;
      try {
        ColorSpace cs = resolveExportColorSpace(mutableSource.getColorSpace());
        try {
          scratch = Bitmap.createBitmap(sw, stripH, Bitmap.Config.ARGB_8888, false, cs);
        } catch (IllegalArgumentException ignored) {
          scratch = Bitmap.createBitmap(sw, stripH, Bitmap.Config.ARGB_8888);
        }
        Canvas scratchCanvas = new Canvas(scratch);
        Paint filterPaint = new Paint();
        filterPaint.setColorFilter(
            new ColorMatrixColorFilter(new ColorMatrix(edit.buildColorMatrixValues())));
        Paint copyPaint = new Paint();
        Rect srcRect = new Rect();
        Rect dstRect = new Rect();
        boolean fillBg = shouldFillOpaqueBackground(mutableSource.hasAlpha());
        for (int y = 0; y < sh; y += stripH) {
          int h = Math.min(stripH, sh - y);
          srcRect.set(0, y, sw, y + h);
          dstRect.set(0, 0, sw, h);
          if (fillBg) {
            scratchCanvas.drawColor(Color.WHITE);
          } else {
            scratch.eraseColor(Color.TRANSPARENT);
          }
          scratchCanvas.drawBitmap(mutableSource, srcRect, dstRect, filterPaint);
          dstCanvas.drawBitmap(scratch, dstRect, srcRect, copyPaint);
        }
      } finally {
        if (scratch != null && !scratch.isRecycled()) scratch.recycle();
      }
    }
    if (edit.hasVignette()) {
      RectF bounds = new RectF(0f, 0f, sw, sh);
      Paint vigPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
      vigPaint.setShader(buildVignetteShader(bounds, edit.vignette));
      dstCanvas.drawRect(bounds, vigPaint);
    }
    if (edit.hasMarkup()) {
      drawStrokesOnCanvas(dstCanvas, edit.strokes, sw, sh, 0f, 0f, Math.min(sw, sh));
    }
    return mutableSource;
  }

  /**
   * Converts a desired brush diameter in screen pixels into a normalized stroke {@code widthFrac}
   * relative to {@code min(orientedScreenW, orientedScreenH)}, accounting for active zoom so the
   * drawn stroke matches the slider dot consistently across resolutions, aspect ratios, and zooms.
   */
  static float brushWidthFracForScreenSize(
      float desiredScreenPx, float orientedScreenW, float orientedScreenH, float zoom) {
    float ref = Math.min(orientedScreenW, orientedScreenH) * Math.max(1f, zoom);
    if (ref <= 0.001f || desiredScreenPx <= 0f) return 0.01f;
    return Math.max(0.00005f, Math.min(0.5f, desiredScreenPx / ref));
  }

  static void drawStrokesOnCanvas(
      Canvas canvas,
      List<Stroke> strokes,
      float orientedW,
      float orientedH,
      float offsetX,
      float offsetY,
      float widthRefPx) {
    drawStrokesOnCanvas(canvas, strokes, orientedW, orientedH, offsetX, offsetY, widthRefPx, 1f);
  }

  static void drawStrokesOnCanvas(
      Canvas canvas,
      List<Stroke> strokes,
      float orientedW,
      float orientedH,
      float offsetX,
      float offsetY,
      float widthRefPx,
      float minStrokePx) {
    if (strokes == null || strokes.isEmpty() || orientedW <= 0f || orientedH <= 0f) return;
    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    p.setStyle(Paint.Style.STROKE);
    p.setStrokeCap(Paint.Cap.ROUND);
    p.setStrokeJoin(Paint.Join.ROUND);
    Path path = new Path();
    float floor = Math.max(0.001f, minStrokePx);
    for (Stroke s : strokes) {
      if (s == null || s.points.length < 2) continue;
      p.setColor(s.color);
      p.setStrokeWidth(Math.max(floor, s.widthFrac * widthRefPx));
      float x0 = s.points[0] * orientedW + offsetX;
      float y0 = s.points[1] * orientedH + offsetY;
      if (s.points.length == 2) {
        canvas.drawPoint(x0, y0, p);
        continue;
      }
      path.rewind();
      path.moveTo(x0, y0);
      float prevX = x0;
      float prevY = y0;
      for (int i = 2; i + 1 < s.points.length; i += 2) {
        float x = s.points[i] * orientedW + offsetX;
        float y = s.points[i + 1] * orientedH + offsetY;
        path.quadTo(prevX, prevY, (prevX + x) * 0.5f, (prevY + y) * 0.5f);
        prevX = x;
        prevY = y;
      }
      path.lineTo(prevX, prevY);
      canvas.drawPath(path, p);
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
