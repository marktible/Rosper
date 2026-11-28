package dev.rosper.gallery;

import android.animation.ValueAnimator;
import android.graphics.*;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.view.*;

final class ZoomImage extends androidx.appcompat.widget.AppCompatImageView
    implements MediaGestures.Viewport {
  private final Matrix transform = new Matrix();
  private final RectF drawBounds = new RectF();
  private Bitmap detail;
  private RectF detailBounds;
  private final Paint detailPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  Runnable onViewportChanged;
  private float zoom = 1;
  private int sourceWidth, sourceHeight;
  private final MediaGestures gestures;
  private final GallerySettings settings;
  private final Paint previewPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final RectF previewBounds = new RectF();
  private ValueAnimator previewFade;
  private Bitmap fadingPreview;

  ZoomImage(MainActivity c) {
    super(c);
    settings = c.settings;
    setScaleType(ScaleType.MATRIX);
    setContentDescription("Photo");
    gestures = new MediaGestures(c, this, this);
  }

  @Override
  public boolean onTouchEvent(MotionEvent e) {
    if (e.getActionMasked() == MotionEvent.ACTION_DOWN && previewFade != null) previewFade.end();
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
  }

  void imageBounds(RectF bounds) {
    Drawable photo = getDrawable();
    bounds.set(0, 0, photo.getIntrinsicWidth(), photo.getIntrinsicHeight());
    transform.mapRect(bounds);
  }

  void display(Drawable d, boolean reset) {
    setImageDrawable(d);
    if (reset) {
      if (previewFade != null) previewFade.end();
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
      if (Math.abs(x - y) > Math.max(x, y) * .03f && old instanceof BitmapDrawable preview)
        fadePreview(preview, d);
      else display(d, true);
      return;
    }
    imageBounds(drawBounds);
    float centerX = (getWidth() / 2f - drawBounds.left) / drawBounds.width();
    float centerY = (getHeight() / 2f - drawBounds.top) / drawBounds.height();
    setImageDrawable(d);
    clearDetail();
    float scale = zoom * fitScale(d.getIntrinsicWidth(), d.getIntrinsicHeight());
    transform.setScale(scale, scale);
    transform.postTranslate(
        getWidth() / 2f - centerX * d.getIntrinsicWidth() * scale,
        getHeight() / 2f - centerY * d.getIntrinsicHeight() * scale);
    constrain();
  }

  private void fadePreview(BitmapDrawable preview, Drawable full) {
    int duration = settings.duration(145);
    if (duration == 0 || getWidth() == 0 || getHeight() == 0) {
      display(full, true);
      return;
    }
    RectF previous = new RectF(0, 0, preview.getIntrinsicWidth(), preview.getIntrinsicHeight());
    transform.mapRect(previous);
    display(full, true);
    fadingPreview = preview.getBitmap();
    previewBounds.set(previous);
    previewPaint.setAlpha(255);
    previewFade = ValueAnimator.ofInt(255, 0);
    previewFade.setDuration(duration);
    previewFade.addUpdateListener(
        animation -> {
          previewPaint.setAlpha((int) animation.getAnimatedValue());
          if (previewPaint.getAlpha() == 0) {
            fadingPreview = null;
            previewFade = null;
          }
          invalidate();
        });
    previewFade.start();
  }

  void clearDetail() {
    detail = null;
    detailBounds = null;
    invalidate();
  }

  RectF viewport() {
    if (!isZoomed() || getDrawable() == null) return null;
    Matrix inverse = new Matrix();
    if (!transform.invert(inverse)) return null;
    RectF area = new RectF(0, 0, getWidth(), getHeight());
    inverse.mapRect(area);
    int w = getDrawable().getIntrinsicWidth(), h = getDrawable().getIntrinsicHeight();
    if (!area.intersect(0, 0, w, h)) return null;
    return new RectF(area.left / w, area.top / h, area.right / w, area.bottom / h);
  }

  void detail(Bitmap bitmap, RectF normalized) {
    detail = bitmap;
    detailBounds = normalized;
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
    if (detail == null || getDrawable() == null || !isZoomed()) {
      super.onDraw(canvas);
      if (fadingPreview != null)
        canvas.drawBitmap(fadingPreview, null, previewBounds, previewPaint);
      return;
    }
    float w = getDrawable().getIntrinsicWidth(), h = getDrawable().getIntrinsicHeight();
    RectF r = drawBounds;
    r.set(
        detailBounds.left * w,
        detailBounds.top * h,
        detailBounds.right * w,
        detailBounds.bottom * h);
    transform.mapRect(r);
    int save = canvas.save();
    canvas.clipOutRect(r);
    super.onDraw(canvas);
    canvas.restoreToCount(save);
    canvas.drawBitmap(detail, null, r, detailPaint);
  }

  @Override
  protected void onSizeChanged(int w, int h, int oldW, int oldH) {
    super.onSizeChanged(w, h, oldW, oldH);
    gestures.cancel();
    if (previewFade != null) previewFade.end();
    fit();
  }

  private void fit() {
    Drawable d = getDrawable();
    if (d == null || getWidth() == 0 || getHeight() == 0) return;
    transform.setRectToRect(
        new RectF(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight()),
        new RectF(0, 0, getWidth(), getHeight()),
        Matrix.ScaleToFit.CENTER);
    zoom = 1;
    setImageMatrix(transform);
  }

  @Override
  protected void onDetachedFromWindow() {
    gestures.cancel();
    if (previewFade != null) previewFade.end();
    super.onDetachedFromWindow();
  }

  void sourceSize(int width, int height) {
    sourceWidth = width;
    sourceHeight = height;
  }

  private float fitScale(int width, int height) {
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
    // At fit, one axis already fills the viewport; scale by the other axis' ratio.
    return Math.max(1f, Math.max(getWidth() / (width * fit), getHeight() / (height * fit)));
  }

  float sourceScale() {
    return zoom * fitScale(sourceWidth, sourceHeight);
  }

  @Override
  public void scale(float target, float x, float y, float dx, float dy) {
    if (getDrawable() == null) return;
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
  public boolean pan(float dx, float dy) {
    if (getDrawable() == null) return false;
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
