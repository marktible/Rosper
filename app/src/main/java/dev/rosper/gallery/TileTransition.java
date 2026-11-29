package dev.rosper.gallery;

import android.animation.*;
import android.graphics.*;
import android.graphics.drawable.ColorDrawable;
import android.view.*;
import android.widget.FrameLayout;
import android.widget.ImageView;
import androidx.core.view.OneShotPreDrawListener;
import java.util.function.Consumer;

/** Draws moving media and its backdrop between a gallery tile and the viewer controls. */
final class TileTransition extends View {
  private final FrameLayout viewer;
  private final SwipeStage media;
  private final ImageView tile;
  private final ColorDrawable backdrop;
  private boolean towardViewer;
  private final int duration;
  private final Consumer<Float> chrome;
  private final Consumer<Boolean> complete;
  private final Bitmap bitmap;
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
  private final BitmapShader shader;
  private final Matrix transform = new Matrix();
  private final Rect tileClip = new Rect();
  private final RectF start = new RectF(), end = new RectF(), bounds = new RectF();
  private final RectF mediaBounds = new RectF(), endClip = new RectF();
  private final Path outline = new Path();
  private View exitMedia;
  private float initialBackdrop = 1f, initialChrome = 1f, releaseVelocity, drift;
  private ValueAnimator animator;
  private float downX, downY, heldProgress;
  private boolean tracking, dragging;
  private final int slop;
  private OneShotPreDrawListener pending;
  private boolean finished;
  private float progress;
  private final int radius;

  TileTransition(
      FrameLayout viewer,
      SwipeStage media,
      ImageView tile,
      Bitmap bitmap,
      boolean opening,
      int duration,
      ColorDrawable backdrop,
      Consumer<Float> chrome,
      Consumer<Boolean> complete) {
    super(viewer.getContext());
    this.viewer = viewer;
    this.media = media;
    this.tile = tile;
    this.bitmap = bitmap;
    this.towardViewer = opening;
    this.duration = duration;
    this.backdrop = backdrop;
    this.chrome = chrome;
    this.complete = complete;
    shader =
        bitmap == null
            ? null
            : new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
    paint.setShader(shader);
    radius = Ui.dp(getContext(), 9);
    slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
  }

  void startFrom(
      View exitMedia, RectF mediaBounds, float background, float chromeAlpha, float velocity) {
    this.exitMedia = exitMedia;
    this.mediaBounds.set(mediaBounds);
    initialBackdrop = background;
    initialChrome = chromeAlpha;
    releaseVelocity = velocity;
    start();
  }

  void start() {
    tile.getLocalVisibleRect(tileClip);
    viewer.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    if (towardViewer) media.setVisibility(INVISIBLE);
    tile.setVisibility(INVISIBLE);
    viewer.addView(this, 1, new FrameLayout.LayoutParams(-1, -1));
    update(towardViewer ? 0 : 1);
    pending =
        OneShotPreDrawListener.add(
            viewer,
            () -> {
              pending = null;
              if (!tile.isAttachedToWindow()
                  || tile.getWidth() == 0
                  || tileClip.isEmpty()
                  || media.getWidth() == 0
                  || media.getHeight() == 0) {
                finish();
                return;
              }
              int[] origin = new int[2], point = new int[2];
              viewer.getLocationInWindow(origin);
              tile.getLocationInWindow(point);
              start.set(
                  point[0] - origin[0],
                  point[1] - origin[1],
                  point[0] - origin[0] + tile.getWidth(),
                  point[1] - origin[1] + tile.getHeight());
              media.getLocationInWindow(point);
              setMediaBounds(point[0] - origin[0], point[1] - origin[1]);
              media.setVisibility(INVISIBLE);
              if (!tracking) settle(towardViewer, duration);
            });
  }

