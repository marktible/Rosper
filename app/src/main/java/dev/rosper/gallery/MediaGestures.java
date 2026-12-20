package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import java.util.function.Consumer;

final class MediaGestures {
  private static final float BOUNCE_OMEGA = 28f;
  private static final float FLING_DECAY = 3.2f;
  private static final float FLING_MIN_SPEED = 18f;
  private static final float FLING_MIN_STEP = 0.06f;
  static final float ZOOM_OUT_BASE_EPS = 1.005f;

  interface Viewport {
    float zoom();

    float maxZoom();

    /** Zoom that fills the viewport, or 0 when the media does not need to grow. */
    default float coverZoom() {
      return 0f;
    }

    void scale(float zoom, float x, float y, float dx, float dy);

    boolean pan(float dx, float dy);

    /** Applies transient visual rubber-band scale during an active pinch past zoom bounds. */
    default void overscale(float factor, float pivotX, float pivotY) {}
  }

  Consumer<Boolean> onMotionChanged;
  private final View view;
  private final GallerySettings settings;
  private final DisplayRefresh.MotionLock refreshLock;
  private final Viewport viewport;
  private final ScaleGestureDetector pinch;
  private final GestureDetector gestures;
  private final int doubleTapTimeout, doubleTapSlopSq, touchSlop;
  private ValueAnimator flingAnim, zoomAnim, bounceAnim;
  private boolean pinchGesture,
      pinchActive,
      draggingPan,
      quickScaled,
      flinging,
      zooming,
      bouncing,
      swallowSeededDoubleTap,
      refreshLockHeld,
      lastMotionActive;
  private int zoomDurationMs;
  private long zoomStartNanos, bounceStartNanos, flingStartNanos, pinchEndedAtMs, seededTapUpTime;
  private float focusX, focusY, rawPinchZoom = 1f, overscale = 1f;
  private float flingVx, flingVy, flingLastX, flingLastY;
  private float seededTapX, seededTapY;
  private float bounceFrom = 1f, bouncePivotX, bouncePivotY;
  private float zoomStart, zoomTarget, zoomRatio, zoomFocusX, zoomFocusY;
  private float downX, downY;

