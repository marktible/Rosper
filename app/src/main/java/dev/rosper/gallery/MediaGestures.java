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

    void scale(float zoom, float x, float y);

    boolean pan(float dx, float dy);
  }

  private final GallerySettings settings;
  private final Viewport viewport;
  private final ScaleGestureDetector pinch;
  private final GestureDetector gestures;
  private ValueAnimator animation, fling;
  private boolean pinchGesture;

  MediaGestures(MainActivity activity, View view, Viewport viewport) {
    settings = activity.settings;
    this.viewport = viewport;
    pinch =
        new ScaleGestureDetector(
            activity,
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
              @Override
              public boolean onScale(ScaleGestureDetector d) {
                viewport.scale(viewport.zoom() * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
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
                animateZoom(isZoomed() ? 1f : settings.zoom(), e.getX(), e.getY());
                return true;
              }

              @Override
              public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (isZoomed() && !pinch.isInProgress()) {
                  float gain = panGain();
                  viewport.pan(-dx * gain, -dy * gain);
                }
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

  private float panGain() {
    return 1.3f + Math.min(.4f, (viewport.zoom() - 1f) * .18f);
  }

  private void fling(float vx, float vy) {
    int duration = settings.duration(300);
    if (duration == 0) return;
    float gain = panGain() * duration / 3000f;
    float[] last = {0f};
    fling = ValueAnimator.ofFloat(0f, 1f);
    fling.setDuration(duration);
    fling.setInterpolator(t -> 1f - (1f - t) * (1f - t) * (1f - t));
    fling.addUpdateListener(
        frame -> {
          float progress = (float) frame.getAnimatedValue();
          float step = (progress - last[0]) * gain;
          last[0] = progress;
          if (step > 0 && !viewport.pan(vx * step, vy * step)) frame.cancel();
        });
    fling.start();
  }

  private void animateZoom(float target, float x, float y) {
    cancel();
    int duration = settings.duration(260);
    if (duration == 0) {
      viewport.scale(target, x, y);
      return;
    }
    animation = ValueAnimator.ofFloat(viewport.zoom(), target);
    animation.setDuration(duration);
    animation.setInterpolator(new FastOutSlowInInterpolator());
    animation.addUpdateListener(a -> viewport.scale((float) a.getAnimatedValue(), x, y));
    animation.start();
  }
}
