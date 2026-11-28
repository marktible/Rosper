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

    void pan(float dx, float dy);
  }

  private final GallerySettings settings;
  private final Viewport viewport;
  private final ScaleGestureDetector pinch;
  private final GestureDetector gestures;
  private ValueAnimator animation;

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
                if (isZoomed() && !pinch.isInProgress()) viewport.pan(-dx, -dy);
                return true;
              }
            });
  }

  boolean isZoomed() {
    return viewport.zoom() > 1.001f;
  }

  boolean touch(MotionEvent e) {
    int action = e.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) cancel();
    pinch.onTouchEvent(e);
    gestures.onTouchEvent(e);
    return true;
  }

  void cancel() {
    if (animation == null) return;
    animation.cancel();
    animation = null;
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
