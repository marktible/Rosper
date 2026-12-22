package dev.rosper.gallery;

import android.annotation.SuppressLint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.ui.PlayerView;
import java.util.function.Consumer;

/** Transforms the video surface while the playback controls stay at their original size. */
@androidx.annotation.OptIn(markerClass = UnstableApi.class)
@SuppressLint("ViewConstructor")
final class ZoomVideo extends View implements MediaGestures.Viewport {
  private final MediaGestures gestures;
  private final View surface;
  private final ViewGroup content;
  private final View.OnLayoutChangeListener layoutListener =
      (v, l, t, r, b, ol, ot, or, ob) -> apply();
  private float zoom = 1f, offsetX, offsetY;

  ZoomVideo(MainActivity a, PlayerView playerView, Runnable tap) {
    super(a);
    DisplayRefresh.requestHighFrameRate(this);
    playerView.setClipChildren(false);
    playerView.setClipToPadding(false);
    content = playerView.findViewById(androidx.media3.ui.R.id.exo_content_frame);
    DisplayRefresh.requestHighFrameRate(content);
    content.setClipChildren(false);
    content.setClipToPadding(false);
    surface = playerView.getVideoSurfaceView();
    DisplayRefresh.requestHighFrameRate(surface);
    surface.setPivotX(0);
    surface.setPivotY(0);
    surface.addOnLayoutChangeListener(layoutListener);
    gestures = new MediaGestures(a, this, this);
    setContentDescription("Video");
    setOnClickListener(v -> tap.run());
    playerView.getOverlayFrameLayout().addView(this, -1, -1);
  }

  void setOnMotionChanged(Consumer<Boolean> listener) {
    gestures.onMotionChanged = listener;
  }

  boolean isMoving() {
    return gestures.isMoving();
  }

  boolean isZoomed() {
    return gestures.isZoomed();
  }

  boolean isZoomingOutToBase() {
    return gestures.isZoomingOutToBase();
  }

  void stopMotion() {
    gestures.cancel();
  }

  void seedFirstTap(long upTimeMs, float x, float y) {
    gestures.seedFirstTap(upTimeMs, x, y);
  }

  void triggerDoubleTap(float x, float y) {
    gestures.triggerDoubleTap(x, y);
  }

  @Override
  public float zoom() {
    return zoom;
  }

  @Override
  public float maxZoom() {
    return 8f;
  }

  @Override
  public float coverZoom() {
    int vw = getWidth(), vh = getHeight();
    int sw = surface.getWidth(), sh = surface.getHeight();
    if (vw <= 0 || vh <= 0 || sw <= 0 || sh <= 0) return 0f;
    return Math.max(1f, Math.max((float) vw / sw, (float) vh / sh));
  }

  @Override
  public void scale(float target, float x, float y, float dx, float dy) {
    if (surface.getWidth() == 0 || surface.getHeight() == 0) return;
    float next = Math.max(1f, Math.min(maxZoom(), target));
    if (next == zoom && dx == 0f && dy == 0f) return;
    float ratio = next / zoom;
    float px = x - content.getLeft() - surface.getLeft();
    float py = y - content.getTop() - surface.getTop();
    offsetX = px - (px - offsetX) * ratio + dx;
    offsetY = py - (py - offsetY) * ratio + dy;
    zoom = next;
    apply();
  }

  @Override
  public void overscale(float factor, float pivotX, float pivotY) {
    if (factor == 1f) {
      content.setScaleX(1f);
      content.setScaleY(1f);
    } else {
      content.setPivotX(pivotX - content.getLeft());
      content.setPivotY(pivotY - content.getTop());
      content.setScaleX(factor);
      content.setScaleY(factor);
    }
  }

  @Override
  protected void onSizeChanged(int w, int h, int oldW, int oldH) {
    super.onSizeChanged(w, h, oldW, oldH);
    if (oldW > 0 && oldH > 0 && (w != oldW || h != oldH)) {
      gestures.cancel();
      zoom = 1f;
      offsetX = 0f;
      offsetY = 0f;
      apply();
    }
  }

  @Override
  public boolean pan(float dx, float dy) {
    float x = offsetX, y = offsetY;
    offsetX += dx;
    offsetY += dy;
    apply();
    return Math.abs(x - offsetX) >= .05f || Math.abs(y - offsetY) >= .05f;
  }

  private void apply() {
    if (getWidth() == 0 || getHeight() == 0) return;
    offsetX =
        constrain(
            offsetX, content.getLeft() + surface.getLeft(), surface.getWidth() * zoom, getWidth());
    offsetY =
        constrain(
            offsetY, content.getTop() + surface.getTop(), surface.getHeight() * zoom, getHeight());
    if (surface.getScaleX() != zoom) surface.setScaleX(zoom);
    if (surface.getScaleY() != zoom) surface.setScaleY(zoom);
    if (surface.getTranslationX() != offsetX) surface.setTranslationX(offsetX);
    if (surface.getTranslationY() != offsetY) surface.setTranslationY(offsetY);
  }

  private static float constrain(float offset, int origin, float size, int viewport) {
    if (size <= viewport) return (viewport - size) / 2f - origin;
    return Math.max(viewport - size - origin, Math.min(-origin, offset));
  }

  @SuppressLint("ClickableViewAccessibility")
  @Override
  public boolean onTouchEvent(MotionEvent e) {
    return gestures.touch(e);
  }

  @Override
  public boolean performClick() {
    return super.performClick();
  }

  @Override
  protected void onDetachedFromWindow() {
    gestures.cancel();
    surface.removeOnLayoutChangeListener(layoutListener);
    super.onDetachedFromWindow();
  }
}
