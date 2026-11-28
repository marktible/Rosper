package dev.rosper.gallery;

import android.animation.ValueAnimator;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import androidx.interpolator.view.animation.FastOutSlowInInterpolator;

final class MediaGestures {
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

  private final GallerySettings settings;
  private final Viewport viewport;
  private final ScaleGestureDetector pinch;
  private final GestureDetector gestures;
  private ValueAnimator animation, fling;
  private boolean pinchGesture;
  private float focusX, focusY;

  MediaGestures(MainActivity activity, View view, Viewport viewport) {
    settings = activity.settings;
    this.viewport = viewport;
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
    if (animation != null) {
      animation.cancel();
      animation = null;
    }
    if (fling != null) {
      fling.cancel();
      fling = null;
    }
  }

  private void fling(float vx, float vy) {
    int duration = settings.duration(460);
    if (duration == 0) return;
    float travel = duration / 3000f;
    float[] last = {0f};
    fling = ValueAnimator.ofFloat(0f, 1f);
    fling.setDuration(duration);
    fling.setInterpolator(t -> 1f - (1f - t) * (1f - t) * (1f - t));
    fling.addUpdateListener(
        frame -> {
          float progress = (float) frame.getAnimatedValue();
          float step = (progress - last[0]) * travel;
          last[0] = progress;
          if (step > 0 && !viewport.pan(vx * step, vy * step)) frame.cancel();
        });
    fling.start();
  }

  private void animateZoom(float target, float x, float y) {
    cancel();
    target = Math.min(target, viewport.maxZoom());
    int duration = settings.duration(260);
    if (duration == 0) {
      viewport.scale(target, x, y, 0f, 0f);
      return;
    }
    animation = ValueAnimator.ofFloat(viewport.zoom(), target);
    animation.setDuration(duration);
    animation.setInterpolator(new FastOutSlowInInterpolator());
    animation.addUpdateListener(a -> viewport.scale((float) a.getAnimatedValue(), x, y, 0f, 0f));
    animation.start();
  }
}
