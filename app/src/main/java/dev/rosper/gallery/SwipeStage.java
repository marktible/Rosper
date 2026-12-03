package dev.rosper.gallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.*;
import android.view.animation.AnimationUtils;
import android.widget.FrameLayout;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;

/** Routes taps and pinch gestures to the media until a single-finger browse or dismiss drag. */
final class SwipeStage extends FrameLayout {
  private static final float SPRING_OMEGA_BASE = 24f;
  private static final float SPRING_OMEGA_MAX = 60f;
  private static final float SPRING_POS_EPS = 0.5f;
  private static final float SPRING_VEL_EPS = 15f;

  final FrameLayout content;

  interface NeighborPreview {
    Bitmap get(int direction);
  }

  NeighborPreview neighborPreview;
  Consumer<Float> dismissProgress;
  private final PreviewView behind;
  private final BooleanSupplier zoomed;
  private final IntPredicate available;
  private final IntConsumer page;
  private final Consumer<Float> dismiss;
  private final int slop, flingVelocity, maxFlingVelocity, pageThresholdDp, dismissThresholdDp;
  private final GallerySettings settings;
  private final Runnable settleTick = this::stepSettle;
  private VelocityTracker velocity;
  private Bitmap preview;
  private int previewDirection;
  private float startX, startY, offsetX, offsetY;
  private int axis, targetPage;
  private int activePointerId = MotionEvent.INVALID_POINTER_ID;
  private boolean blocked, hasPrevious, hasNext, caughtSettle, resettingFromBegin, settling;
  private long settleStartMs;
  private float settleToX, settleDx0, settleVx0, settleOmegaX;
  private float settleDy0, settleVy0, settleOmegaY;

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
    maxFlingVelocity = config.getScaledMaximumFlingVelocity();
    pageThresholdDp = Ui.dp(c, 72);
    dismissThresholdDp = Ui.dp(c, 88);
    behind = new PreviewView(c);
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
    return axis != 0 || settling;
  }

  void stopMotion() {
    stopSettle();
    releaseVelocity();
    axis = 0;
    caughtSettle = false;
    activePointerId = MotionEvent.INVALID_POINTER_ID;
  }

  void reset() {
    if (resettingFromBegin) return;
    stopMotion();
    previewDirection = 0;
    move(0, 0);
  }

  void invalidatePreview() {
    previewDirection = 0;
    preview = null;
    behind.setBitmap(null);
    hasPrevious = available.test(-1);
    hasNext = available.test(1);
    if (content.getTranslationX() != 0f) {
      move(content.getTranslationX(), content.getTranslationY());
    } else if (behind.getVisibility() != INVISIBLE) {
      behind.setVisibility(INVISIBLE);
    }
  }

  float dismissFraction() {
    return Math.min(1f, content.getTranslationY() / Math.max(1, getHeight() * .55f));
  }

  private void stopSettle() {
    if (settling) {
      settling = false;
      removeCallbacks(settleTick);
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
    if (content.getTranslationX() != x) content.setTranslationX(x);
    if (content.getTranslationY() != y) {
      content.setTranslationY(y);
      float progress = dismissFraction();
      float scale = 1f - .24f * progress;
      content.setScaleX(scale);
      content.setScaleY(scale);
      if (dismissProgress != null) dismissProgress.accept(progress);
    }
    int direction = direction(x);
    boolean show = x != 0f && canPage(direction) && neighborPreview != null;
    if (show) {
      if (direction != previewDirection || preview == null) {
        previewDirection = direction;
        preview = neighborPreview.get(direction);
        behind.setBitmap(preview);
      }
      behind.setTranslationX(x + direction * getWidth());
      if (behind.getVisibility() != VISIBLE) behind.setVisibility(VISIBLE);
    } else {
      if (behind.getVisibility() != INVISIBLE) behind.setVisibility(INVISIBLE);
      if (preview != null) {
        preview = null;
        previewDirection = 0;
        behind.setBitmap(null);
      }
    }
  }

  private void begin(MotionEvent e) {
    float x = content.getTranslationX(), y = content.getTranslationY();
    int target = targetPage;
    boolean wasSettling = settling;
    stopSettle();
    if (target != 0) {
      resettingFromBegin = true;
      boolean switched = access(target);
      resettingFromBegin = false;
      if (switched) {
        // The arriving item becomes the active item at its current on-screen position.
        x += target * getWidth();
        y = 0f;
      }
    }
    caughtSettle = wasSettling || x != 0f || y != 0f;
    axis = 0;
    activePointerId = e.getPointerId(0);
    startX = e.getX();
    startY = e.getY();
    hasPrevious = available.test(-1);
    hasNext = available.test(1);
    previewDirection = 0;
    preview = null;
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
    if (action == MotionEvent.ACTION_POINTER_UP) {
      int liftedIndex = e.getActionIndex();
      if (e.getPointerId(liftedIndex) == activePointerId) {
        int nextIndex = liftedIndex == 0 ? 1 : 0;
        float oldX = e.getX(liftedIndex), oldY = e.getY(liftedIndex);
        activePointerId = e.getPointerId(nextIndex);
        startX += e.getX(nextIndex) - oldX;
        startY += e.getY(nextIndex) - oldY;
      }
    }
    int pointerIndex =
        activePointerId == MotionEvent.INVALID_POINTER_ID ? 0 : e.findPointerIndex(activePointerId);
    if (pointerIndex < 0) pointerIndex = 0;
    float dx = e.getX(pointerIndex) - startX, dy = e.getY(pointerIndex) - startY;
    if (!blocked && axis == 0 && action == MotionEvent.ACTION_MOVE) {
      if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.25f) axis = 1;
      else if (Math.abs(dy) > slop
          && Math.abs(dy) > Math.abs(dx) * 1.25f
          && (dy > 0 || offsetY > 0)) axis = 2;
      if (axis != 0 && !caughtSettle) {
        MotionEvent cancel = MotionEvent.obtain(e);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        super.dispatchTouchEvent(cancel);
        cancel.recycle();
      }
    }
    if (axis == 0) {
      if (!caughtSettle) super.dispatchTouchEvent(e);
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
        caughtSettle = false;
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        if (content.getTranslationX() != 0 || content.getTranslationY() != 0) settle(0, 0f);
        else releaseVelocity();
      }
      return true;
    }
    if (action == MotionEvent.ACTION_MOVE) {
      if (axis == 1) {
        float travel = dx - Math.copySign(Math.min(Math.abs(dx), slop), dx);
        float x = offsetX + travel;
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
          velocity.computeCurrentVelocity(1000, maxFlingVelocity);
          speedX =
              activePointerId == MotionEvent.INVALID_POINTER_ID
                  ? velocity.getXVelocity()
                  : velocity.getXVelocity(activePointerId);
          speedY =
              activePointerId == MotionEvent.INVALID_POINTER_ID
                  ? velocity.getYVelocity()
                  : velocity.getYVelocity(activePointerId);
        }
        if (axis == 1) {
          float travel = content.getTranslationX();
          int direction = direction(travel);
          if (canPage(direction)
              && Math.abs(travel) > Math.min(getWidth() * .22f, pageThresholdDp)) {
            next = direction;
          }
          if (Math.abs(dx) > slop * 2
              && Math.abs(speedX) > flingVelocity
              && Math.abs(speedX) > Math.abs(speedY)
              && canPage(direction(speedX))) next = direction(speedX);
        } else {
          float travel = content.getTranslationY();
          close =
              travel > Math.min(getHeight() * .22f, dismissThresholdDp)
                  || (travel > slop && speedY > flingVelocity && speedY > Math.abs(speedX));
        }
      }
      caughtSettle = false;
      activePointerId = MotionEvent.INVALID_POINTER_ID;
      if (close) {
        stopMotion();
        dismiss.accept(Math.max(0f, speedY));
      } else settle(next, axis == 1 ? speedX : speedY);
    }
    return true;
  }

  private void settle(int next, float releaseVelocity) {
    stopSettle();
    releaseVelocity();
    int settledAxis = axis;
    axis = 0;
    float fromX = content.getTranslationX(), fromY = content.getTranslationY();
    float toX = -next * getWidth();
    if (settings.duration(1) == 0 || (fromX == toX && fromY == 0f)) {
      finish(next);
      return;
    }
    targetPage = next;
    settleToX = toX;
    settleDx0 = fromX - toX;
    settleDy0 = fromY;
    settleVx0 = settledAxis == 1 ? releaseVelocity : 0f;
    settleVy0 = settledAxis == 2 ? releaseVelocity : 0f;
    settleOmegaX = springOmega(settleDx0, settleVx0);
    settleOmegaY = springOmega(settleDy0, settleVy0);
    settleStartMs = AnimationUtils.currentAnimationTimeMillis();
    settling = true;
    postOnAnimation(settleTick);
  }

  private static float springOmega(float d0, float v0) {
    // When release velocity points toward target (d0 * v0 < 0), raising omega to >= |v0 / d0|
    // keeps the critically-damped trajectory strictly monotonic without overshoot.
    if (Math.abs(d0) >= 1f && d0 * v0 < 0f) {
      return Math.max(SPRING_OMEGA_BASE, Math.min(SPRING_OMEGA_MAX, Math.abs(v0 / d0)));
    }
    return SPRING_OMEGA_BASE;
  }

  private void stepSettle() {
    if (!settling) return;
    float t = Math.max(0f, (AnimationUtils.currentAnimationTimeMillis() - settleStartMs) / 1000f);
    float dx = 0f, vx = 0f;
    if (settleDx0 != 0f || settleVx0 != 0f) {
      float expX = (float) Math.exp(-settleOmegaX * t);
      float c2X = settleVx0 + settleOmegaX * settleDx0;
      dx = (settleDx0 + c2X * t) * expX;
      vx = (settleVx0 - settleOmegaX * c2X * t) * expX;
    }
    float dy = 0f, vy = 0f;
    if (settleDy0 != 0f || settleVy0 != 0f) {
      float expY = (float) Math.exp(-settleOmegaY * t);
      float c2Y = settleVy0 + settleOmegaY * settleDy0;
      dy = (settleDy0 + c2Y * t) * expY;
      vy = (settleVy0 - settleOmegaY * c2Y * t) * expY;
    }
    boolean done =
        t >= 1f
            || (Math.abs(dx) < SPRING_POS_EPS
                && Math.abs(vx) < SPRING_VEL_EPS
                && Math.abs(dy) < SPRING_POS_EPS
                && Math.abs(vy) < SPRING_VEL_EPS);
    if (done) {
      int next = targetPage;
      settling = false;
      targetPage = 0;
      move(settleToX, 0f);
      finish(next);
      return;
    }
    float x = Math.max(-getWidth(), Math.min(getWidth(), settleToX + dx));
    float y = Math.max(0f, Math.min(getHeight(), dy));
    move(x, y);
    postOnAnimation(settleTick);
  }

  private void finish(int next) {
    if (next == 0 || !access(next)) move(0, 0);
  }

  @Override
  protected void onDetachedFromWindow() {
    reset();
    super.onDetachedFromWindow();
  }

  /** Lightweight FIT_CENTER bitmap surface that never triggers requestLayout() mid-drag. */
  private static final class PreviewView extends View {
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Matrix matrix = new Matrix();
    private final RectF src = new RectF(), dst = new RectF();
    private Bitmap bitmap;

    PreviewView(Context c) {
      super(c);
      setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setBitmap(Bitmap next) {
      if (bitmap == next) return;
      bitmap = next;
      updateMatrix();
      invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
      super.onSizeChanged(w, h, oldW, oldH);
      updateMatrix();
    }

    private void updateMatrix() {
      if (bitmap == null || bitmap.isRecycled() || getWidth() <= 0 || getHeight() <= 0) return;
      src.set(0, 0, bitmap.getWidth(), bitmap.getHeight());
      dst.set(0, 0, getWidth(), getHeight());
      matrix.setRectToRect(src, dst, Matrix.ScaleToFit.CENTER);
    }

    @Override
    protected void onDraw(Canvas canvas) {
      if (bitmap != null && !bitmap.isRecycled()) canvas.drawBitmap(bitmap, matrix, paint);
    }
  }
}
