package dev.rosper.gallery;

import android.animation.*;
import android.graphics.*;
import android.view.*;
import android.widget.ImageView;
import androidx.core.view.OneShotPreDrawListener;
import java.util.function.Consumer;

/** Owns the only visible copy of the photo for the duration of the grid/viewer handoff. */
final class TileTransition extends View {
  private final ViewGroup root;
  private final View viewer, media;
  private final ImageView tile;
  private boolean towardViewer;
  private final int duration;
  private final Consumer<Boolean> complete;
  private final Bitmap bitmap;
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
  private final Path clip = new Path();
  private final RectF start = new RectF(),
      end = new RectF(),
      bounds = new RectF(),
      frame = new RectF();
  private final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
  private OneShotPreDrawListener pending;
  private boolean finished;
  private float progress;
  private final int radius;

  TileTransition(
      View viewer,
      View media,
      ImageView tile,
      Bitmap bitmap,
      boolean opening,
      int duration,
      Consumer<Boolean> complete) {
    super(viewer.getContext());
    this.viewer = viewer;
    this.media = media;
    this.tile = tile;
    this.bitmap = bitmap;
    this.towardViewer = opening;
    this.duration = duration;
    this.complete = complete;
    root = (ViewGroup) viewer.getParent();
    radius = Ui.dp(getContext(), 9);
  }

  void start() {
    // Keep the gallery as the backdrop until the moving image reaches its destination.
    viewer.setAlpha(0);
    viewer.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    // Hide both endpoints before the next traversal, even if decoding finishes immediately.
    media.setVisibility(INVISIBLE);
    tile.setVisibility(INVISIBLE);
    pending =
        OneShotPreDrawListener.add(
            root,
            () -> {
              pending = null;
              if (!tile.isAttachedToWindow() || tile.getWidth() == 0 || media.getHeight() == 0) {
                finish();
                return;
              }
              int[] origin = new int[2], point = new int[2];
              root.getLocationInWindow(origin);
              tile.getLocationInWindow(point);
              start.set(
                  point[0] - origin[0],
                  point[1] - origin[1],
                  point[0] - origin[0] + tile.getWidth(),
                  point[1] - origin[1] + tile.getHeight());
              media.getLocationInWindow(point);
              float x = point[0] - origin[0], y = point[1] - origin[1];
              float scale =
                  Math.min(
                      (float) media.getWidth() / bitmap.getWidth(),
                      (float) media.getHeight() / bitmap.getHeight());
              float w = bitmap.getWidth() * scale, h = bitmap.getHeight() * scale;
              end.set(
                  x + (media.getWidth() - w) / 2,
                  y + (media.getHeight() - h) / 2,
                  x + (media.getWidth() + w) / 2,
                  y + (media.getHeight() + h) / 2);
              layout(0, 0, root.getWidth(), root.getHeight());
              root.getOverlay().add(this);
              update(towardViewer ? 0 : 1);
              animator.setDuration(duration);
              animator.setInterpolator(
                  new androidx.interpolator.view.animation.FastOutSlowInInterpolator());
              animator.addUpdateListener(anim -> update((float) anim.getAnimatedValue()));
              animator.addListener(
                  new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                      finish();
                    }
                  });
              if (towardViewer) animator.start();
              else animator.reverse();
            });
  }

  private void update(float t) {
    progress = t;
    bounds.set(
        start.left + (end.left - start.left) * t,
        start.top + (end.top - start.top) * t,
        start.right + (end.right - start.right) * t,
        start.bottom + (end.bottom - start.bottom) * t);
    invalidate();
  }

  @Override
  protected void onDraw(Canvas canvas) {
    float scale =
        Math.max(bounds.width() / bitmap.getWidth(), bounds.height() / bitmap.getHeight());
    float halfW = bitmap.getWidth() * scale * .5f, halfH = bitmap.getHeight() * scale * .5f;
    frame.set(
        bounds.centerX() - halfW,
        bounds.centerY() - halfH,
        bounds.centerX() + halfW,
        bounds.centerY() + halfH);
    float corner = (1 - progress) * radius;
    clip.rewind();
    clip.addRoundRect(bounds, corner, corner, Path.Direction.CW);
    int saved = canvas.save();
    canvas.clipPath(clip);
    canvas.drawBitmap(bitmap, null, frame, paint);
    canvas.restoreToCount(saved);
  }

  void returnToTile() {
    if (!towardViewer || finished) return;
    towardViewer = false;
    if (animator.isStarted()) animator.reverse();
    else finish();
  }

  void cancel() {
    if (finished) return;
    cleanup();
    animator.removeAllListeners();
    animator.cancel();
  }

  private void finish() {
    if (finished) return;
    cleanup();
    if (towardViewer) viewer.setAlpha(1);
    complete.accept(towardViewer);
  }

  private void cleanup() {
    finished = true;
    if (pending != null) {
      pending.removeListener();
      pending = null;
    }
    root.getOverlay().remove(this);
    tile.setVisibility(VISIBLE);
    media.setVisibility(VISIBLE);
    viewer.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
  }
}
