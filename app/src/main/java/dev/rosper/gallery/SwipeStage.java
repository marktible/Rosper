package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.view.*;
import android.widget.FrameLayout;
import android.widget.ImageView;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;

/** Routes taps and pinch gestures to the media until a single-finger browse or dismiss drag. */
final class SwipeStage extends FrameLayout {
  final FrameLayout content;

  interface NeighborPreview {
    Bitmap get(int direction);
  }

  NeighborPreview neighborPreview;
  Consumer<Float> dismissProgress;
  private final ImageView behind;
  private final BooleanSupplier zoomed;
  private final IntPredicate available;
  private final IntConsumer page;
  private final Consumer<Float> dismiss;
  private final int slop, flingVelocity;
  private final GallerySettings settings;
  private ValueAnimator animator;
  private VelocityTracker velocity;
  private Bitmap preview;
  private float startX, startY, offsetX, offsetY;
  private int axis, targetPage;
  private boolean blocked, hasPrevious, hasNext;

  SwipeStage(
      MainActivity c,
      BooleanSupplier zoomed,
      IntPredicate available,
      IntConsumer page,
      Consumer<Float> dismiss) {
    super(c);
    settings = c.settings;
    this.zoomed = zoomed;
    this.available = available;
    this.page = page;
    this.dismiss = dismiss;
    var config = ViewConfiguration.get(c);
    slop = config.getScaledTouchSlop();
    flingVelocity = Math.max(config.getScaledMinimumFlingVelocity(), Ui.dp(c, 420));
    behind = new ImageView(c);
    behind.setScaleType(ImageView.ScaleType.FIT_CENTER);
    behind.setVisibility(INVISIBLE);
    addView(behind, -1, -1);
    content = new FrameLayout(c);
    addView(content, -1, -1);
    androidx.core.view.ViewCompat.addAccessibilityAction(
        this, "Previous item", (v, args) -> access(-1));
    androidx.core.view.ViewCompat.addAccessibilityAction(this, "Next item", (v, args) -> access(1));
  }

  private boolean access(int direction) {
    if (!available.test(direction)) return false;
    page.accept(direction);
    return true;
  }

  boolean moving() {
    return axis != 0 || animator != null;
  }

  void stopMotion() {
    stopSettle();
    releaseVelocity();
    axis = 0;
  }

  void reset() {
    stopMotion();
    move(0, 0);
  }

  float dismissFraction() {
    return Math.min(1f, content.getTranslationY() / Math.max(1, getHeight() * .55f));
  }

  private void stopSettle() {
    if (animator != null) {
      animator.removeAllListeners();
      animator.cancel();
      animator = null;
    }
    targetPage = 0;
  }

  private void releaseVelocity() {
    if (velocity == null) return;
    velocity.recycle();
    velocity = null;
  }

  private int direction(float x) {
    return x < 0 ? 1 : -1;
  }

  private boolean canPage(int direction) {
    return direction < 0 ? hasPrevious : hasNext;
  }

  private void move(float x, float y) {
    content.setTranslationX(x);
    if (content.getTranslationY() != y) {
      content.setTranslationY(y);
      float progress = dismissFraction();
      float scale = 1f - .24f * progress;
      content.setScaleX(scale);
      content.setScaleY(scale);
      if (dismissProgress != null) dismissProgress.accept(progress);
    }
    int direction = direction(x);
    boolean show = x != 0 && canPage(direction) && neighborPreview != null;
    Bitmap bitmap = show ? neighborPreview.get(direction) : null;
    if (bitmap != preview) {
      behind.setImageBitmap(bitmap);
      preview = bitmap;
    }
    behind.setTranslationX(x + direction * getWidth());
    behind.setVisibility(show ? VISIBLE : INVISIBLE);
  }

  private void begin(MotionEvent e) {
    float x = content.getTranslationX(), y = content.getTranslationY();
    int target = targetPage;
    stopSettle();
    if (target != 0 && access(target)) {
      // The arriving item becomes the active item at its current on-screen position.
      x += target * getWidth();
      y = 0;
    }
    axis = 0;
    startX = e.getX();
    startY = e.getY();
    hasPrevious = available.test(-1);
    hasNext = available.test(1);
    offsetX = canPage(direction(x)) ? x : x / .24f;
    offsetY = y;
    move(x, y);
    releaseVelocity();
    velocity = VelocityTracker.obtain();
    blocked = zoomed.getAsBoolean();
  }

