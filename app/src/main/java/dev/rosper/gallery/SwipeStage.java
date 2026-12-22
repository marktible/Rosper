package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.*;
import android.widget.FrameLayout;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;

/** Routes taps and pinch gestures to the media until a single-finger browse or dismiss drag. */
@SuppressLint("ViewConstructor")
final class SwipeStage extends FrameLayout {
  private static final float SPRING_OMEGA_BASE = 24f;
  private static final float SPRING_OMEGA_MAX = 60f;
  private static final float SPRING_POS_EPS = 0.5f;
  private static final float SPRING_VEL_EPS = 15f;

  final FrameLayout content;

  interface NeighborPreview {
    Bitmap get(int direction);
  }

  interface PageProgress {
    void onPageProgress(int direction, float progress);
  }

  interface Dismiss {
    void onDismiss(float velocityX, float velocityY);
  }

  NeighborPreview neighborPreview;
  PageProgress pageProgress;
  Consumer<Float> dismissProgress;
  Consumer<Boolean> onMotionChanged;
  Runnable onSwipeUp;
  private final PreviewView behind;
  private final BooleanSupplier zoomed;
  private final BooleanSupplier zoomingOutToBase;
  private final IntPredicate available;
  private final IntConsumer page;
  private final Dismiss dismiss;
  private final int slop,
      flingVelocity,
      maxFlingVelocity,
      pageThresholdDp,
      dismissThresholdDp,
      swipeUpThresholdDp,
      swipeUpPullLimit,
      pageGap,
      dismissCornerMax;
  private final GallerySettings settings;
  private final DisplayRefresh.MotionLock refreshLock;
  private boolean refreshLockHeld, handoffLock, lastMotionActive;
  private ValueAnimator settleAnim;
  private final RectF dismissOutlineBounds = new RectF();
  private final Rect cachedDismissOutline = new Rect();
  private boolean hasCachedDismissOutline, dismissOutlineDynamic;
  private int lastDismissOutlineRadius = -1;
  private VelocityTracker velocity;
  private Bitmap preview;
  private int previewDirection;
  private int lastPageProgressDir;
  private float lastPageProgress;
  private float startX, startY, offsetX, offsetY, dismissCornerRadius;
  private int axis, targetPage;
  private int activePointerId = MotionEvent.INVALID_POINTER_ID;
  private boolean blocked,
      hasPrevious,
      hasNext,
      caughtSettle,
      resettingFromBegin,
      settling,
      dismissDrag,
      swallowUntilUp;
  private long settleStartNanos;
  private float settleToX, settleDx0, settleVx0, settleOmegaX;
  private float settleDy0, settleVy0, settleOmegaY;