  private void setMediaBounds(float x, float y) {
    if (exitMedia == null) {
      float scale =
          Math.min(
              (float) media.getWidth() / bitmap.getWidth(),
              (float) media.getHeight() / bitmap.getHeight());
      float cx = x + media.getWidth() / 2f, cy = y + media.getHeight() / 2f;
      float halfW = bitmap.getWidth() * scale / 2f, halfH = bitmap.getHeight() * scale / 2f;
      end.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH);
      endClip.set(end);
      return;
    }
    View content = media.content;
    float scale = content.getScaleX();
    x += content.getTranslationX() + content.getPivotX() * (1f - scale);
    y += content.getTranslationY() + content.getPivotY() * (1f - scale);
    end.set(
        x + mediaBounds.left * scale, y + mediaBounds.top * scale,
        x + mediaBounds.right * scale, y + mediaBounds.bottom * scale);
    endClip.set(x, y, x + exitMedia.getWidth() * scale, y + exitMedia.getHeight() * scale);
    if (!endClip.intersect(end)) endClip.set(end);
  }

  private void update(float t) {
    progress = t;
    // Fade the gallery into the viewer's own theme surface underneath the moving photo.
    backdrop.setAlpha(Math.round(255 * initialBackdrop * t));
    float tools = Math.max(0f, (t - .55f) / .45f);
    chrome.accept(initialChrome * tools * tools * (3f - 2f * tools));
    invalidate();
  }

  @Override
  protected void onDraw(Canvas canvas) {
    float t = progress;
    bounds.set(
        mix(start.left, end.left, t), mix(start.top, end.top, t),
        mix(start.right, end.right, t), mix(start.bottom, end.bottom, t));
    bounds.offset(0, drift);
    if (bounds.isEmpty()) return;

    int saved = canvas.save();
    canvas.clipRect(
        mix(start.left + tileClip.left, endClip.left, t),
        mix(start.top + tileClip.top, endClip.top, t) + drift,
        mix(start.left + tileClip.right, endClip.right, t),
        mix(start.top + tileClip.bottom, endClip.bottom, t) + drift);
    float corner = (1 - t) * radius;
    if (exitMedia != null) {
      outline.rewind();
      outline.addRoundRect(bounds, corner, corner, Path.Direction.CW);
      canvas.clipPath(outline);
      int mediaSave = canvas.save();
      float scale =
          Math.max(bounds.width() / mediaBounds.width(), bounds.height() / mediaBounds.height());
      canvas.translate(
          bounds.centerX() - mediaBounds.centerX() * scale,
          bounds.centerY() - mediaBounds.centerY() * scale);
      canvas.scale(scale, scale);
      exitMedia.draw(canvas);
      canvas.restoreToCount(mediaSave);
    }
    if (shader != null) {
      float scale =
          Math.max(bounds.width() / bitmap.getWidth(), bounds.height() / bitmap.getHeight());
      transform.setScale(scale, scale);
      transform.postTranslate(
          bounds.centerX() - bitmap.getWidth() * scale / 2f,
          bounds.centerY() - bitmap.getHeight() * scale / 2f);
      shader.setLocalMatrix(transform);
      if (exitMedia != null) {
        // A video's current frame may look different from its thumbnail.
        float blend = Math.max(0f, 1f - t / .65f);
        paint.setAlpha(Math.round(255 * blend * blend * (3f - 2f * blend)));
        canvas.drawRect(bounds, paint);
      } else {
        canvas.drawRoundRect(bounds, corner, corner, paint);
      }
    }
    canvas.restoreToCount(saved);
  }

  private float mix(float a, float b, float t) {
    return a + (b - a) * t;
  }

  boolean touch(MotionEvent event) {
    if (!towardViewer || finished) return true;
    switch (event.getActionMasked()) {
      case MotionEvent.ACTION_DOWN:
        tracking = true;
        dragging = false;
        downX = event.getX();
        downY = event.getY();
        heldProgress = progress;
        stopAnimator();
        break;
      case MotionEvent.ACTION_MOVE:
        if (!tracking) break;
        float dy = event.getY() - downY;
        if (dy > slop && dy > Math.abs(event.getX() - downX) * 1.2f) dragging = true;
        if (dragging) {
          float travel = Math.max(Ui.dp(getContext(), 96), getHeight() * .30f);
          update(Math.min(heldProgress, Math.max(0f, heldProgress - (dy - slop) / travel)));
          if (progress == 0f) returnToTile();
        }
        break;
      case MotionEvent.ACTION_UP:
      case MotionEvent.ACTION_CANCEL:
      case MotionEvent.ACTION_POINTER_DOWN:
        if (!tracking) break;
        tracking = false;
        boolean dismiss =
            event.getActionMasked() == MotionEvent.ACTION_UP
                && dragging
                && event.getY() - downY > Ui.dp(getContext(), 36);
        dragging = false;
        if (dismiss) returnToTile();
        else settle(true, remainingDuration(true));
        break;
      default:
        break;
    }
    return true;
  }

  private int remainingDuration(boolean opening) {
    float distance = Math.abs((opening ? 1f : 0f) - progress);
    return Math.round(Math.min(duration, 120 + 120 * distance));
  }

  private void settle(boolean opening, int millis) {
    stopAnimator();
    float target = opening ? 1f : 0f;
    if (Math.abs(progress - target) < .001f) {
      finish();
      return;
    }
    animator = ValueAnimator.ofFloat(progress, target);
    animator.setDuration(millis);
    animator.setInterpolator(new android.view.animation.PathInterpolator(.24f, 0f, .18f, 1f));
    float lead = Math.min(getHeight() * .12f, releaseVelocity * millis / 1000f);
    animator.addUpdateListener(
        animation -> {
          float time = Math.min(1f, (float) animation.getCurrentPlayTime() / millis);
          drift = lead * time * (1f - time) * (1f - time);
          update((float) animation.getAnimatedValue());
        });
    animator.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationEnd(Animator animation) {
            animator = null;
            finish();
          }
        });
    animator.start();
  }

  private void stopAnimator() {
    if (animator == null) return;
    animator.removeAllListeners();
    animator.cancel();
    animator = null;
  }

  void returnToTile() {
    if (!towardViewer || finished) return;
    towardViewer = false;
    if (pending != null) finish();
    else settle(false, remainingDuration(false));
  }

  void cancel() {
    if (finished) return;
    stopAnimator();
    cleanup();
  }

  private void finish() {
    if (finished) return;
    update(towardViewer ? 1 : 0);
    cleanup();
    complete.accept(towardViewer);
  }

  private void cleanup() {
    finished = true;
    if (pending != null) {
      pending.removeListener();
      pending = null;
    }
    viewer.removeView(this);
    tile.setVisibility(VISIBLE);
    media.setVisibility(VISIBLE);
    viewer.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
  }
}
