package dev.rosper.gallery;

import android.graphics.*;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.*;

final class ZoomImage extends androidx.appcompat.widget.AppCompatImageView {
  private final Matrix transform = new Matrix();
  private final RectF drawBounds = new RectF();
  private Bitmap detail;
  private RectF detailBounds;
  private final Paint detailPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  Runnable onViewportChanged;
  private float zoom = 1;
  private final MediaGestures gestures;

  ZoomImage(MainActivity c) {
    super(c);
    setScaleType(ScaleType.MATRIX);
    setContentDescription("Photo");
    gestures =
        new MediaGestures(
            c,
            this,
            new MediaGestures.Viewport() {
              @Override
              public float zoom() {
                return zoom;
              }

              @Override
              public void scale(float zoom, float x, float y) {
                if (getDrawable() != null) ZoomImage.this.scale(zoom, x, y);
              }

              @Override
              public void pan(float dx, float dy) {
                transform.postTranslate(dx, dy);
                constrain();
              }
            });
  }

  @Override
  public boolean onTouchEvent(MotionEvent e) {
    return gestures.touch(e);
  }

  @Override
  public boolean performClick() {
    return super.performClick();
  }

  boolean isZoomed() {
    return gestures.isZoomed();
  }

  void display(Drawable d, boolean reset) {
    setImageDrawable(d);
    if (reset) {
      clearDetail();
      fit();
    }
  }

  void upgrade(Drawable d) {
    Drawable old = getDrawable();
    if (!isZoomed() || old == null) {
      display(d, true);
      return;
    }
    Matrix previous = new Matrix(transform);
    float x = (float) old.getIntrinsicWidth() / d.getIntrinsicWidth(),
        y = (float) old.getIntrinsicHeight() / d.getIntrinsicHeight();
    if (Math.abs(x - y) > Math.max(x, y) * .03f) {
      display(d, true);
      return;
    }
    setImageDrawable(d);
    clearDetail();
    previous.preScale(x, y);
    transform.set(previous);
    constrain();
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

  @Override
  protected void onDraw(Canvas canvas) {
    if (detail == null || getDrawable() == null || !isZoomed()) {
      super.onDraw(canvas);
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
    super.onDetachedFromWindow();
  }

  private void scale(float target, float x, float y) {
    float next = Math.min(8, Math.max(1, target));
    transform.postScale(next / zoom, next / zoom, x, y);
    zoom = next;
    constrain();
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