  MediaGestures(MainActivity activity, View view, Viewport viewport) {
    this.view = view;
    settings = activity.settings;
    refreshLock = activity.motionRefreshLock;
    this.viewport = viewport;
    doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout();
    ViewConfiguration config = ViewConfiguration.get(activity);
    int tapSlop = config.getScaledDoubleTapSlop();
    doubleTapSlopSq = tapSlop * tapSlop;
    touchSlop = config.getScaledTouchSlop();
    pinch =
        new ScaleGestureDetector(
            activity,
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
              @Override
              public boolean onScaleBegin(ScaleGestureDetector d) {
                if (isZoomingOutToBase()) return false;
                cancelAnimations(true);
                draggingPan = false;
                pinchActive = true;
                updateRefreshLock();
                quickScaled = true;
                focusX = d.getFocusX();
                focusY = d.getFocusY();
                rawPinchZoom = viewport.zoom();
                return true;
              }

              @Override
              public boolean onScale(ScaleGestureDetector d) {
                float x = d.getFocusX(), y = d.getFocusY();
                rawPinchZoom *= d.getScaleFactor();
                float max = viewport.maxZoom();
                viewport.scale(rawPinchZoom, focusX, focusY, x - focusX, y - focusY);
                float nextOver = 1f;
                if (rawPinchZoom < 1f) {
                  nextOver = 1f - Motion.rubberBand(1f - rawPinchZoom, .20f);
                } else if (rawPinchZoom > max && max > 0f) {
                  nextOver = 1f + Motion.rubberBand((rawPinchZoom - max) / max, .14f);
                }
                if (nextOver != overscale || nextOver != 1f) {
                  overscale = nextOver;
                  bouncePivotX = x;
                  bouncePivotY = y;
                  viewport.overscale(overscale, x, y);
                }
                focusX = x;
                focusY = y;
                if (refreshLock != null && refreshLockHeld) refreshLock.pulse(MediaGestures.this, view);
                return true;
              }

              @Override
              public void onScaleEnd(ScaleGestureDetector d) {
                rawPinchZoom = viewport.zoom();
                if (Math.abs(overscale - 1f) > .001f) startBounce(false);
                pinchActive = false;
                updateRefreshLock();
              }
            });
    pinch.setQuickScaleEnabled(true);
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
              public boolean onDoubleTapEvent(MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                  quickScaled = false;
                  return true;
                }
                if (e.getActionMasked() == MotionEvent.ACTION_UP && !quickScaled) {
                  triggerDoubleTap(e.getX(), e.getY());
                  return true;
                }
                return false;
              }

              @Override
              public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (isZoomed() && !pinch.isInProgress()) {
                  if (isZoomingOutToBase()) {
                    return true;
                  }
                  if (!draggingPan) {
                    draggingPan = true;
                    updateRefreshLock();
                  }
                  viewport.pan(-dx, -dy);
                  if (refreshLock != null && refreshLockHeld) {
                    refreshLock.pulse(MediaGestures.this, view);
                  }
                }
                return true;
              }

              @Override
              public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (!isZoomed()
                    || isZoomingOutToBase()
                    || pinchGesture
                    || SystemClock.uptimeMillis() - pinchEndedAtMs < 120L) {
                  return false;
                }
                fling(vx, vy);
                return true;
              }
            });
  }

  boolean isZoomed() {
    return viewport.zoom() > 1.001f;
  }

  boolean isZooming() {
    return zooming;
  }

  boolean isPinching() {
    return pinchActive;
  }

  boolean isFlinging() {
    return flinging;
  }

  void flingPredictedDelta(float leadSeconds, float[] outDxDy) {
    if (outDxDy == null || outDxDy.length < 2) return;
    if (!flinging || leadSeconds <= 0f) {
      outDxDy[0] = 0f;
      outDxDy[1] = 0f;
      return;
    }
    float t = Math.max(0f, (System.nanoTime() - flingStartNanos) * 1e-9f);
    float decay = (float) Math.exp(-FLING_DECAY * t);
    float vxNow = flingVx * decay;
    float vyNow = flingVy * decay;
    float factor = (1f - (float) Math.exp(-FLING_DECAY * leadSeconds)) / FLING_DECAY;
    outDxDy[0] = vxNow * factor;
    outDxDy[1] = vyNow * factor;
  }

  boolean isZoomingIn() {
    return zooming && Float.isFinite(zoomTarget) && zoomTarget > ZOOM_OUT_BASE_EPS && zoomTarget > zoomStart;
  }

  float zoomTarget() {
    return zoomTarget;
  }

  float zoomFocusX() {
    return zoomFocusX;
  }

  float zoomFocusY() {
    return zoomFocusY;
  }

  static boolean isZoomingOutToBase(boolean zooming, float zoomTarget) {
    return zooming && Float.isFinite(zoomTarget) && zoomTarget <= ZOOM_OUT_BASE_EPS;
  }

  static boolean shouldCancelZoomOutForScroll(float totalDx, float totalDy, float slop) {
    return false;
  }

  boolean isZoomingOutToBase() {
    return isZoomingOutToBase(zooming, zoomTarget);
  }

  boolean isMoving() {
    return pinchActive || draggingPan || flinging || zooming || bouncing;
  }

  private void updateRefreshLock() {
    boolean active = isMoving();
    if (onMotionChanged != null && active != lastMotionActive) {
      lastMotionActive = active;
      onMotionChanged.accept(active);
    }
    if (refreshLock == null) return;
    if (active && (!refreshLockHeld || !refreshLock.hasHolder(this))) {
      refreshLockHeld = true;
      refreshLock.acquire(this, view);
    } else if (!active && refreshLockHeld) {
      refreshLockHeld = false;
      refreshLock.release(this);
    }
  }

  void seedFirstTap(long upTimeMs, float x, float y) {
    seededTapUpTime = upTimeMs;
    seededTapX = x;
    seededTapY = y;
  }

  void triggerDoubleTap(float x, float y) {
    if (isZoomingOutToBase()) return;
    float target = 1f;
    if (!isZoomed()) {
      // Double tap should always fill the screen. A fixed 2.5x leaves
      // letterboxing on panoramas and unusually shaped photos.
      target = Math.max(settings.zoom(), viewport.coverZoom());
    }
    animateZoom(target, x, y);
  }

  boolean touch(MotionEvent e) {
    int action = e.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN) {
      if (seededTapUpTime > 0L) {
        long dt = e.getEventTime() - seededTapUpTime;
        float dx = e.getX() - seededTapX;
        float dy = e.getY() - seededTapY;
        seededTapUpTime = 0L;
        if (dt >= 0L
            && dt <= doubleTapTimeout
            && dx * dx + dy * dy <= doubleTapSlopSq
            && !isZoomed()) {
          swallowSeededDoubleTap = true;
          cancel();
          pinchGesture = false;
          triggerDoubleTap(e.getX(), e.getY());
          return true;
        }
      }
      swallowSeededDoubleTap = false;
    }
    if (swallowSeededDoubleTap) {
      if (action == MotionEvent.ACTION_POINTER_DOWN) {
        swallowSeededDoubleTap = false;
      } else {
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
          swallowSeededDoubleTap = false;
        }
        return true;
      }
    }
    if (action == MotionEvent.ACTION_DOWN) {
      downX = e.getX();
      downY = e.getY();
      if (isZoomingOutToBase()) {
        draggingPan = false;
        pinchActive = false;
        pinchGesture = false;
        stopFling();
        cancelBounce(true);
        updateRefreshLock();
      } else {
        cancel();
        pinchGesture = false;
      }
    } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
      if (!isZoomingOutToBase()) {
        cancel();
        pinchGesture = true;
      }
    } else if (action == MotionEvent.ACTION_POINTER_UP && e.getPointerCount() <= 2) {
      pinchGesture = false;
      pinchEndedAtMs = SystemClock.uptimeMillis();
    }
    pinch.onTouchEvent(e);
    gestures.onTouchEvent(e);
    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
      if (!bouncing && Math.abs(overscale - 1f) > .001f) {
        startBounce(true);
      } else if (bouncing && refreshLock != null && refreshLockHeld) {
        refreshLock.startFling(this, view);
      }
      if (draggingPan || pinchActive) {
        draggingPan = false;
        pinchActive = false;
        updateRefreshLock();
      }
    }
    return true;
  }

  private void cancelAnimations(boolean resetBounce) {
    stopZoom();
    stopFling();
    cancelBounce(resetBounce);
  }

  void cancel() {
    draggingPan = false;
    pinchActive = false;
    cancelAnimations(true);
    updateRefreshLock();
  }

  private void stopZoom() {
    zooming = false;
    zoomTarget = 0f;
    if (zoomAnim != null) {
      ValueAnimator a = zoomAnim;
      zoomAnim = null;
      a.removeAllListeners();
      a.cancel();
    }
  }

  private void stopFling() {
    flinging = false;
    if (flingAnim != null) {
      ValueAnimator a = flingAnim;
      flingAnim = null;
      a.removeAllListeners();
      a.cancel();
    }
  }

  private void cancelBounce(boolean reset) {
    bouncing = false;
    if (bounceAnim != null) {
      ValueAnimator a = bounceAnim;
      bounceAnim = null;
      a.removeAllListeners();
      a.cancel();
    }
    if (reset && overscale != 1f) {
      overscale = 1f;
      viewport.overscale(1f, bouncePivotX, bouncePivotY);
    }
  }

  private void startBounce(boolean postTouchRelease) {
    cancelBounce(false);
    if (settings.duration(1) == 0 || Math.abs(overscale - 1f) <= .001f) {
      overscale = 1f;
      viewport.overscale(1f, bouncePivotX, bouncePivotY);
      updateRefreshLock();
      return;
    }
    bounceFrom = overscale;
    bounceStartNanos = System.nanoTime();
    bouncing = true;
    updateRefreshLock();
    if (postTouchRelease && refreshLock != null && refreshLockHeld) {
      refreshLock.startFling(this, view);
    }
    long maxMs = Math.max(100L, Math.round(450f / Math.max(0.25f, settings.animationSpeed())));
    ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
    a.setDuration(maxMs);
    a.setInterpolator(null);
    a.addUpdateListener(
        v -> {
          if (bounceAnim == a && bouncing) stepBounce(System.nanoTime());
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
            if (bounceAnim != a) return;
            bounceAnim = null;
            if (!canceled && bouncing) {
              bouncing = false;
              overscale = 1f;
              viewport.overscale(1f, bouncePivotX, bouncePivotY);
              updateRefreshLock();
            }
          }
        });
    bounceAnim = a;
    a.start();
  }

  private void stepBounce(long frameTimeNanos) {
    if (!bouncing) return;
    float speed = settings.animationSpeed();
    float omega = BOUNCE_OMEGA * speed;
    float t = Math.max(0f, (frameTimeNanos - bounceStartNanos) * 1e-9f);
    float d0 = bounceFrom - 1f;
    float exp = (float) Math.exp(-omega * t);
    float displacement = d0 * (1f + omega * t) * exp;
    if (t >= 0.45f / Math.max(0.25f, speed) || Math.abs(displacement) < .001f) {
      cancelBounce(true);
      updateRefreshLock();
      return;
    }
    overscale = 1f + displacement;
    viewport.overscale(overscale, bouncePivotX, bouncePivotY);
    if (refreshLock != null && refreshLockHeld) refreshLock.pulse(this, view);
  }

  private void fling(float vx, float vy) {
    if (settings.duration(1) == 0) return;
    cancelAnimations(true);
    flingVx = vx;
    flingVy = vy;
    flingLastX = 0f;
    flingLastY = 0f;
    flingStartNanos = System.nanoTime();
    flinging = true;
    updateRefreshLock();
    if (refreshLock != null && refreshLockHeld) refreshLock.startFling(this, view);
    ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
    a.setDuration(3000L);
    a.setInterpolator(null);
    a.addUpdateListener(
        v -> {
          if (flingAnim == a && flinging) stepFling(System.nanoTime());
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
            if (flingAnim != a) return;
            flingAnim = null;
            if (!canceled && flinging) {
              flinging = false;
              updateRefreshLock();
            }
          }
        });
    flingAnim = a;
    a.start();
  }

  private void stepFling(long frameTimeNanos) {
    if (!flinging) return;
    float t = Math.max(0f, (frameTimeNanos - flingStartNanos) * 1e-9f);
    float decay = (float) Math.exp(-FLING_DECAY * t);
    float factor = (1f - decay) / FLING_DECAY;
    float curX = flingVx * factor, curY = flingVy * factor;
    float dx = curX - flingLastX, dy = curY - flingLastY;
    if (Math.abs(dx) >= FLING_MIN_STEP || Math.abs(dy) >= FLING_MIN_STEP) {
      flingLastX = curX;
      flingLastY = curY;
      if (!viewport.pan(dx, dy)) {
        stopFling();
        updateRefreshLock();
        return;
      }
    }
    float speedSq = (flingVx * flingVx + flingVy * flingVy) * decay * decay;
    if (t >= 3f || speedSq < FLING_MIN_SPEED * FLING_MIN_SPEED) {
      stopFling();
      updateRefreshLock();
      return;
    }
    if (refreshLock != null && refreshLockHeld) refreshLock.pulse(this, view);
  }

  private void animateZoom(float target, float x, float y) {
    cancel();
    target = Math.max(1f, Math.min(target, viewport.maxZoom()));
    float current = viewport.zoom();
    if (Math.abs(target - current) < .0005f) return;
    int duration = settings.duration(290);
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
    zoomStartNanos = System.nanoTime();
    zooming = true;
    updateRefreshLock();
    ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
    a.setDuration(duration);
    a.setInterpolator(null);
    a.addUpdateListener(
        v -> {
          if (zoomAnim == a && zooming) stepZoom(System.nanoTime());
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
            if (zoomAnim != a) return;
            zoomAnim = null;
            if (!canceled && zooming) {
              float finalTarget = zoomTarget;
              zooming = false;
              zoomTarget = 0f;
              viewport.scale(finalTarget, zoomFocusX, zoomFocusY, 0f, 0f);
              updateRefreshLock();
            }
          }
        });
    zoomAnim = a;
    a.start();
  }

  private void stepZoom(long frameTimeNanos) {
    if (!zooming) return;
    float elapsedMs = Math.max(0f, (frameTimeNanos - zoomStartNanos) * 1e-6f);
    if (elapsedMs >= zoomDurationMs) {
      float finalTarget = zoomTarget;
      stopZoom();
      viewport.scale(finalTarget, zoomFocusX, zoomFocusY, 0f, 0f);
      updateRefreshLock();
      return;
    }
    float fraction = Math.max(0f, elapsedMs / zoomDurationMs);
    float eased = Motion.EMPHASIZED.getInterpolation(fraction);
    // Interpolate logarithmically so magnification rate feels uniform across 1x..4x+.
    float next = zoomStart * (float) Math.pow(zoomRatio, eased);
    viewport.scale(next, zoomFocusX, zoomFocusY, 0f, 0f);
    if (refreshLock != null && refreshLockHeld) refreshLock.pulse(this, view);
  }
}