  SwipeStage(
      MainActivity c,
      BooleanSupplier zoomed,
      BooleanSupplier zoomingOutToBase,
      IntPredicate available,
      IntConsumer page,
      Dismiss dismiss) {
    super(c);
    DisplayRefresh.requestHighFrameRate(this);
    settings = c.settings;
    refreshLock = c.motionRefreshLock;
    this.zoomed = zoomed;
    this.zoomingOutToBase = zoomingOutToBase;
    this.available = available;
    this.page = page;
    this.dismiss = dismiss;
    var config = ViewConfiguration.get(c);
    slop = config.getScaledTouchSlop();
    flingVelocity = Math.max(config.getScaledMinimumFlingVelocity(), Ui.dp(c, 420));
    maxFlingVelocity = config.getScaledMaximumFlingVelocity();
    pageThresholdDp = Ui.dp(c, 72);
    dismissThresholdDp = Ui.dp(c, 88);
    swipeUpThresholdDp = Ui.dp(c, 52);
    swipeUpPullLimit = Ui.dp(c, 44);
    pageGap = Ui.dp(c, 16);
    dismissCornerMax = Ui.dp(c, 16);
    behind = new PreviewView(c);
    DisplayRefresh.requestHighFrameRate(behind);
    behind.setVisibility(INVISIBLE);
    addView(behind, -1, -1);
    content =
        new FrameLayout(c) {
          @Override
          public boolean hasOverlappingRendering() {
            return contentHasOverlappingRendering();
          }
        };
    DisplayRefresh.requestHighFrameRate(content);
    content.setOutlineProvider(
        new ViewOutlineProvider() {
          @Override
          public void getOutline(View view, Outline outline) {
            if (hasCachedDismissOutline) {
              outline.setRoundRect(cachedDismissOutline, dismissCornerRadius);
              return;
            }
            outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dismissCornerRadius);
          }
        });
    addView(content, -1, -1);
    androidx.core.view.ViewCompat.addAccessibilityAction(
        this, "Previous item", (v, args) -> access(-1));
    androidx.core.view.ViewCompat.addAccessibilityAction(this, "Next item", (v, args) -> access(1));
  }

  private int pageStride() {
    return getWidth() + pageGap;
  }

  private float edgePullLimit() {
    return Math.max(1f, getWidth() * .28f);
  }

  private boolean canClipDismissCorners() {
    return content.getChildCount() > 0 && content.getChildAt(0) instanceof ZoomImage;
  }

  static float pageOutgoingScale(float progress) {
    return 1f - 0.04f * Motion.smoothstep(progress);
  }

  static float pageIncomingScale(float progress) {
    return 0.96f + 0.04f * Motion.smoothstep(progress);
  }

  private float pageFraction(float x) {
    return Math.max(0f, Math.min(1f, Math.abs(x) / Math.max(1f, pageStride())));
  }

  private void emitPageProgress(int direction, float progress) {
    if (pageProgress == null) return;
    if (direction == lastPageProgressDir && progress == lastPageProgress) return;
    lastPageProgressDir = direction;
    lastPageProgress = progress;
    pageProgress.onPageProgress(direction, progress);
  }

  private void resetPagingTransforms() {
    if (content.getAlpha() != 1f) content.setAlpha(1f);
    if (behind.getScaleX() != 1f) behind.setScaleX(1f);
    if (behind.getScaleY() != 1f) behind.setScaleY(1f);
    if (behind.getAlpha() != 1f) behind.setAlpha(1f);
  }

  boolean isPaging() {
    return !dismissDrag
        && (axis == 1 || (settling && targetPage != 0) || content.getTranslationX() != 0f);
  }

  private boolean access(int direction) {
    if (!available.test(direction)) return false;
    page.accept(direction);
    return true;
  }

  private boolean contentHasOverlappingRendering() {
    if (content.getChildCount() > 1) return true;
    if (content.getChildCount() == 1 && content.getChildAt(0) instanceof ZoomImage zi) {
      return zi.hasDetail() || zi.hasFadingPreview();
    }
    return false;
  }

  @Override
  public boolean hasOverlappingRendering() {
    return behind.getVisibility() == VISIBLE || contentHasOverlappingRendering();
  }

  boolean moving() {
    return axis != 0 || settling;
  }

  private void updateRefreshLock() {
    boolean active = axis != 0 || settling;
    if (onMotionChanged != null && active != lastMotionActive) {
      lastMotionActive = active;
      onMotionChanged.accept(active);
    }
    if (refreshLock == null) return;
    boolean wantLock = active || handoffLock;
    if (wantLock && (!refreshLockHeld || !refreshLock.hasHolder(this))) {
      refreshLockHeld = true;
      refreshLock.acquire(this, this);
    } else if (!wantLock && refreshLockHeld) {
      refreshLockHeld = false;
      refreshLock.release(this);
    }
  }

  static float springVelocity(float d0, float v0, float omega, float t) {
    if ((d0 == 0f && v0 == 0f) || !Float.isFinite(omega) || omega <= 0f || t < 0f) return 0f;
    float exp = (float) Math.exp(-omega * t);
    float c2 = v0 + omega * d0;
    return (v0 - omega * c2 * t) * exp;
  }

  private float currentSettleVelocityX() {
    if (!settling) return 0f;
    float t = Math.max(0f, (System.nanoTime() - settleStartNanos) * 1e-9f);
    return springVelocity(settleDx0, settleVx0, settleOmegaX, t);
  }

  /**
   * Commits any in-flight horizontal page swipe at its exact current visual X position before
   * exit so {@link TileTransition} flies the arriving photo smoothly back to its grid tile instead
   * of falling back to {@code fadeOut()}.
   */
  float prepareExitFromPaging() {
    float vx = currentSettleVelocityX();
    float x = content.getTranslationX(), y = content.getTranslationY();
    int target = targetPage;
    stopSettle();
    releaseVelocity();
    axis = 0;
    caughtSettle = false;
    activePointerId = MotionEvent.INVALID_POINTER_ID;
    if (target != 0) {
      resettingFromBegin = true;
      boolean switched = access(target);
      resettingFromBegin = false;
      if (switched) {
        x += target * pageStride();
        y = 0f;
        dismissDrag = false;
      }
    }
    behind.setVisibility(INVISIBLE);
    preview = null;
    previewDirection = 0;
    behind.setBitmap(null);
    float finalScale = y == 0f ? pageOutgoingScale(pageFraction(x)) : content.getScaleX();
    content.setTranslationX(x);
    content.setTranslationY(y);
    content.setScaleX(finalScale);
    content.setScaleY(finalScale);
    resetPagingTransforms();
    emitPageProgress(0, 0f);
    updateRefreshLock();
    return vx;
  }

  void stopMotion() {
    stopSettle();
    releaseVelocity();
    axis = 0;
    caughtSettle = false;
    activePointerId = MotionEvent.INVALID_POINTER_ID;
    updateRefreshLock();
  }

  void reset() {
    if (resettingFromBegin) return;
    stopMotion();
    dismissDrag = false;
    previewDirection = 0;
    move(0, 0);
  }

  void refreshPreview() {
    if (dismissDrag || neighborPreview == null || behind.getVisibility() != VISIBLE) return;
    float x = content.getTranslationX();
    if (x == 0f) return;
    int dir = direction(x);
    if (!canPage(dir)) return;
    Bitmap next = neighborPreview.get(dir);
    if (next != null && next != preview) {
      previewDirection = dir;
      preview = next;
      behind.setBitmap(next);
    }
  }

  void invalidatePreview() {
    previewDirection = 0;
    preview = null;
    behind.setBitmap(null);
    hasPrevious = available.test(-1);
    hasNext = available.test(1);
    if (!dismissDrag && content.getTranslationX() != 0f) {
      move(content.getTranslationX(), content.getTranslationY());
    } else {
      if (behind.getVisibility() != INVISIBLE) behind.setVisibility(INVISIBLE);
      if (content.getTranslationY() == 0f) {
        if (content.getScaleX() != 1f) content.setScaleX(1f);
        if (content.getScaleY() != 1f) content.setScaleY(1f);
      }
      resetPagingTransforms();
      emitPageProgress(0, 0f);
    }
  }

  float dismissFraction() {
    return Math.max(0f, Math.min(1f, content.getTranslationY() / Math.max(1, getHeight() * .55f)));
  }

  private void stopSettle() {
    settling = false;
    if (settleAnim != null) {
      ValueAnimator a = settleAnim;
      settleAnim = null;
      a.removeAllListeners();
      a.cancel();
    }
    targetPage = 0;
    updateRefreshLock();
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

  static boolean canInterceptDismiss(boolean zoomed, boolean zoomingOutToBase) {
    return !zoomed || zoomingOutToBase;
  }

  void refreshDismissOutline() {
    if (dismissOutlineDynamic) updateDismissOutline(dismissFraction());
  }

  private void updateDismissOutline(float progress) {
    float radius = progress > 0f && canClipDismissCorners() ? dismissCornerMax * progress : 0f;
    int qRadius = radius >= .5f ? Math.max(2, Math.round(radius / 2f) * 2) : 0;
    if (qRadius > 0) {
      boolean outlineChanged = false;
      if (!hasCachedDismissOutline || dismissOutlineDynamic) {
        int w = content.getWidth(), h = content.getHeight();
        int prevL = cachedDismissOutline.left,
            prevT = cachedDismissOutline.top,
            prevR = cachedDismissOutline.right,
            prevB = cachedDismissOutline.bottom;
        boolean stillZoomingOut = false;
        if (content.getChildCount() > 0
            && content.getChildAt(0) instanceof ZoomImage img
            && img.getDrawable() != null) {
          stillZoomingOut = img.isZoomingOutToBase();
          img.imageBounds(dismissOutlineBounds);
          if (dismissOutlineBounds.intersect(0f, 0f, w, h)) {
            cachedDismissOutline.set(
                Math.round(dismissOutlineBounds.left),
                Math.round(dismissOutlineBounds.top),
                Math.round(dismissOutlineBounds.right),
                Math.round(dismissOutlineBounds.bottom));
          } else {
            cachedDismissOutline.set(0, 0, w, h);
          }
        } else {
          cachedDismissOutline.set(0, 0, w, h);
        }
        outlineChanged =
            !hasCachedDismissOutline
                || prevL != cachedDismissOutline.left
                || prevT != cachedDismissOutline.top
                || prevR != cachedDismissOutline.right
                || prevB != cachedDismissOutline.bottom;
        hasCachedDismissOutline = true;
        dismissOutlineDynamic = stillZoomingOut;
      }
      dismissCornerRadius = qRadius;
      if (!content.getClipToOutline()) content.setClipToOutline(true);
      if (outlineChanged || qRadius != lastDismissOutlineRadius) {
        lastDismissOutlineRadius = qRadius;
        content.invalidateOutline();
      }
    } else if (dismissCornerRadius != 0f
        || content.getClipToOutline()
        || hasCachedDismissOutline
        || dismissOutlineDynamic) {
      dismissCornerRadius = 0f;
      hasCachedDismissOutline = false;
      dismissOutlineDynamic = false;
      lastDismissOutlineRadius = -1;
      content.setClipToOutline(false);
    }
  }

  private void move(float x, float y) {
    boolean moved = false;
    if (content.getTranslationX() != x) {
      content.setTranslationX(x);
      moved = true;
    }
    if (content.getTranslationY() != y) {
      content.setTranslationY(y);
      moved = true;
      float progress = dismissFraction();
      float scale = 1f - .24f * progress;
      content.setScaleX(scale);
      content.setScaleY(scale);
      updateDismissOutline(progress);
      if (dismissProgress != null) dismissProgress.accept(progress);
    } else if (y == 0f) {
      if (content.getScaleX() != 1f || content.getScaleY() != 1f) {
        content.setScaleX(1f);
        content.setScaleY(1f);
      }
      if (dismissCornerRadius != 0f || content.getClipToOutline()) {
        updateDismissOutline(0f);
      }
    }
    if (moved && refreshLockHeld && refreshLock != null) {
      refreshLock.pulse(this, this);
    }
    int direction = direction(x);
    boolean show = !dismissDrag && x != 0f && canPage(direction) && neighborPreview != null;
    if (show) {
      if (direction != previewDirection || preview == null) {
        previewDirection = direction;
        preview = neighborPreview.get(direction);
        behind.setBitmap(preview);
      }
      float p = pageFraction(x);
      float outScale = pageOutgoingScale(p);
      if (content.getScaleX() != outScale) content.setScaleX(outScale);
      if (content.getScaleY() != outScale) content.setScaleY(outScale);
      if (content.getAlpha() != 1f) content.setAlpha(1f);
      float inScale = pageIncomingScale(p);
      behind.setTranslationX(x + direction * pageStride());
      if (behind.getScaleX() != inScale) behind.setScaleX(inScale);
      if (behind.getScaleY() != inScale) behind.setScaleY(inScale);
      if (behind.getAlpha() != 1f) behind.setAlpha(1f);
      if (behind.getVisibility() != VISIBLE) behind.setVisibility(VISIBLE);
      emitPageProgress(direction, p);
    } else {
      if (behind.getVisibility() != INVISIBLE) behind.setVisibility(INVISIBLE);
      if (preview != null) {
        preview = null;
        previewDirection = 0;
        behind.setBitmap(null);
      }
      if (!dismissDrag && y == 0f) {
        if (content.getScaleX() != 1f) content.setScaleX(1f);
        if (content.getScaleY() != 1f) content.setScaleY(1f);
      }
      resetPagingTransforms();
      emitPageProgress(0, 0f);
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
        x += target * pageStride();
        y = 0f;
        dismissDrag = false;
      }
    }
    if (y == 0f && x == 0f) dismissDrag = false;
    caughtSettle = wasSettling || x != 0f || y != 0f;
    swallowUntilUp = false;
    axis = 0;
    activePointerId = e.getPointerId(0);
    startX = e.getX();
    startY = e.getY();
    hasPrevious = available.test(-1);
    hasNext = available.test(1);
    previewDirection = 0;
    preview = null;
    offsetX = dismissDrag || canPage(direction(x)) ? x : Motion.unRubberBand(x, edgePullLimit());
    offsetY = y;
    move(x, y);
    releaseVelocity();
    velocity = VelocityTracker.obtain();
    blocked = !canInterceptDismiss(zoomed.getAsBoolean(), zoomingOutToBase.getAsBoolean());
  }

  @Override
  public boolean dispatchTouchEvent(MotionEvent e) {
    int action = e.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN) begin(e);
    if (swallowUntilUp) {
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
        swallowUntilUp = false;
        activePointerId = MotionEvent.INVALID_POINTER_ID;
      }
      return true;
    }
    if (velocity != null) velocity.addMovement(e);
    if (action == MotionEvent.ACTION_POINTER_DOWN) {
      if (axis != 0) {
        blocked = true;
        swallowUntilUp = true;
        settle(0, 0f, 0f, false);
        return true;
      }
      if (!zoomingOutToBase.getAsBoolean()) {
        blocked = true;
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
      boolean curZoomed = zoomed.getAsBoolean();
      boolean curZoomingOut = zoomingOutToBase.getAsBoolean();
      if (!canInterceptDismiss(curZoomed, curZoomingOut)) {
        blocked = true;
      } else {
        if (Math.abs(dx) > slop
            && Math.abs(dx) > Math.abs(dy) * 1.25f
            && !dismissDrag) {
          axis = 1;
          dismissDrag = false;
        } else if (Math.abs(dy) > slop
            && Math.abs(dy) > Math.abs(dx) * 1.25f
            && (dy > 0 || offsetY > 0)) {
          axis = 2;
          dismissDrag = true;
        } else if (dy < -slop
            && -dy > Math.abs(dx) * 1.35f
            && offsetY == 0f
            && content.getTranslationX() == 0f
            && onSwipeUp != null) {
          axis = 3;
        }
        if (axis != 0 && !caughtSettle) {
          MotionEvent cancel = MotionEvent.obtain(e);
          cancel.setAction(MotionEvent.ACTION_CANCEL);
          super.dispatchTouchEvent(cancel);
          cancel.recycle();
        }
        if (axis != 0) updateRefreshLock();
      }
    }
    if (axis == 0) {
      if (!caughtSettle) super.dispatchTouchEvent(e);
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
        caughtSettle = false;
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        if (content.getTranslationX() != 0 || content.getTranslationY() != 0) {
          settle(0, 0f, 0f, true);
        } else releaseVelocity();
      }
      return true;
    }
    if (action == MotionEvent.ACTION_MOVE) {
      if (axis == 1) {
        float travel = dx - Math.copySign(Math.min(Math.abs(dx), slop), dx);
        float x = offsetX + travel;
        float shown = canPage(direction(x)) ? x : Motion.rubberBand(x, edgePullLimit());
        int stride = pageStride();
        move(Math.max(-stride, Math.min(stride, shown)), 0);
      } else if (axis == 2) {
        float travelY = dy - Math.copySign(Math.min(Math.abs(dy), slop), dy);
        float y = Math.min(getHeight(), Math.max(0f, offsetY + travelY));
        float lateralBlend = Math.min(1f, y / Math.max(1f, slop * 2f));
        float x = offsetX + dx * 0.85f * lateralBlend;
        float maxX = getWidth() * .55f;
        move(Math.max(-maxX, Math.min(maxX, x)), y);
      } else if (axis == 3) {
        float pull = Math.max(0f, -(dy + slop));
        move(0f, -Motion.rubberBand(pull, swipeUpPullLimit));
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
        } else if (axis == 2) {
          float travel = content.getTranslationY();
          close =
              travel > Math.min(getHeight() * .22f, dismissThresholdDp)
                  || (travel > slop && speedY > flingVelocity && speedY > Math.abs(speedX));
        } else if (axis == 3 && onSwipeUp != null) {
          if (-dy > swipeUpThresholdDp || (-dy > slop && -speedY > flingVelocity)) {
            onSwipeUp.run();
          }
        }
      }
      caughtSettle = false;
      activePointerId = MotionEvent.INVALID_POINTER_ID;
      if (close) {
        handoffLock = true;
        try {
          stopMotion();
          dismiss.onDismiss(speedX, Math.max(0f, speedY));
        } finally {
          handoffLock = false;
          updateRefreshLock();
        }
      } else settle(next, axis == 3 ? 0f : speedX, axis == 2 ? speedY : 0f, true);
    }
    return true;
  }

  private void settle(int next, float velocityX, float velocityY, boolean postTouchRelease) {
    stopSettle();
    releaseVelocity();
    int settledAxis = axis;
    axis = 0;
    float fromX = content.getTranslationX(), fromY = content.getTranslationY();
    float toX = -next * pageStride();
    if (settings.duration(1) == 0 || (fromX == toX && fromY == 0f)) {
      updateRefreshLock();
      finish(next);
      return;
    }
    targetPage = next;
    settleToX = toX;
    settleDx0 = fromX - toX;
    settleDy0 = fromY;
    settleVx0 = settledAxis == 1 || dismissDrag ? velocityX : 0f;
    settleVy0 = settledAxis == 2 || fromY != 0f ? velocityY : 0f;
    float speed = settings.animationSpeed();
    settleOmegaX = springOmega(settleDx0, settleVx0, speed);
    settleOmegaY = springOmega(settleDy0, settleVy0, speed);
    settleStartNanos = System.nanoTime();
    settling = true;
    updateRefreshLock();
    if (postTouchRelease && refreshLock != null && refreshLockHeld) {
      refreshLock.startFling(this, this);
    }
    ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
    a.setDuration(1000L);
    a.setInterpolator(null);
    a.addUpdateListener(
        v -> {
          if (settleAnim == a && settling) {
            stepSettle(System.nanoTime());
          }
        });
    a.addListener(
        new AnimatorListenerAdapter() {
          private boolean canceled;

          @Override
          public void onAnimationCancel(Animator animation) {
            canceled = true;
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            if (settleAnim != a) return;
            settleAnim = null;
            if (!canceled && settling) {
              int donePage = targetPage;
              settling = false;
              targetPage = 0;
              updateRefreshLock();
              if (donePage == 0) {
                dismissDrag = false;
                move(settleToX, 0f);
              }
              finish(donePage);
            }
          }
        });
    settleAnim = a;
    a.start();
  }

  private static float springOmega(float d0, float v0, float speed) {
    float base = SPRING_OMEGA_BASE * speed;
    float max = Math.max(SPRING_OMEGA_MAX, SPRING_OMEGA_MAX * speed);
    // When release velocity points toward target (d0 * v0 < 0), raising omega to >= |v0 / d0|
    // keeps the critically-damped trajectory strictly monotonic without overshoot.
    if (Math.abs(d0) >= 1f && d0 * v0 < 0f) {
      return Math.max(base, Math.min(max, Math.abs(v0 / d0)));
    }
    return base;
  }

  private void stepSettle(long frameTimeNanos) {
    if (!settling) return;
    float t = Math.max(0f, (frameTimeNanos - settleStartNanos) * 1e-9f);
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
      stopSettle();
      if (next == 0) {
        dismissDrag = false;
        move(settleToX, 0f);
      }
      finish(next);
      return;
    }
    int stride = pageStride();
    float x = Math.max(-stride, Math.min(stride, settleToX + dx));
    float y = Math.max(-swipeUpPullLimit, Math.min(getHeight(), dy));
    move(x, y);
    if (refreshLockHeld && refreshLock != null) refreshLock.pulse(this, this);
  }

  private void finish(int next) {
    if (next == 0 || !access(next)) {
      dismissDrag = false;
      move(0, 0);
    }
  }

  @Override
  protected void onDetachedFromWindow() {
    handoffLock = false;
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
    public boolean hasOverlappingRendering() {
      return false;
    }

    @Override
    protected void onDraw(Canvas canvas) {
      if (bitmap != null && !bitmap.isRecycled()) canvas.drawBitmap(bitmap, matrix, paint);
    }
  }
}
