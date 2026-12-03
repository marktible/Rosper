package dev.rosper.gallery;

import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.animation.AnimationUtils;
import android.view.animation.Interpolator;
import android.widget.OverScroller;
import androidx.interpolator.view.animation.FastOutSlowInInterpolator;

final class MediaGestures {
  private static final Interpolator ZOOM_INTERPOLATOR = new FastOutSlowInInterpolator();

  interface Viewport {
    float zoom();

    float maxZoom();

    /** Zoom that fills the viewport, or 0 when the media does not need to grow. */
    default float coverZoom() {
      return 0f;
    }

    void scale(float zoom, float x, float y, float dx, float dy);

    boolean pan(float dx, float dy);
  }

  private final View view;
  private final GallerySettings settings;
  private final Viewport viewport;
  private final ScaleGestureDetector pinch;
  private final GestureDetector gestures;
  private final OverScroller scroller;
  private final Runnable flingTick = this::stepFling;
  private final Runnable zoomTick = this::stepZoom;
  private boolean pinchGesture, flinging, zooming;
  private int lastFlingX, lastFlingY, zoomDurationMs;
  private long zoomStartMs;
  private float focusX, focusY;
  private float zoomStart, zoomTarget, zoomRatio, zoomFocusX, zoomFocusY;

  MediaGestures(MainActivity activity, View view, Viewport viewport) {
    this.view = view;
    settings = activity.settings;
    this.viewport = viewport;
    scroller = new OverScroller(activity);
    pinch =
        new ScaleGestureDetector(
            activity,
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
              @Override
              public boolean onScaleBegin(ScaleGestureDetector d) {
                focusX = d.getFocusX();
                focusY = d.getFocusY();
                return true;
              }

              @Override
              public boolean onScale(ScaleGestureDetector d) {
                float x = d.getFocusX(), y = d.getFocusY();
                viewport.scale(
                    viewport.zoom() * d.getScaleFactor(), focusX, focusY, x - focusX, y - focusY);
                focusX = x;
                focusY = y;
                return true;
              }
            });
    pinch.setQuickScaleEnabled(false);
    gestures =
        new GestureDetector(
            activity,
            new GestureDetector.SimpleOnGestureListener() {
              @Override
              public boolean onDown(MotionEvent e) {
                return true;
              }

              @Override
              public boolean onSingleTapConfirmed(MotionEvent e) {
                return view.performClick();
              }

              @Override
              public boolean onDoubleTap(MotionEvent e) {
                float target = 1f;
                if (!isZoomed()) {
                  // Double tap should always fill the screen. A fixed 2.5x leaves
                  // letterboxing on panoramas and unusually shaped photos.
                  target = Math.max(settings.zoom(), viewport.coverZoom());
                }
                animateZoom(target, e.getX(), e.getY());
                return true;
              }

              @Override
              public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (isZoomed() && !pinch.isInProgress()) viewport.pan(-dx, -dy);
                return true;
              }

              @Override
              public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (!isZoomed() || pinchGesture) return false;
                fling(vx, vy);
                return true;
              }
            });
  }

  boolean isZoomed() {
    return viewport.zoom() > 1.001f;
  }

  boolean touch(MotionEvent e) {
    int action = e.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
      cancel();
      pinchGesture = action == MotionEvent.ACTION_POINTER_DOWN;
    }
    pinch.onTouchEvent(e);
    gestures.onTouchEvent(e);
    return true;
  }

  void cancel() {
    if (zooming) {
      zooming = false;
      view.removeCallbacks(zoomTick);
    }
    if (flinging) {
      flinging = false;
      scroller.forceFinished(true);
      view.removeCallbacks(flingTick);
    }
  }

  private void fling(float vx, float vy) {
    if (settings.duration(1) == 0) return;
    cancel();
    scroller.forceFinished(true);
    lastFlingX = 0;
    lastFlingY = 0;
    scroller.fling(
        0,
        0,
        Math.round(vx),
        Math.round(vy),
        Integer.MIN_VALUE,
        Integer.MAX_VALUE,
        Integer.MIN_VALUE,
        Integer.MAX_VALUE);
    flinging = true;
    view.postOnAnimation(flingTick);
  }

  private void stepFling() {
    if (!flinging) return;
    if (!scroller.computeScrollOffset()) {
      flinging = false;
      return;
    }
    int x = scroller.getCurrX(), y = scroller.getCurrY();
    int dx = x - lastFlingX, dy = y - lastFlingY;
    lastFlingX = x;
    lastFlingY = y;
    if ((dx != 0 || dy != 0) && !viewport.pan(dx, dy)) {
      scroller.forceFinished(true);
      flinging = false;
      return;
    }
    if (scroller.isFinished()) flinging = false;
    else view.postOnAnimation(flingTick);
  }

  private void animateZoom(float target, float x, float y) {
    cancel();
    target = Math.max(1f, Math.min(target, viewport.maxZoom()));
    float current = viewport.zoom();
    if (Math.abs(target - current) < .0005f) return;
    int duration = settings.duration(260);
    if (duration == 0) {
      viewport.scale(target, x, y, 0f, 0f);
      return;
    }
    zoomStart = current;
    zoomTarget = target;
    zoomRatio = target / current;
    zoomFocusX = x;
    zoomFocusY = y;
    zoomDurationMs = duration;
    zoomStartMs = AnimationUtils.currentAnimationTimeMillis();
    zooming = true;
    view.postOnAnimation(zoomTick);
  }

  private void stepZoom() {
    if (!zooming) return;
    long elapsed = AnimationUtils.currentAnimationTimeMillis() - zoomStartMs;
    if (elapsed >= zoomDurationMs) {
      zooming = false;
      viewport.scale(zoomTarget, zoomFocusX, zoomFocusY, 0f, 0f);
      return;
    }
    float fraction = Math.max(0f, (float) elapsed / zoomDurationMs);
    float eased = ZOOM_INTERPOLATOR.getInterpolation(fraction);
    // Interpolate logarithmically so magnification rate feels uniform across 1x..4x+.
    float next = zoomStart * (float) Math.pow(zoomRatio, eased);
    viewport.scale(next, zoomFocusX, zoomFocusY, 0f, 0f);
    view.postOnAnimation(zoomTick);
  }
}
