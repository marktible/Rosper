package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.graphics.*;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.view.*;
import java.util.ArrayList;

@SuppressLint("ViewConstructor")
final class ZoomImage extends androidx.appcompat.widget.AppCompatImageView
    implements MediaGestures.Viewport {
  private static final int MAX_DETAIL_TILES = 14;
  private static final long MAX_DETAIL_PIXELS =
      Runtime.getRuntime().maxMemory() >= 256L * 1024 * 1024 ? 64_000_000L : 32_000_000L;

  private static final class DetailTile {
    final Bitmap bitmap;
    final RectF bounds;
    final boolean opaque;
    final float scale;
    final boolean capped;
    final long pixels;

    DetailTile(Bitmap bitmap, RectF bounds, boolean opaque, float scale, boolean capped) {
      this.bitmap = bitmap;
      this.bounds = bounds;
      this.opaque = opaque;
      this.scale = scale;
      this.capped = capped;
      this.pixels = (long) bitmap.getWidth() * bitmap.getHeight();
    }
  }

  private final Matrix transform = new Matrix();
  private final Matrix inverseTransform = new Matrix();
  private final Matrix scratchMatrix = new Matrix();
  private final RectF drawBounds = new RectF();
  private final RectF srcBounds = new RectF();
  private final RectF dstBounds = new RectF();
  private final ArrayList<DetailTile> detailTiles = new ArrayList<>(MAX_DETAIL_TILES);
  private final float[][] scratchBounds = new float[MAX_DETAIL_TILES][4];
  private long detailPixels;
  private final Paint detailPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  Runnable onViewportChanged;
  private float zoom = 1;
  private int viewRotation;
  private ValueAnimator rotator;
  private int sourceWidth, sourceHeight;
  private final MediaGestures gestures;
  private final GallerySettings settings;
  private final DisplayRefresh.MotionLock refreshLock;
  private boolean refreshLockHeld;
  private final Paint previewPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final RectF previewBounds = new RectF();
  private Bitmap fadingPreview;
  private boolean fading;
  private ValueAnimator fadeAnim, zoomTransAnim;
  private long fadeStartNanos;
  private int fadeDurationMs;
  private boolean zoomTransitioning;
  private long zoomTransStartNanos;
  private int zoomTransDurationMs;
  private float zoomTransStartZoom,
      zoomTransTargetZoom,
      zoomTransCurrentZoom,
      zoomTransStartCx,
      zoomTransStartCy,
      zoomTransEndCx,
      zoomTransEndCy,
      zoomTransCurrentCx,
      zoomTransCurrentCy,
      zoomTransTapX,
      zoomTransTapY;

  ZoomImage(MainActivity c) {
    super(c);
    DisplayRefresh.requestHighFrameRate(this);
    settings = c.settings;
    refreshLock = c.motionRefreshLock;
    setScaleType(ScaleType.MATRIX);
    setContentDescription("Photo");
    gestures = new MediaGestures(c, this, this);
  }

  private void updateRefreshLock() {
    if (refreshLock == null) return;
    boolean active = zoomTransitioning || rotator != null || fading;
    if (active && (!refreshLockHeld || !refreshLock.hasHolder(this))) {
      refreshLockHeld = true;
      refreshLock.acquire(this, this);
    } else if (!active && refreshLockHeld) {
      refreshLockHeld = false;
      refreshLock.release(this);
    }
  }

  @SuppressLint("ClickableViewAccessibility")
  @Override
  public boolean onTouchEvent(MotionEvent e) {
    if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
      endPreviewFade();
      cancelZoomTransition(true);
    }
    return gestures.touch(e);
  }

  @Override
  public boolean performClick() {
    return super.performClick();
  }

  boolean isZoomed() {
    return gestures.isZoomed() || zoomTransitioning;
  }

  boolean isPinching() {
    return gestures.isPinching();
  }

  boolean isFlinging() {
    return gestures.isFlinging();
  }

  private final float[] flingDeltaScratch = new float[2];

  boolean flingLeadViewport(float leadSeconds, RectF out) {
    if (!gestures.isFlinging() || out == null) return false;
    Drawable d = getDrawable();
    if (d == null) return false;
    int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
    if (dw <= 0 || dh <= 0 || getWidth() <= 0 || getHeight() <= 0) return false;
    RectF vis = viewport();
    if (vis == null || vis.isEmpty()) return false;
    gestures.flingPredictedDelta(leadSeconds, flingDeltaScratch);
    float scale = zoom * fitScale(dw, dh);
    if (scale <= 1e-4f) return false;
    float normW = dw * scale;
    float normH = dh * scale;
    float rawShiftX = -flingDeltaScratch[0] / normW;
    float rawShiftY = -flingDeltaScratch[1] / normH;
    float vw = vis.width(), vh = vis.height();
    float shiftX = Math.max(-0.40f * vw, Math.min(0.40f * vw, rawShiftX));
    float shiftY = Math.max(-0.40f * vh, Math.min(0.40f * vh, rawShiftY));
    if (Math.abs(shiftX) < 1e-4f && Math.abs(shiftY) < 1e-4f) return false;
    float nl = Math.max(0f, Math.min(1f - vw, vis.left + shiftX));
    float nt = Math.max(0f, Math.min(1f - vh, vis.top + shiftY));
    out.set(nl, nt, nl + vw, nt + vh);
    return true;
  }

  boolean isZoomingIn() {
    return gestures.isZoomingIn() || zoomTransitioning;
  }

  boolean isZoomingOutToBase() {
    return gestures.isZoomingOutToBase();
  }

  /**
   * Computes the final resting viewport and source scale for an active double-tap zoom-in
   * animation without mutating the live matrix, allowing detail decoding to start on frame 0.
   */
  boolean targetDetailViewport(RectF outViewport, float[] outSourceScale) {
    Drawable d = getDrawable();
    if (d == null || outViewport == null || outSourceScale == null || outSourceScale.length == 0) {
      return false;
    }
    int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
    int vw = getWidth(), vh = getHeight();
    if (dw <= 0 || dh <= 0 || vw <= 0 || vh <= 0 || sourceWidth <= 0 || sourceHeight <= 0) {
      return false;
    }
    float fit = fitScale(dw, dh);
    if (fit <= 0f) return false;
    float targetZoom;
    if (zoomTransitioning) {
      targetZoom = Math.min(maxZoom(), Math.max(1f, zoomTransTargetZoom));
      float s = targetZoom * fit;
      scratchMatrix.setScale(s, s);
      scratchMatrix.postTranslate(zoomTransEndCx - dw * s / 2f, zoomTransEndCy - dh * s / 2f);
    } else if (gestures.isZoomingIn()) {
      targetZoom = Math.min(maxZoom(), Math.max(1f, gestures.zoomTarget()));
      float curZoom = Math.max(1e-4f, zoom);
      scratchMatrix.set(transform);
      scratchMatrix.postScale(
          targetZoom / curZoom,
          targetZoom / curZoom,
          gestures.zoomFocusX(),
          gestures.zoomFocusY());
      dstBounds.set(0, 0, dw, dh);
      scratchMatrix.mapRect(dstBounds);
      float tx =
          dstBounds.width() <= vw
              ? vw / 2f - dstBounds.centerX()
              : Math.min(0f, -dstBounds.left) + Math.max(0f, vw - dstBounds.right);
      float ty =
          dstBounds.height() <= vh
              ? vh / 2f - dstBounds.centerY()
              : Math.min(0f, -dstBounds.top) + Math.max(0f, vh - dstBounds.bottom);
      scratchMatrix.postTranslate(tx, ty);
    } else {
      return false;
    }
    if (!scratchMatrix.invert(inverseTransform)) return false;
    dstBounds.set(0, 0, vw, vh);
    inverseTransform.mapRect(dstBounds);
    if (!dstBounds.intersect(0, 0, dw, dh)) return false;
    outViewport.set(
        Math.max(0f, dstBounds.left / dw),
        Math.max(0f, dstBounds.top / dh),
        Math.min(1f, dstBounds.right / dw),
        Math.min(1f, dstBounds.bottom / dh));
    outSourceScale[0] = Math.min(1f, targetZoom * fitScale(sourceWidth, sourceHeight));
    return !outViewport.isEmpty();
  }

  boolean hasDetail() {
    return !detailTiles.isEmpty();
  }

  int viewRotation() {
    return viewRotation;
  }

  boolean hasFadingPreview() {
    return fadingPreview != null;
  }

  void seedFirstTap(long upTimeMs, float x, float y) {
    gestures.seedFirstTap(upTimeMs, x, y);
  }

  void triggerDoubleTap(float x, float y) {
    cancelZoomTransition(true);
    gestures.triggerDoubleTap(x, y);
  }

  void stopMotion() {
    gestures.cancel();
    cancelZoomTransition(true);
    stopRotation(true);
    endPreviewFade();
  }

  void imageBounds(RectF bounds) {
    Drawable photo = getDrawable();
    if (photo == null) {
      bounds.setEmpty();
      return;
    }
    bounds.set(0, 0, photo.getIntrinsicWidth(), photo.getIntrinsicHeight());
    transform.mapRect(bounds);
  }

  void rotate90() {
    stopRotation(true);
    gestures.cancel();
    Drawable d = getDrawable();
    int from = viewRotation;
    float fromScale = d == null ? 1f : fitScale(d.getIntrinsicWidth(), d.getIntrinsicHeight());
    viewRotation = (viewRotation + 90) % 360;
    clearDetail();
    if (d == null
        || d.getIntrinsicWidth() <= 0
        || d.getIntrinsicHeight() <= 0
        || getWidth() <= 0
        || getHeight() <= 0) {
      return;
    }
    float toScale = fitScale(d.getIntrinsicWidth(), d.getIntrinsicHeight());
    int dur = settings.duration(220);
    if (dur == 0) {
      fit();
      if (onViewportChanged != null) onViewportChanged.run();
      return;
    }
    zoom = 1;
    applyRotation(from, fromScale);
    ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
    animator.setDuration(dur);
    animator.setInterpolator(Motion.EMPHASIZED);
    animator.addUpdateListener(
        animation -> {
          float f = (float) animation.getAnimatedValue();
          applyRotation(from + 90f * f, fromScale + (toScale - fromScale) * f);
          if (refreshLock != null && refreshLockHeld) refreshLock.pulse(this, this);
        });
    animator.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationEnd(Animator animation) {
            if (rotator != animator) return;
            rotator = null;
            updateRefreshLock();
            fit();
            if (onViewportChanged != null) onViewportChanged.run();
          }
        });
    rotator = animator;
    updateRefreshLock();
    animator.start();
  }

  private void stopRotation(boolean settle) {
    if (rotator == null) return;
    ValueAnimator animator = rotator;
    rotator = null;
    animator.removeAllListeners();
    animator.cancel();
    updateRefreshLock();
    if (settle) fit();
  }

  /** Rotates the drawable around its center by degrees, scales it, and centers it in the view. */
  private void applyRotation(float degrees, float scale) {
    Drawable d = getDrawable();
    if (d == null) return;
    float dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
    transform.setRotate(degrees, dw / 2f, dh / 2f);
    transform.postScale(scale, scale, dw / 2f, dh / 2f);
    transform.postTranslate(getWidth() / 2f - dw / 2f, getHeight() / 2f - dh / 2f);
    setImageMatrix(transform);
  }

  void resetRotation() {
    cancelZoomTransition(false);
    stopRotation(false);
    viewRotation = 0;
    fit();
  }

  void display(Drawable d, boolean reset) {
    if (reset) cancelZoomTransition(false);
    setImageDrawable(d);
    if (reset) {
      resetRotation();
      endPreviewFade();
      clearDetail();
      fit();
    }
  }

  void upgrade(Drawable d) {
    Drawable old = getDrawable();
    if (old == d) return;
    if (old == null
        || old.getIntrinsicWidth() <= 0
        || old.getIntrinsicHeight() <= 0
        || d.getIntrinsicWidth() <= 0
        || d.getIntrinsicHeight() <= 0) {
      display(d, true);
      return;
    }
    if (zoomTransitioning) {
      setImageDrawable(d);
      endPreviewFade();
      clearDetail();
      int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
      float fit = fitScale(dw, dh);
      if (fit > 0f && getWidth() > 0 && getHeight() > 0) {
        zoomTransTargetZoom =
            Math.min(maxZoom(), Math.max(1f, Math.max(settings.zoom(), coverZoom())));
        float[] targetCenter = new float[2];
        computeTargetCenter(
            zoomTransTargetZoom, dw, dh, fit, zoomTransTapX, zoomTransTapY, targetCenter);
        zoomTransEndCx = targetCenter[0];
        zoomTransEndCy = targetCenter[1];
        applyZoomTransitionTransform(
            dw, dh, fit, zoomTransCurrentZoom, zoomTransCurrentCx, zoomTransCurrentCy);
      }
      return;
    }
    float x = (float) old.getIntrinsicWidth() / d.getIntrinsicWidth();
    float y = (float) old.getIntrinsicHeight() / d.getIntrinsicHeight();
    if (!isZoomed() && !gestures.isZooming()) {
      if (viewRotation == 0
          && Math.abs(x - y) > Math.max(x, y) * .03f
          && old instanceof BitmapDrawable preview) fadePreview(preview, d);
      else replaceDrawable(d);
      return;
    }
    stopRotation(true);
    if (!gestures.isZooming()) gestures.cancel();
    if (!transform.invert(inverseTransform)) {
      display(d, true);
      return;
    }
    float[] center = {getWidth() / 2f, getHeight() / 2f};
    inverseTransform.mapPoints(center);
    float centerX = center[0] / old.getIntrinsicWidth();
    float centerY = center[1] / old.getIntrinsicHeight();
    setImageDrawable(d);
    clearDetail();
    float scale = zoom * fitScale(d.getIntrinsicWidth(), d.getIntrinsicHeight());
    applyRotation(viewRotation, scale);
    float[] point = {centerX * d.getIntrinsicWidth(), centerY * d.getIntrinsicHeight()};
    transform.mapPoints(point);
    transform.postTranslate(getWidth() / 2f - point[0], getHeight() / 2f - point[1]);
    constrain();
  }

  private void replaceDrawable(Drawable d) {
    stopRotation(false);
    setImageDrawable(d);
    endPreviewFade();
    clearDetail();
    fit();
  }

  private void fadePreview(BitmapDrawable preview, Drawable full) {
    int duration = settings.duration(145);
    if (duration == 0 || getWidth() == 0 || getHeight() == 0) {
      replaceDrawable(full);
      return;
    }
    srcBounds.set(0, 0, preview.getIntrinsicWidth(), preview.getIntrinsicHeight());
    transform.mapRect(srcBounds);
    replaceDrawable(full);
    fadingPreview = preview.getBitmap();
    previewBounds.set(srcBounds);
    previewPaint.setAlpha(255);
    fadeDurationMs = duration;
    fadeStartNanos = System.nanoTime();
    fading = true;
    updateRefreshLock();
    invalidate();
    ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
    a.setDuration(duration);
    a.setInterpolator(null);
    a.addUpdateListener(
        v -> {
          if (fadeAnim == a && fading) stepFade(System.nanoTime());
        });
    a.addListener(
        new AnimatorListenerAdapter() {
          private boolean canceled;

          @Override
          public void onAnimationCancel(Animator animation) {
            canceled = true;
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            if (fadeAnim != a) return;
            fadeAnim = null;
            if (!canceled && fading) endPreviewFade();
          }
        });
    fadeAnim = a;
    a.start();
  }

  private void stepFade(long frameTimeNanos) {
    if (!fading) return;
    float elapsedMs = Math.max(0f, (frameTimeNanos - fadeStartNanos) * 1e-6f);
    if (elapsedMs >= fadeDurationMs) {
      endPreviewFade();
      return;
    }
    float fraction = Math.max(0f, elapsedMs / fadeDurationMs);
    int alpha = Math.round(255f * (1f - Motion.DECELERATE.getInterpolation(fraction)));
    if (alpha <= 0) {
      endPreviewFade();
      return;
    }
    previewPaint.setAlpha(alpha);
    if (refreshLock != null && refreshLockHeld) refreshLock.pulse(this, this);
    invalidate();
  }

  private void endPreviewFade() {
    if (!fading && fadingPreview == null && fadeAnim == null) return;
    fading = false;
    if (fadeAnim != null) {
      ValueAnimator a = fadeAnim;
      fadeAnim = null;
      a.removeAllListeners();
      a.cancel();
    }
    fadingPreview = null;
    updateRefreshLock();
    invalidate();
  }

  void zoomFromVisualBounds(RectF startBounds, float tapX, float tapY) {
    cancelZoomTransition(false);
    gestures.cancel();
    stopRotation(false);
    Drawable d = getDrawable();
    if (d == null
        || d.getIntrinsicWidth() <= 0
        || d.getIntrinsicHeight() <= 0
        || getWidth() <= 0
        || getHeight() <= 0
        || startBounds == null
        || startBounds.isEmpty()) {
      triggerDoubleTap(tapX, tapY);
      return;
    }
    int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
    float fit = fitScale(dw, dh);
    if (fit <= 0f) {
      triggerDoubleTap(tapX, tapY);
      return;
    }
    float targetZoom = Math.min(maxZoom(), Math.max(1f, Math.max(settings.zoom(), coverZoom())));
    int dur = settings.duration(300);
    if (dur == 0) {
      fit();
      scale(targetZoom, tapX, tapY, 0f, 0f);
      return;
    }
    float startScale = Math.max(startBounds.width() / dw, startBounds.height() / dh);
    float startZoom = Math.max(0.05f, startScale / fit);
    float[] targetCenter = new float[2];
    computeTargetCenter(targetZoom, dw, dh, fit, tapX, tapY, targetCenter);
    zoomTransStartZoom = startZoom;
    zoomTransTargetZoom = targetZoom;
    zoomTransCurrentZoom = startZoom;
    zoomTransStartCx = startBounds.centerX();
    zoomTransStartCy = startBounds.centerY();
    zoomTransCurrentCx = zoomTransStartCx;
    zoomTransCurrentCy = zoomTransStartCy;
    zoomTransEndCx = targetCenter[0];
    zoomTransEndCy = targetCenter[1];
    zoomTransTapX = tapX;
    zoomTransTapY = tapY;
    zoomTransDurationMs = dur;
    zoomTransStartNanos = System.nanoTime();
    zoomTransitioning = true;
    updateRefreshLock();
    applyZoomTransitionTransform(dw, dh, fit, startZoom, zoomTransStartCx, zoomTransStartCy);
    if (onViewportChanged != null) onViewportChanged.run();
    ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
    a.setDuration(dur);
    a.setInterpolator(null);
    a.addUpdateListener(
        v -> {
          if (zoomTransAnim == a && zoomTransitioning) stepZoomTransition(System.nanoTime());
        });
    a.addListener(
        new AnimatorListenerAdapter() {
          private boolean canceled;

          @Override
          public void onAnimationCancel(Animator animation) {
            canceled = true;
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            if (zoomTransAnim != a) return;
            zoomTransAnim = null;
            if (!canceled && zoomTransitioning) {
              finishZoomTransition();
            }
          }
        });
    zoomTransAnim = a;
    a.start();
  }

  private void computeTargetCenter(
      float targetZoom, int dw, int dh, float fit, float tapX, float tapY, float[] outCxCy) {
    float vw = getWidth(), vh = getHeight();
    float rw = dw * fit * targetZoom;
    float rh = dh * fit * targetZoom;
    float cx = tapX + (vw / 2f - tapX) * targetZoom;
    float cy = tapY + (vh / 2f - tapY) * targetZoom;
    outCxCy[0] = rw <= vw ? vw / 2f : Math.max(vw - rw / 2f, Math.min(rw / 2f, cx));
    outCxCy[1] = rh <= vh ? vh / 2f : Math.max(vh - rh / 2f, Math.min(rh / 2f, cy));
  }

  private void applyZoomTransitionTransform(
      int dw, int dh, float fit, float z, float cx, float cy) {
    float s = z * fit;
    transform.setScale(s, s);
    transform.postTranslate(cx - dw * s / 2f, cy - dh * s / 2f);
    zoom = Math.max(1f, z);
    setImageMatrix(transform);
  }

  private void finishZoomTransition() {
    Drawable d = getDrawable();
    stopZoomTransitionAnim();
    if (d != null
        && d.getIntrinsicWidth() > 0
        && d.getIntrinsicHeight() > 0
        && getWidth() > 0
        && getHeight() > 0) {
      int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
      float fit = fitScale(dw, dh);
      zoomTransCurrentZoom = zoomTransTargetZoom;
      zoomTransCurrentCx = zoomTransEndCx;
      zoomTransCurrentCy = zoomTransEndCy;
      applyZoomTransitionTransform(
          dw, dh, fit, zoomTransTargetZoom, zoomTransEndCx, zoomTransEndCy);
      constrain();
    }
    updateRefreshLock();
  }

  private void stopZoomTransitionAnim() {
    zoomTransitioning = false;
    if (zoomTransAnim != null) {
      ValueAnimator a = zoomTransAnim;
      zoomTransAnim = null;
      a.removeAllListeners();
      a.cancel();
    }
  }

  private void stepZoomTransition(long frameTimeNanos) {
    if (!zoomTransitioning) return;
    Drawable d = getDrawable();
    if (d == null
        || d.getIntrinsicWidth() <= 0
        || d.getIntrinsicHeight() <= 0
        || getWidth() <= 0
        || getHeight() <= 0) {
      stopZoomTransitionAnim();
      updateRefreshLock();
      return;
    }
    int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
    float fit = fitScale(dw, dh);
    float elapsedMs = Math.max(0f, (frameTimeNanos - zoomTransStartNanos) * 1e-6f);
    if (elapsedMs >= zoomTransDurationMs) {
      finishZoomTransition();
      return;
    }
    float fraction = Math.max(0f, elapsedMs / zoomTransDurationMs);
    float eased = Motion.EMPHASIZED.getInterpolation(fraction);
    float z =
        zoomTransStartZoom * (float) Math.pow(zoomTransTargetZoom / zoomTransStartZoom, eased);
    float cx = zoomTransStartCx + (zoomTransEndCx - zoomTransStartCx) * eased;
    float cy = zoomTransStartCy + (zoomTransEndCy - zoomTransStartCy) * eased;
    zoomTransCurrentZoom = z;
    zoomTransCurrentCx = cx;
    zoomTransCurrentCy = cy;
    applyZoomTransitionTransform(dw, dh, fit, z, cx, cy);
    if (refreshLock != null && refreshLockHeld) refreshLock.pulse(this, this);
  }

  private void cancelZoomTransition(boolean settleToValid) {
    if (!zoomTransitioning && zoomTransAnim == null) return;
    stopZoomTransitionAnim();
    updateRefreshLock();
    if (settleToValid) {
      if (zoomTransCurrentZoom <= 1.001f) fit();
      else constrain();
    }
  }

  void clearDetail() {
    if (detailTiles.isEmpty()) return;
    detailTiles.clear();
    detailPixels = 0L;
    invalidate();
  }

  RectF viewport() {
    Drawable d = getDrawable();
    if (!isZoomed() || d == null) return null;
    if (!transform.invert(inverseTransform)) return null;
    dstBounds.set(0, 0, getWidth(), getHeight());
    inverseTransform.mapRect(dstBounds);
    int w = d.getIntrinsicWidth(), h = d.getIntrinsicHeight();
    if (w <= 0 || h <= 0 || !dstBounds.intersect(0, 0, w, h)) return null;
    return new RectF(
        dstBounds.left / w, dstBounds.top / h, dstBounds.right / w, dstBounds.bottom / h);
  }

  void detail(Bitmap bitmap, RectF normalized) {
    detail(bitmap, normalized, bitmap != null && !bitmap.hasAlpha(), sourceScale(), false);
  }

  void detail(Bitmap bitmap, RectF normalized, boolean opaque) {
    detail(bitmap, normalized, opaque, sourceScale(), false);
  }

  void detail(Bitmap bitmap, RectF normalized, boolean opaque, float scale, boolean capped) {
    if (bitmap == null || bitmap.isRecycled() || normalized == null || normalized.isEmpty()) {
      clearDetail();
      return;
    }
    float safeScale = Math.max(1e-4f, scale);
    for (int i = detailTiles.size() - 1; i >= 0; i--) {
      DetailTile existing = detailTiles.get(i);
      float ratio =
          Math.max(existing.scale, safeScale) / Math.max(1e-4f, Math.min(existing.scale, safeScale));
      if (existing.bitmap.isRecycled()
          || ratio > 1.65f
          || normalized.contains(existing.bounds)) {
        detailPixels -= existing.pixels;
        detailTiles.remove(i);
      }
    }
    DetailTile tile = new DetailTile(bitmap, new RectF(normalized), opaque, safeScale, capped);
    detailTiles.add(tile);
    detailPixels += tile.pixels;
    float newCx = normalized.centerX();
    float newCy = normalized.centerY();
    while (detailTiles.size() > MAX_DETAIL_TILES
        || (detailTiles.size() > 1 && detailPixels > MAX_DETAIL_PIXELS)) {
      int evictIndex = 0;
      float maxDistSq = -1f;
      for (int i = 0; i < detailTiles.size() - 1; i++) {
        RectF b = detailTiles.get(i).bounds;
        float dx = b.centerX() - newCx;
        float dy = b.centerY() - newCy;
        float distSq = dx * dx + dy * dy;
        if (distSq > maxDistSq) {
          maxDistSq = distSq;
          evictIndex = i;
        }
      }
      DetailTile removed = detailTiles.remove(evictIndex);
      detailPixels -= removed.pixels;
    }
    invalidate();
  }

  static boolean boundsCover(
      float tL, float tT, float tR, float tB, float[][] rects, int count) {
    if (tR <= tL || tB <= tT || rects == null || count <= 0) return false;
    final float eps = 1e-4f;
    for (int i = 0; i < count; i++) {
      float[] r = rects[i];
      if (r[0] <= tL + eps && r[1] <= tT + eps && r[2] >= tR - eps && r[3] >= tB - eps) {
        return true;
      }
    }
    // Vertical strip sweep (tall images scrolled vertically).
    float remTop = tT, remBottom = tB;
    boolean progressed;
    do {
      progressed = false;
      for (int i = 0; i < count; i++) {
        float[] r = rects[i];
        if (r[0] > tL + eps || r[2] < tR - eps) continue;
        if (r[1] <= remTop + eps && r[3] > remTop + eps) {
          remTop = r[3];
          progressed = true;
        }
        if (r[3] >= remBottom - eps && r[1] < remBottom - eps) {
          remBottom = r[1];
          progressed = true;
        }
      }
    } while (progressed && remTop < remBottom - eps);
    if (remTop >= remBottom - eps) return true;

    // Horizontal strip sweep (wide panoramas scrolled horizontally).
    float remLeft = tL, remRight = tR;
    do {
      progressed = false;
      for (int i = 0; i < count; i++) {
        float[] r = rects[i];
        if (r[1] > tT + eps || r[3] < tB - eps) continue;
        if (r[0] <= remLeft + eps && r[2] > remLeft + eps) {
          remLeft = r[2];
          progressed = true;
        }
        if (r[2] >= remRight - eps && r[0] < remRight - eps) {
          remRight = r[0];
          progressed = true;
        }
      }
    } while (progressed && remLeft < remRight - eps);
    return remLeft >= remRight - eps;
  }

  boolean detailCovers(RectF area, float scale) {
    if (detailTiles.isEmpty() || area == null || area.isEmpty()) return false;
    float targetScale = Math.min(1f, Math.max(1e-4f, scale));
    int count = 0;
    for (int i = 0; i < detailTiles.size(); i++) {
      DetailTile t = detailTiles.get(i);
      if (t.bitmap.isRecycled()) continue;
      boolean sharpEnough =
          (t.bitmap.getWidth() >= t.bounds.width() * sourceWidth * targetScale * .88f
                  && t.bitmap.getHeight() >= t.bounds.height() * sourceHeight * targetScale * .88f)
              || (t.capped && t.scale >= targetScale * .92f);
      if (sharpEnough && count < scratchBounds.length) {
        float[] b = scratchBounds[count++];
        b[0] = t.bounds.left;
        b[1] = t.bounds.top;
        b[2] = t.bounds.right;
        b[3] = t.bounds.bottom;
      }
    }
    return boundsCover(area.left, area.top, area.right, area.bottom, scratchBounds, count);
  }

  @Override
  protected void onDraw(Canvas canvas) {
    Drawable d = getDrawable();
    if (detailTiles.isEmpty() || d == null || !isZoomed()) {
      super.onDraw(canvas);
      if (fadingPreview != null && !fadingPreview.isRecycled())
        canvas.drawBitmap(fadingPreview, null, previewBounds, previewPaint);
      return;
    }
    float w = d.getIntrinsicWidth(), h = d.getIntrinsicHeight();
    int tileCount = detailTiles.size();
    boolean allOpaque = true;
    for (int i = 0; i < tileCount; i++) {
      if (!detailTiles.get(i).opaque) {
        allOpaque = false;
        break;
      }
    }
    if (viewRotation != 0) {
      if (allOpaque) {
        super.onDraw(canvas);
      } else {
        int save = canvas.save();
        for (int i = 0; i < tileCount; i++) {
          DetailTile t = detailTiles.get(i);
          if (t.bitmap.isRecycled()) continue;
          srcBounds.set(
              t.bounds.left * w, t.bounds.top * h, t.bounds.right * w, t.bounds.bottom * h);
          drawBounds.set(srcBounds);
          transform.mapRect(drawBounds);
          canvas.clipOutRect(drawBounds);
        }
        super.onDraw(canvas);
        canvas.restoreToCount(save);
      }
      int rotSave = canvas.save();
      canvas.concat(transform);
      for (int i = 0; i < tileCount; i++) {
        DetailTile t = detailTiles.get(i);
        if (t.bitmap.isRecycled()) continue;
        srcBounds.set(
            t.bounds.left * w, t.bounds.top * h, t.bounds.right * w, t.bounds.bottom * h);
        canvas.drawBitmap(t.bitmap, null, srcBounds, detailPaint);
      }
      canvas.restoreToCount(rotSave);
      return;
    }
    int vw = getWidth(), vh = getHeight();
    // Fast path: if the newest opaque tile covers the entire viewport, draw it directly and skip
    // both base draw and stencil clip.
    DetailTile topTile = detailTiles.get(tileCount - 1);
    if (topTile.opaque && !topTile.bitmap.isRecycled()) {
      drawBounds.set(
          topTile.bounds.left * w,
          topTile.bounds.top * h,
          topTile.bounds.right * w,
          topTile.bounds.bottom * h);
      transform.mapRect(drawBounds);
      if (drawBounds.left <= 0f
          && drawBounds.top <= 0f
          && drawBounds.right >= vw
          && drawBounds.bottom >= vh) {
        canvas.drawBitmap(topTile.bitmap, null, drawBounds, detailPaint);
        return;
      }
    }
    if (allOpaque) {
      // Opaque detail tiles: draw directly on top to avoid stencil clipOutRect and 1px seams.
      super.onDraw(canvas);
    } else {
      int save = canvas.save();
      for (int i = 0; i < tileCount; i++) {
        DetailTile t = detailTiles.get(i);
        if (t.bitmap.isRecycled()) continue;
        drawBounds.set(
            t.bounds.left * w, t.bounds.top * h, t.bounds.right * w, t.bounds.bottom * h);
        transform.mapRect(drawBounds);
        if (drawBounds.right > 0f && drawBounds.bottom > 0f && drawBounds.left < vw && drawBounds.top < vh) {
          canvas.clipOutRect(drawBounds);
        }
      }
      super.onDraw(canvas);
      canvas.restoreToCount(save);
    }
    for (int i = 0; i < tileCount; i++) {
      DetailTile t = detailTiles.get(i);
      if (t.bitmap.isRecycled()) continue;
      drawBounds.set(
          t.bounds.left * w, t.bounds.top * h, t.bounds.right * w, t.bounds.bottom * h);
      transform.mapRect(drawBounds);
      if (drawBounds.right > 0f && drawBounds.bottom > 0f && drawBounds.left < vw && drawBounds.top < vh) {
        canvas.drawBitmap(t.bitmap, null, drawBounds, detailPaint);
      }
    }
  }

  @Override
  protected void onSizeChanged(int w, int h, int oldW, int oldH) {
    super.onSizeChanged(w, h, oldW, oldH);
    cancelZoomTransition(false);
    stopRotation(false);
    gestures.cancel();
    endPreviewFade();
    clearDetail();
    fit();
    if (onViewportChanged != null) onViewportChanged.run();
  }

  private void fit() {
    Drawable d = getDrawable();
    if (d == null || getWidth() == 0 || getHeight() == 0) return;
    if (viewRotation == 0) {
      srcBounds.set(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight());
      dstBounds.set(0, 0, getWidth(), getHeight());
      transform.setRectToRect(srcBounds, dstBounds, Matrix.ScaleToFit.CENTER);
    } else {
      if (d.getIntrinsicWidth() <= 0 || d.getIntrinsicHeight() <= 0) return;
      applyRotation(viewRotation, fitScale(d.getIntrinsicWidth(), d.getIntrinsicHeight()));
    }
    zoom = 1;
    setImageMatrix(transform);
  }

  @Override
  protected void onDetachedFromWindow() {
    cancelZoomTransition(false);
    stopRotation(true);
    gestures.cancel();
    endPreviewFade();
    updateRefreshLock();
    super.onDetachedFromWindow();
  }

  void sourceSize(int width, int height) {
    sourceWidth = width;
    sourceHeight = height;
  }

  private float fitScale(int width, int height) {
    if (viewRotation % 180 != 0) {
      int swap = width;
      width = height;
      height = swap;
    }
    return Math.min((float) getWidth() / width, (float) getHeight() / height);
  }

  @Override
  public float zoom() {
    return zoom;
  }

  @Override
  public float maxZoom() {
    float cover = coverZoom();
    if (sourceWidth <= 0 || sourceHeight <= 0 || getWidth() == 0 || getHeight() == 0) {
      return Math.max(4f, cover);
    }
    // Allow modest magnification of small files and inspect large files beyond pixel-for-pixel.
    return Math.max(Math.max(4f, cover), 1.5f / fitScale(sourceWidth, sourceHeight));
  }

  @Override
  public float coverZoom() {
    if (getWidth() <= 0 || getHeight() <= 0) return 0f;
    Drawable d = getDrawable();
    int width = d != null ? d.getIntrinsicWidth() : sourceWidth;
    int height = d != null ? d.getIntrinsicHeight() : sourceHeight;
    if (width <= 0 || height <= 0) return 0f;
    float fit = fitScale(width, height);
    if (fit <= 0f) return 0f;
    if (viewRotation % 180 != 0) {
      int swap = width;
      width = height;
      height = swap;
    }
    // At fit, one axis already fills the viewport; scale by the other axis' ratio.
    return Math.max(1f, Math.max(getWidth() / (width * fit), getHeight() / (height * fit)));
  }

  float sourceScale() {
    return zoom * fitScale(sourceWidth, sourceHeight);
  }

  @Override
  public void scale(float target, float x, float y, float dx, float dy) {
    if (getDrawable() == null) return;
    stopRotation(true);
    float next = Math.min(maxZoom(), Math.max(1, target));
    if (next == zoom && dx == 0 && dy == 0) return;
    if (next == 1f && zoom != 1f) {
      fit();
      if (onViewportChanged != null) onViewportChanged.run();
      return;
    }
    transform.postScale(next / zoom, next / zoom, x, y);
    transform.postTranslate(dx, dy);
    zoom = next;
    constrain();
  }

  @Override
  public void overscale(float factor, float pivotX, float pivotY) {
    if (factor == 1f) {
      setScaleX(1f);
      setScaleY(1f);
    } else {
      setPivotX(pivotX);
      setPivotY(pivotY);
      setScaleX(factor);
      setScaleY(factor);
    }
  }

  @Override
  public boolean pan(float dx, float dy) {
    if (getDrawable() == null) return false;
    stopRotation(true);
    imageBounds(drawBounds);
    float x = panDelta(drawBounds.left, drawBounds.right, getWidth(), dx);
    float y = panDelta(drawBounds.top, drawBounds.bottom, getHeight(), dy);
    if (Math.abs(x) < .05f && Math.abs(y) < .05f) return false;
    transform.postTranslate(x, y);
    setImageMatrix(transform);
    if (onViewportChanged != null) onViewportChanged.run();
    return true;
  }

  private static float panDelta(float start, float end, int viewport, float delta) {
    return end - start <= viewport ? 0 : Math.max(viewport - end, Math.min(-start, delta));
  }

  private void constrain() {
    Drawable d = getDrawable();
    if (d == null) return;
    RectF r = drawBounds;
    r.set(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight());
    transform.mapRect(r);
    float x =
        r.width() <= getWidth()
            ? getWidth() / 2f - r.centerX()
            : Math.min(0, -r.left) + Math.max(0, getWidth() - r.right);
    float y =
        r.height() <= getHeight()
            ? getHeight() / 2f - r.centerY()
            : Math.min(0, -r.top) + Math.max(0, getHeight() - r.bottom);
    transform.postTranslate(x, y);
    setImageMatrix(transform);
    if (onViewportChanged != null) onViewportChanged.run();
  }
}
