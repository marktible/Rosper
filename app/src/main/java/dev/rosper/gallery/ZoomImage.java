package dev.rosper.gallery;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.graphics.*;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.view.*;
import android.view.animation.AnimationUtils;

@SuppressLint("ViewConstructor")
final class ZoomImage extends androidx.appcompat.widget.AppCompatImageView
    implements MediaGestures.Viewport {
  private final Matrix transform = new Matrix();
  private final Matrix inverseTransform = new Matrix();
  private final RectF drawBounds = new RectF();
  private final RectF srcBounds = new RectF();
  private final RectF dstBounds = new RectF();
  private Bitmap detail;
  private RectF detailBounds;
  private boolean detailOpaque;
  private final Paint detailPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  Runnable onViewportChanged;
  private float zoom = 1;
  private int viewRotation;
  private ValueAnimator rotator;
  private int sourceWidth, sourceHeight;
  private final MediaGestures gestures;
  private final GallerySettings settings;
  private final Paint previewPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final RectF previewBounds = new RectF();
  private Bitmap fadingPreview;
  private boolean fading;
  private long fadeStartMs;
  private int fadeDurationMs;
  private final Runnable fadeTick = this::stepFade;

  ZoomImage(MainActivity c) {
    super(c);
    settings = c.settings;
    setScaleType(ScaleType.MATRIX);
    setContentDescription("Photo");
    gestures = new MediaGestures(c, this, this);
  }

  @SuppressLint("ClickableViewAccessibility")
  @Override
  public boolean onTouchEvent(MotionEvent e) {
    if (e.getActionMasked() == MotionEvent.ACTION_DOWN) endPreviewFade();
    return gestures.touch(e);
  }

  @Override
  public boolean performClick() {
    return super.performClick();
  }

  boolean isZoomed() {
    return gestures.isZoomed();
  }

  void stopMotion() {
    gestures.cancel();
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
        });
    animator.addListener(
        new android.animation.AnimatorListenerAdapter() {
          @Override
          public void onAnimationEnd(android.animation.Animator animation) {
            if (rotator != animator) return;
            rotator = null;
            fit();
            if (onViewportChanged != null) onViewportChanged.run();
          }
        });
    rotator = animator;
    animator.start();
  }

  private void stopRotation(boolean settle) {
    if (rotator == null) return;
    ValueAnimator animator = rotator;
    rotator = null;
    animator.removeAllListeners();
    animator.cancel();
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
    stopRotation(false);
    viewRotation = 0;
    fit();
  }

  void display(Drawable d, boolean reset) {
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
    float x = (float) old.getIntrinsicWidth() / d.getIntrinsicWidth();
    float y = (float) old.getIntrinsicHeight() / d.getIntrinsicHeight();
    if (!isZoomed()) {
      if (viewRotation == 0
          && Math.abs(x - y) > Math.max(x, y) * .03f
          && old instanceof BitmapDrawable preview) fadePreview(preview, d);
      else replaceDrawable(d);
      return;
    }
    stopRotation(true);
    gestures.cancel();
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
    fadeStartMs = AnimationUtils.currentAnimationTimeMillis();
    fading = true;
    invalidate();
    postOnAnimation(fadeTick);
  }

  private void stepFade() {
    if (!fading) return;
    long elapsed = AnimationUtils.currentAnimationTimeMillis() - fadeStartMs;
    if (elapsed >= fadeDurationMs) {
      endPreviewFade();
      return;
    }
    float fraction = Math.max(0f, (float) elapsed / fadeDurationMs);
    int alpha = Math.round(255f * (1f - Motion.DECELERATE.getInterpolation(fraction)));
    if (alpha <= 0) {
      endPreviewFade();
      return;
    }
    previewPaint.setAlpha(alpha);
    invalidate();
    postOnAnimation(fadeTick);
  }

  private void endPreviewFade() {
    if (!fading && fadingPreview == null) return;
    fading = false;
    removeCallbacks(fadeTick);
    fadingPreview = null;
    invalidate();
  }

  void clearDetail() {
    if (detail == null && detailBounds == null) return;
    detail = null;
    detailBounds = null;
    detailOpaque = false;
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
    detail(bitmap, normalized, bitmap != null && !bitmap.hasAlpha());
  }

  void detail(Bitmap bitmap, RectF normalized, boolean opaque) {
    detail = bitmap;
    detailBounds = normalized;
    detailOpaque = opaque;
    invalidate();
  }

  boolean detailCovers(RectF area, float scale) {
    return detail != null
        && detailBounds.contains(area)
        && detail.getWidth() >= detailBounds.width() * sourceWidth * scale * .92f
        && detail.getHeight() >= detailBounds.height() * sourceHeight * scale * .92f;
  }

  @Override
  protected void onDraw(Canvas canvas) {
    Drawable d = getDrawable();
    if (detail == null || d == null || !isZoomed()) {
      super.onDraw(canvas);
      if (fadingPreview != null && !fadingPreview.isRecycled())
        canvas.drawBitmap(fadingPreview, null, previewBounds, previewPaint);
      return;
    }
    float w = d.getIntrinsicWidth(), h = d.getIntrinsicHeight();
    if (viewRotation != 0) {
      srcBounds.set(
          detailBounds.left * w,
          detailBounds.top * h,
          detailBounds.right * w,
          detailBounds.bottom * h);
      if (detailOpaque) {
        super.onDraw(canvas);
        int save = canvas.save();
        canvas.concat(transform);
        canvas.drawBitmap(detail, null, srcBounds, detailPaint);
        canvas.restoreToCount(save);
      } else {
        int save = canvas.save();
        drawBounds.set(srcBounds);
        transform.mapRect(drawBounds);
        canvas.clipOutRect(drawBounds);
        super.onDraw(canvas);
        canvas.restoreToCount(save);
        int rotSave = canvas.save();
        canvas.concat(transform);
        canvas.drawBitmap(detail, null, srcBounds, detailPaint);
        canvas.restoreToCount(rotSave);
      }
      return;
    }
    RectF r = drawBounds;
    r.set(
        detailBounds.left * w,
        detailBounds.top * h,
        detailBounds.right * w,
        detailBounds.bottom * h);
    transform.mapRect(r);
    // When the detail tile covers the entire viewport, clipOutRect would clip 100% of the base
    // drawable anyway; skip base draw and stencil clip completely.
    if (r.left <= 0f && r.top <= 0f && r.right >= getWidth() && r.bottom >= getHeight()) {
      canvas.drawBitmap(detail, null, r, detailPaint);
      return;
    }
    if (detailOpaque) {
      // Opaque detail tile: draw directly on top to avoid stencil clipOutRect and 1px seams.
      super.onDraw(canvas);
      canvas.drawBitmap(detail, null, r, detailPaint);
      return;
    }
    int save = canvas.save();
    canvas.clipOutRect(r);
    super.onDraw(canvas);
    canvas.restoreToCount(save);
    canvas.drawBitmap(detail, null, r, detailPaint);
  }

  @Override
  protected void onSizeChanged(int w, int h, int oldW, int oldH) {
    super.onSizeChanged(w, h, oldW, oldH);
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
    stopRotation(true);
    gestures.cancel();
    endPreviewFade();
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
    if (sourceWidth <= 0 || sourceHeight <= 0 || getWidth() == 0 || getHeight() == 0) return 4f;
    // Allow modest magnification of small files and inspect large files beyond pixel-for-pixel.
    return Math.max(4f, 1.5f / fitScale(sourceWidth, sourceHeight));
  }

  @Override
  public float coverZoom() {
    Drawable d = getDrawable();
    if (d == null || getWidth() <= 0 || getHeight() <= 0) return 0f;
    int width = d.getIntrinsicWidth(), height = d.getIntrinsicHeight();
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