  @Override
  public boolean dispatchTouchEvent(MotionEvent e) {
    int action = e.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN) begin(e);
    if (velocity != null) velocity.addMovement(e);
    if (action == MotionEvent.ACTION_POINTER_DOWN) {
      blocked = true;
      if (axis != 0) {
        settle(0, 0f);
        return true;
      }
    }
    float dx = e.getX() - startX, dy = e.getY() - startY;
    if (!blocked && axis == 0 && action == MotionEvent.ACTION_MOVE) {
      if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.25f) axis = 1;
      else if (Math.abs(dy) > slop
          && Math.abs(dy) > Math.abs(dx) * 1.25f
          && (dy > 0 || offsetY > 0)) axis = 2;
      if (axis != 0) {
        MotionEvent cancel = MotionEvent.obtain(e);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        super.dispatchTouchEvent(cancel);
        cancel.recycle();
      }
    }
    if (axis == 0) {
      super.dispatchTouchEvent(e);
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
        if (content.getTranslationX() != 0 || content.getTranslationY() != 0) settle(0, 0f);
        else releaseVelocity();
      }
      return true;
    }
    if (action == MotionEvent.ACTION_MOVE) {
      if (axis == 1) {
        float x = offsetX + dx;
        float shown = canPage(direction(x)) ? x : x * .24f;
        move(Math.max(-getWidth(), Math.min(getWidth(), shown)), 0);
      } else {
        float travel = dy - Math.copySign(Math.min(Math.abs(dy), slop), dy);
        move(0, Math.min(getHeight(), Math.max(0, offsetY + travel)));
      }
    }
    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
      int next = 0;
      boolean close = false;
      float speedX = 0f, speedY = 0f;
      if (action == MotionEvent.ACTION_UP) {
        if (velocity != null) {
          velocity.computeCurrentVelocity(1000);
          speedX = velocity.getXVelocity();
          speedY = velocity.getYVelocity();
        }
        if (axis == 1) {
          float travel = content.getTranslationX();
          int direction = direction(travel);
          if (canPage(direction)
              && Math.abs(travel) > Math.min(getWidth() * .22f, Ui.dp(getContext(), 72))) {
            next = direction;
          }
          if (Math.abs(dx) > slop * 2
              && Math.abs(speedX) > flingVelocity
              && Math.abs(speedX) > Math.abs(speedY)
              && canPage(direction(speedX))) next = direction(speedX);
        } else {
          float travel = content.getTranslationY();
          close =
              travel > Math.min(getHeight() * .22f, Ui.dp(getContext(), 88))
                  || (travel > slop && speedY > flingVelocity && speedY > Math.abs(speedX));
        }
      }
      if (close) {
        stopMotion();
        dismiss.accept(Math.max(0f, speedY));
      } else settle(next, axis == 1 ? speedX : speedY);
    }
    return true;
  }

  private void settle(int next, float velocity) {
    stopSettle();
    releaseVelocity();
    axis = 0;
    float fromX = content.getTranslationX(), fromY = content.getTranslationY();
    float toX = -next * getWidth();
    float distance = next != 0 || fromX != 0f ? toX - fromX : -fromY;
    int dimension = next != 0 || fromX != 0f ? getWidth() : getHeight();
    float fraction = Math.min(1f, Math.abs(distance) / Math.max(1, dimension));
    int duration = settings.duration(125 + Math.round(150 * (float) Math.sqrt(fraction)));
    if (duration == 0 || (fromX == toX && fromY == 0)) {
      finish(next);
      return;
    }
    targetPage = next;
    animator = ValueAnimator.ofFloat(0f, 1f);
    animator.setDuration(duration);
    // Match the release velocity when it points toward the target and ease to rest.
    float slope = velocity * duration / (1000f * distance);
    float launch = Math.max(0f, Math.min(2.75f, slope));
    animator.setInterpolator(t -> t * t * (3f - 2f * t) + launch * t * (1f - t) * (1f - t));
    animator.addUpdateListener(
        animation -> {
          float t = (float) animation.getAnimatedValue();
          move(fromX + (toX - fromX) * t, fromY * (1f - t));
        });
    animator.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationEnd(Animator animation) {
            animator = null;
            targetPage = 0;
            finish(next);
          }
        });
    animator.start();
  }

  private void finish(int next) {
    if (next == 0 || !access(next)) move(0, 0);
  }

  @Override
  protected void onDetachedFromWindow() {
    reset();
    super.onDetachedFromWindow();
  }
}
