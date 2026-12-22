package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.graphics.*;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.*;
import android.widget.FrameLayout;
import android.widget.ImageView;
import androidx.core.view.OneShotPreDrawListener;
import java.util.function.Consumer;

/** Draws moving media and its backdrop between a gallery tile and the viewer controls. */
@SuppressLint("ViewConstructor")
final class TileTransition extends View {
  interface DoubleTapZoom {
    void onDoubleTap(
        RectF currentBounds,
        float currentCorner,
        float currentBackdrop,
        float currentChrome,
        float tapX,
        float tapY);
  }

  private final FrameLayout viewer;
  private final SwipeStage media;
  private final ImageView tile;
  private final Drawable initialTileDrawable;
  private final ColorDrawable backdrop;
  private boolean towardViewer;
  private final int duration;
  private final Consumer<Float> chrome;
  private final Consumer<Boolean> complete;
  DoubleTapZoom onDoubleTapZoom;
  private final Bitmap bitmap;
  private final GallerySettings settings;
  private final DisplayRefresh.MotionLock refreshLock;
  private boolean refreshLockHeld, deferLockRelease;
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
  private final Paint targetPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
  private final Paint placeholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final BitmapShader shader;
  private Bitmap targetBitmap;
  private BitmapShader targetShader;
  private final Matrix transform = new Matrix();
  private final Matrix targetTransform = new Matrix();
  private final Rect tileClip = new Rect();
  private final RectF start = new RectF(), end = new RectF(), bounds = new RectF();
  private final RectF startClip = new RectF(), endClip = new RectF(), activeClip = new RectF();
  private final RectF mediaBounds = new RectF(), shadowBounds = new RectF();
  private final RectF grabBounds = new RectF(), grabClip = new RectF();
  private final RectF fromBounds = new RectF(), fromClip = new RectF();
  private final RectF lastDrawnBounds = new RectF(), lastDrawnClip = new RectF();
  private final int[] tmpOrigin = new int[2], tmpPoint = new int[2];
  private final Path outline = new Path();
  private View exitMedia;
  private boolean explicitMediaBounds;
  private int exitMediaWidth, exitMediaHeight;
  private int lastBackdropAlpha = -1;
  private float initialBackdrop = 1f, initialChrome = 1f;
  private float releaseVelocityX, releaseVelocityY, driftX, driftY;
  private float lastChrome = -1f;
  private float currentBackdropFactor, currentChromeFactor, lastDrawnCorner;
  private float grabBackdrop, grabChrome, grabCorner;
  private float fromBackdrop, fromChrome, fromCorner, fromProgress;
  private float settleFraction, mediaAlpha = 1f;
  private int targetAspectWidth, targetAspectHeight;
  private float targetCrossStartProgress = 0.04f;
  private boolean fadeOutCroppedTile;
  private boolean customPath;
  private RectF midFlightStartBounds;
  private float midFlightStartCorner, midFlightStartBackdrop;
  Runnable onStartClosing;
  private ValueAnimator anim;
  private boolean animRunning, animCustom, postTouchFling;
  private long animStartNanos;
  private int animDurationMs;
  private float animFrom,
      animDist,
      animVx,
      animVy,
      animMaxDriftX,
      animMaxDriftY,
      animInitialSlope;
  private VelocityTracker velocityTracker;
  private long downTime, lastTapUpTime;
  private float downX, downY, heldProgress, lastTapX, lastTapY, queuedTapX, queuedTapY;
  private boolean tracking, dragging, movedPastSlop, queuedDoubleTap;
  private final int slop,
      tapTimeout,
      doubleTapTimeout,
      doubleTapSlopSq,
      radius,
      dismissCornerMax,
      dragMinTravel,
      dismissDragThreshold,
      flingVelocity;
  private final int shadowSpreadOuter, shadowOffsetOuter, motionPad;
  private final float motionSpeedPxPerSec;
  private OneShotPreDrawListener pending;
  private boolean finished;
  private float progress;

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
    DisplayRefresh.requestHighFrameRate(this);
    this.viewer = viewer;
    this.media = media;
    this.tile = tile;
    this.initialTileDrawable = tile.getDrawable();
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
    placeholderPaint.setColor(0xFF23201E);
    var context = getContext();
    settings = context instanceof MainActivity ma ? ma.settings : null;
    refreshLock = context instanceof MainActivity ma ? ma.motionRefreshLock : null;
    radius =
        context instanceof MainActivity ma
            ? ma.dp(ma.settings.tileCornerRadiusDp())
            : Ui.dp(context, 9);
    dismissCornerMax = Ui.dp(context, 16);
    dragMinTravel = Ui.dp(context, 96);
    dismissDragThreshold = Ui.dp(context, 36);
    shadowSpreadOuter = Ui.dp(context, 7);
    shadowOffsetOuter = Ui.dp(context, 5);
    motionPad = Ui.dp(context, 100);
    float density = context.getResources().getDisplayMetrics().density;
    motionSpeedPxPerSec = Math.max(1300f, 500f * density);
    var config = ViewConfiguration.get(context);
    slop = config.getScaledTouchSlop();
    tapTimeout = ViewConfiguration.getTapTimeout();
    doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout();
    int doubleTapSlop = config.getScaledDoubleTapSlop();
    doubleTapSlopSq = doubleTapSlop * doubleTapSlop;
    flingVelocity = Math.max(config.getScaledMinimumFlingVelocity(), Ui.dp(context, 420));
  }

  long lastTapUpTime() {
    return lastTapUpTime;
  }

  float lastTapX() {
    return lastTapX;
  }

  float lastTapY() {
    return lastTapY;
  }

  ImageView tile() {
    return tile;
  }

  boolean isTileBound() {
    return tile.getDrawable() == initialTileDrawable;
  }

  boolean currentVisualBounds(RectF out) {
    if (finished || lastDrawnBounds.isEmpty()) return false;
    out.set(lastDrawnBounds);
    return true;
  }

  float currentVisualCorner() {
    return lastDrawnCorner;
  }

  float currentVisualBackdrop() {
    return currentBackdropFactor;
  }

  void startFromMidFlight(RectF initialBounds, float initialCorner, float initialBackdropFactor) {
    if (initialBounds != null && !initialBounds.isEmpty()) {
      midFlightStartBounds = new RectF(initialBounds);
      midFlightStartCorner = initialCorner;
      midFlightStartBackdrop = Math.max(0f, Math.min(1f, initialBackdropFactor));
    }
    start();
  }

  void startFrom(
      View exitMedia,
      RectF mediaBounds,
      float background,
      float chromeAlpha,
      float velocityX,
      float velocityY) {
    this.exitMedia = exitMedia;
    this.explicitMediaBounds = true;
    this.exitMediaWidth = exitMedia.getWidth();
    this.exitMediaHeight = exitMedia.getHeight();
    this.mediaBounds.set(mediaBounds);
    initialBackdrop = background;
    initialChrome = chromeAlpha;
    releaseVelocityX = velocityX;
    releaseVelocityY = velocityY;
    postTouchFling = background < .999f || velocityX != 0f || velocityY != 0f;
    start();
  }

  /**
   * Starts a tile-return transition using the pre-supplied bitmap shader directly instead of drawing
   * {@code mediaView} through a rounded clip path each frame.
   */
  void startFromBitmap(
      View mediaView,
      RectF mediaBounds,
      float background,
      float chromeAlpha,
      float velocityX,
      float velocityY) {
    this.exitMedia = null;
    this.explicitMediaBounds = true;
    this.exitMediaWidth = mediaView.getWidth();
    this.exitMediaHeight = mediaView.getHeight();
    this.mediaBounds.set(mediaBounds);
    initialBackdrop = background;
    initialChrome = chromeAlpha;
    releaseVelocityX = velocityX;
    releaseVelocityY = velocityY;
    postTouchFling = background < .999f || velocityX != 0f || velocityY != 0f;
    start();
  }

  private void ensureRefreshLock() {
    if (refreshLock != null && (!refreshLockHeld || !refreshLock.hasHolder(this))) {
      refreshLockHeld = true;
      refreshLock.acquire(this, viewer);
    }
  }

  void start() {
    ensureRefreshLock();
    boolean tileVisible = tile.getLocalVisibleRect(tileClip);
    viewer.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    if (towardViewer) media.setVisibility(INVISIBLE);
    tile.setVisibility(INVISIBLE);
    viewer.addView(this, 1, new FrameLayout.LayoutParams(-1, -1));
    if (midFlightStartBounds != null) {
      fromBounds.set(midFlightStartBounds);
      fromClip.set(midFlightStartBounds);
      fromCorner = midFlightStartCorner;
      fromBackdrop = midFlightStartBackdrop;
      fromChrome = 0f;
      fromProgress = midFlightStartBackdrop;
      customPath = true;
      settleFraction = 0f;
      applyVisualState(
          midFlightStartBounds,
          midFlightStartBounds,
          midFlightStartCorner,
          midFlightStartBackdrop,
          0f,
          midFlightStartBackdrop);
    } else {
      updateStandard(towardViewer ? 0f : 1f);
    }
    if (!towardViewer
        && midFlightStartBounds == null
        && tileVisible
        && !tileClip.isEmpty()
        && tile.isAttachedToWindow()
        && tile.getWidth() > 0
        && viewer.getWidth() > 0
        && media.getWidth() > 0
        && media.getHeight() > 0
        && updateTileRects()) {
      media.getLocationInWindow(tmpPoint);
      setMediaBounds(tmpPoint[0] - tmpOrigin[0], tmpPoint[1] - tmpOrigin[1]);
      media.setVisibility(INVISIBLE);
      updateStandard(1f);
      if (!tracking) settleStandard(false, duration, 0f);
      return;
    }
    pending =
        OneShotPreDrawListener.add(
            viewer,
            () -> {
              pending = null;
              if (!tile.isAttachedToWindow()
                  || tile.getWidth() == 0
                  || !tileVisible
                  || tileClip.isEmpty()
                  || media.getWidth() == 0
                  || media.getHeight() == 0) {
                finish();
                return;
              }
              if (!updateTileRects()) {
                finish();
                return;
              }
              media.getLocationInWindow(tmpPoint);
              setMediaBounds(tmpPoint[0] - tmpOrigin[0], tmpPoint[1] - tmpOrigin[1]);
              if (queuedDoubleTap && onDoubleTapZoom != null) {
                queuedDoubleTap = false;
                RectF initial = midFlightStartBounds != null ? midFlightStartBounds : start;
                lastDrawnBounds.set(initial);
                lastDrawnClip.set(initial);
                lastDrawnCorner = midFlightStartBounds != null ? midFlightStartCorner : radius;
                midFlightStartBounds = null;
                triggerDoubleTapZoom(queuedTapX, queuedTapY);
                return;
              }
              media.setVisibility(INVISIBLE);
              if (midFlightStartBounds != null) {
                midFlightStartBounds = null;
                if (!tracking) settleCustom(true, scaledRemainingDuration(true), 0f, 0f);
              } else {
                updateStandard(towardViewer ? 0f : 1f);
                if (!tracking) settleStandard(towardViewer, duration, 0f);
              }
            });
  }

  private boolean updateTileRects() {
    viewer.getLocationInWindow(tmpOrigin);
    tile.getLocationInWindow(tmpPoint);
    float left = tmpPoint[0] - tmpOrigin[0];
    float top = tmpPoint[1] - tmpOrigin[1];
    start.set(left, top, left + tile.getWidth(), top + tile.getHeight());
    if (!tile.getLocalVisibleRect(tileClip) || tileClip.isEmpty()) {
      return false;
    }
    startClip.set(
        left + tileClip.left,
        top + tileClip.top,
        left + tileClip.right,
        top + tileClip.bottom);
    return true;
  }

  void setTargetAspect(int width, int height) {
    targetAspectWidth = width;
    targetAspectHeight = height;
  }

  void setTargetBitmap(Bitmap target) {
    if (target != null && !target.isRecycled() && target.getWidth() > 0 && target.getHeight() > 0) {
      targetBitmap = target;
      targetShader = new BitmapShader(target, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
      targetPaint.setShader(targetShader);
      targetCrossStartProgress = 0.04f;
      setTargetAspect(target.getWidth(), target.getHeight());
    }
  }

  void upgradeTargetBitmap(Bitmap target) {
    if (finished
        || !towardViewer
        || target == null
        || target.isRecycled()
        || target.getWidth() <= 0
        || target.getHeight() <= 0) {
      return;
    }
    if (targetBitmap == target) return;
    boolean wasFadeOut = fadeOutCroppedTile;
    float oldL = end.left, oldT = end.top, oldR = end.right, oldB = end.bottom;
    targetBitmap = target;
    targetShader = new BitmapShader(target, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
    targetPaint.setShader(targetShader);
    setTargetAspect(target.getWidth(), target.getHeight());
    fadeOutCroppedTile = false;
    if (pending != null) {
      targetCrossStartProgress = 0.04f;
      return;
    }
    viewer.getLocationInWindow(tmpOrigin);
    media.getLocationInWindow(tmpPoint);
    setMediaBounds(tmpPoint[0] - tmpOrigin[0], tmpPoint[1] - tmpOrigin[1]);
    boolean boundsChanged =
        wasFadeOut
            || Math.abs(oldL - end.left) > 2f
            || Math.abs(oldT - end.top) > 2f
            || Math.abs(oldR - end.right) > 2f
            || Math.abs(oldB - end.bottom) > 2f;
    targetCrossStartProgress = Math.max(0.04f, Math.min(0.82f, progress));
    if (boundsChanged && !dragging && animRunning) {
      captureCurrentFrameInto(fromBounds, fromClip);
      fromCorner = lastDrawnCorner;
      fromBackdrop = currentBackdropFactor;
      fromChrome = currentChromeFactor;
      fromProgress = progress;
      customPath = true;
      driftX = 0f;
      driftY = 0f;
      settleCustom(true, Math.max(120, scaledRemainingDuration(true)), 0f, 0f);
    }
    invalidate();
  }

  void setFadeOutCroppedTile(boolean fade) {
    fadeOutCroppedTile = fade;
  }

  private void setMediaBounds(float x, float y) {
    if (exitMedia == null && !explicitMediaBounds) {
      if (fadeOutCroppedTile && towardViewer) {
        float side = Math.min(media.getWidth(), media.getHeight()) * 0.45f;
        float cx = x + media.getWidth() / 2f, cy = y + media.getHeight() / 2f;
        end.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f);
        endClip.set(end);
        return;
      }
      int aw = targetAspectWidth > 0 && targetAspectHeight > 0
          ? targetAspectWidth
          : (bitmap == null ? 0 : bitmap.getWidth());
      int ah = targetAspectWidth > 0 && targetAspectHeight > 0
          ? targetAspectHeight
          : (bitmap == null ? 0 : bitmap.getHeight());
      if (aw <= 0 || ah <= 0) {
        end.set(x, y, x + media.getWidth(), y + media.getHeight());
        endClip.set(end);
        return;
      }
      float scale =
          Math.min(
              (float) media.getWidth() / aw,
              (float) media.getHeight() / ah);
      float cx = x + media.getWidth() / 2f, cy = y + media.getHeight() / 2f;
      float halfW = aw * scale / 2f, halfH = ah * scale / 2f;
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
    int mw = exitMedia != null ? exitMedia.getWidth() : exitMediaWidth;
    int mh = exitMedia != null ? exitMedia.getHeight() : exitMediaHeight;
    endClip.set(x, y, x + mw * scale, y + mh * scale);
    if (!endClip.intersect(end)) endClip.set(end);
  }

  private void applyChromeAndBackdrop(float backdropFactor, float chromeFactor) {
    currentBackdropFactor = Math.max(0f, Math.min(1f, backdropFactor));
    currentChromeFactor = Math.max(0f, Math.min(1f, chromeFactor));
    int nextAlpha = Math.round(255f * currentBackdropFactor);
    if (nextAlpha != lastBackdropAlpha) {
      lastBackdropAlpha = nextAlpha;
      backdrop.setAlpha(nextAlpha);
    }
    if (currentChromeFactor != lastChrome) {
      lastChrome = currentChromeFactor;
      chrome.accept(currentChromeFactor);
    }
  }

  private int viewportWidth() {
    int w = viewer.getWidth();
    return w > 0 ? w : Math.max(0, getWidth() - motionPad);
  }

  private int viewportHeight() {
    int h = viewer.getHeight();
    return h > 0 ? h : Math.max(0, getHeight() - motionPad);
  }

  @Override
  protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
    int w = viewer.getWidth() > 0 ? viewer.getWidth() : MeasureSpec.getSize(widthMeasureSpec);
    int h = viewer.getHeight() > 0 ? viewer.getHeight() : MeasureSpec.getSize(heightMeasureSpec);
    setMeasuredDimension(w + motionPad, h + motionPad);
  }

  /**
   * Computes a bounded triangle-wave translation offset in {@code [-padPx, 0]} moving at constant
   * {@code perAxisSpeedPxPerSec} so RenderNode velocity stays above high-refresh-rate thresholds
   * even at slow animation speeds ({@code 0.5x}/{@code 0.75x}).
   */
  static float motionOffsetPx(
      float elapsedMs, int padPx, float perAxisSpeedPxPerSec, boolean forward) {
    if (padPx <= 0 || perAxisSpeedPxPerSec <= 0f) return 0f;
    float dist = Math.max(0f, elapsedMs) * 0.001f * perAxisSpeedPxPerSec;
    float period = 2f * padPx;
    float phase = dist % period;
    float tri = phase <= padPx ? phase : (period - phase);
    float linear = forward ? tri : (padPx - tri);
    int rounded = Math.round(linear);
    return rounded == 0 ? 0f : -rounded;
  }

  private void syncMotionOffset(float rawFraction) {
    if (motionPad <= 0) return;
    float clamped = Math.max(0f, Math.min(1f, rawFraction));
    float linear = towardViewer ? clamped : 1f - clamped;
    int rounded = Math.round(motionPad * linear);
    float offset = rounded == 0 ? 0f : -rounded;
    if (getTranslationX() != offset) setTranslationX(offset);
    if (getTranslationY() != offset) setTranslationY(offset);
  }

  private void syncMotionOffsetElapsed(float elapsedMs) {
    if (motionPad <= 0) return;
    float offset = motionOffsetPx(elapsedMs, motionPad, motionSpeedPxPerSec, towardViewer);
    if (getTranslationX() != offset) setTranslationX(offset);
    if (getTranslationY() != offset) setTranslationY(offset);
  }

  private void applyVisualState(
      RectF drawBounds,
      RectF drawClip,
      float corner,
      float backdropFactor,
      float chromeFactor,
      float nextProgress) {
    progress = Math.max(0f, Math.min(1f, nextProgress));
    lastDrawnBounds.set(drawBounds);
    lastDrawnClip.set(drawClip);
    lastDrawnCorner = corner;
    applyChromeAndBackdrop(backdropFactor, chromeFactor);
    syncMotionOffset(progress);
    ensureRefreshLock();
    if (refreshLock != null && refreshLockHeld) refreshLock.pulse(this, viewer);
    invalidate();
  }

  private void updateStandard(float t) {
    progress = t;
    float clamped = Math.max(0f, Math.min(1f, t));
    float bg =
        towardViewer
            ? initialBackdrop * Math.min(1f, (1f - (float) Math.pow(1f - clamped, 1.8f)) / .88f)
            : initialBackdrop * (1f - (float) Math.pow(1f - clamped, 1.45f));
    float tools = Math.max(0f, (t - .52f) / .48f);
    float nextChrome = initialChrome * Motion.smoothstep(tools);
    applyChromeAndBackdrop(bg, nextChrome);
    invalidate();
  }

  private void updateCustom(float u) {
    settleFraction = u;
    float clamped = Math.max(0f, Math.min(1f, u));
    float bg;
    float ch;
    float nextP;
    if (towardViewer) {
      bg =
          mix(
              fromBackdrop,
              1f,
              Math.min(1f, (1f - (float) Math.pow(1f - clamped, 1.6f)) / .88f));
      float tools = Math.max(0f, (clamped - .38f) / .62f);
      ch = mix(fromChrome, initialChrome, Motion.smoothstep(tools));
      nextP = mix(fromProgress, 1f, clamped);
    } else {
      bg = fromBackdrop * (1f - clamped);
      ch = fromChrome * (1f - clamped) * (1f - clamped);
      nextP = fromProgress * (1f - clamped);
    }
    progress = Math.max(0f, Math.min(1f, nextP));
    applyChromeAndBackdrop(bg, ch);
    invalidate();
  }

  @Override
  protected void onDraw(Canvas canvas) {
    // Track moving tiles if the user starts scrolling the grid while this photo is still landing.
    if (!towardViewer && pending == null) {
      if (tile.isAttachedToWindow()
          && tile.getWidth() > 0
          && isTileBound()
          && updateTileRects()) {
        mediaAlpha = 1f;
      } else {
        mediaAlpha = Math.max(0f, Math.min(1f, progress));
      }
    }

    float corner;
    float shadowProgress;
    if (dragging) {
      bounds.set(lastDrawnBounds);
      activeClip.set(lastDrawnClip);
      corner = lastDrawnCorner;
      shadowProgress = progress;
    } else if (customPath) {
      float u = settleFraction;
      RectF target = towardViewer ? end : start;
      RectF targetClip = towardViewer ? endClip : startClip;
      float targetCorner = towardViewer ? 0f : radius;
      bounds.set(
          mix(fromBounds.left, target.left, u),
          mix(fromBounds.top, target.top, u),
          mix(fromBounds.right, target.right, u),
          mix(fromBounds.bottom, target.bottom, u));
      bounds.offset(driftX, driftY);
      activeClip.set(
          mix(fromClip.left, targetClip.left, u),
          mix(fromClip.top, targetClip.top, u),
          mix(fromClip.right, targetClip.right, u),
          mix(fromClip.bottom, targetClip.bottom, u));
      activeClip.offset(driftX, driftY);
      corner = mix(fromCorner, targetCorner, u);
      lastDrawnBounds.set(bounds);
      lastDrawnClip.set(activeClip);
      lastDrawnCorner = corner;
      shadowProgress = progress;
    } else {
      float t = progress;
      bounds.set(
          mix(start.left, end.left, t),
          mix(start.top, end.top, t),
          mix(start.right, end.right, t),
          mix(start.bottom, end.bottom, t));
      bounds.offset(driftX, driftY);
      activeClip.set(
          mix(startClip.left, endClip.left, t),
          mix(startClip.top, endClip.top, t),
          mix(startClip.right, endClip.right, t),
          mix(startClip.bottom, endClip.bottom, t));
      activeClip.offset(driftX, driftY);
      corner = (1f - t) * radius;
      lastDrawnBounds.set(bounds);
      lastDrawnClip.set(activeClip);
      lastDrawnCorner = corner;
      shadowProgress = t;
    }

    if (bounds.isEmpty() || mediaAlpha <= .005f) return;

    float tx = getTranslationX();
    float ty = getTranslationY();
    int translateSave = -1;
    if (tx != 0f || ty != 0f) {
      translateSave = canvas.save();
      canvas.translate(-tx, -ty);
    }

    boolean needClip =
        activeClip.left > bounds.left + .5f
            || activeClip.top > bounds.top + .5f
            || activeClip.right < bounds.right - .5f
            || activeClip.bottom < bounds.bottom - .5f;
    float shadowStrength =
        (float) Math.sin(Math.PI * Math.max(0f, Math.min(1f, shadowProgress))) * mediaAlpha;
    if (shadowStrength > .02f && !needClip && currentBackdropFactor < .99f) {
      drawElevationShadow(canvas, corner, shadowStrength);
    }
    int saved = -1;
    if (needClip || exitMedia != null || mediaAlpha < .995f) {
      if (mediaAlpha < .995f) {
        shadowBounds.set(bounds);
        if (!shadowBounds.intersect(0f, 0f, viewportWidth(), viewportHeight())) {
          if (translateSave != -1) canvas.restoreToCount(translateSave);
          return;
        }
        saved = canvas.saveLayerAlpha(shadowBounds, Math.round(255f * mediaAlpha));
      } else {
        saved = canvas.save();
      }
      if (needClip) canvas.clipRect(activeClip);
    }
    if (exitMedia != null) {
      if (corner >= .5f) {
        outline.rewind();
        outline.addRoundRect(bounds, corner, corner, Path.Direction.CW);
        canvas.clipPath(outline);
      } else {
        canvas.clipRect(bounds);
      }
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
    if (shader != null || targetShader != null) {
      if (exitMedia != null) {
        // A video's current frame may look different from its thumbnail.
        if (shader != null) {
          float blend = Math.max(0f, 1f - progress / .65f);
          if (blend > 0f) {
            int alpha = Math.round(255 * Motion.smoothstep(blend));
            if (alpha > 0) {
              updateShaderMatrix(bitmap, shader, transform);
              paint.setAlpha(alpha);
              canvas.drawRect(bounds, paint);
            }
          }
        }
      } else if (targetShader != null) {
        float drawCorner = Math.max(0.01f, corner);
        float span =
            shader == null
                ? 0.22f
                : targetCrossStartProgress <= 0.05f
                    ? 0.36f
                    : Math.max(0.18f, (1f - targetCrossStartProgress) * 0.65f);
        float cross =
            Motion.smoothstep(
                Math.max(0f, Math.min(1f, (progress - targetCrossStartProgress) / span)));
        if (shader == null) {
          if (cross < 1f) {
            placeholderPaint.setAlpha(255);
            canvas.drawRoundRect(bounds, drawCorner, drawCorner, placeholderPaint);
          }
          if (cross > 0f) {
            updateShaderMatrix(targetBitmap, targetShader, targetTransform);
            targetPaint.setAlpha(Math.round(255f * cross));
            canvas.drawRoundRect(bounds, drawCorner, drawCorner, targetPaint);
          }
        } else {
          if (cross > 0f) {
            updateShaderMatrix(targetBitmap, targetShader, targetTransform);
            targetPaint.setAlpha(255);
            canvas.drawRoundRect(bounds, drawCorner, drawCorner, targetPaint);
          }
          if (cross < 1f) {
            int alpha = Math.round(255f * (1f - cross));
            if (alpha > 0) {
              updateShaderMatrix(bitmap, shader, transform);
              paint.setAlpha(alpha);
              canvas.drawRoundRect(bounds, drawCorner, drawCorner, paint);
            }
          }
        }
      } else if (fadeOutCroppedTile && towardViewer) {
        if (shader != null) {
          int alpha = Math.round(255f * (1f - Motion.smoothstep(Math.min(1f, progress / 0.65f))));
          if (alpha > 0) {
            updateShaderMatrix(bitmap, shader, transform);
            paint.setAlpha(alpha);
            float drawCorner = Math.max(0.01f, corner);
            canvas.drawRoundRect(bounds, drawCorner, drawCorner, paint);
          }
        }
      } else if (shader != null) {
        updateShaderMatrix(bitmap, shader, transform);
        paint.setAlpha(255);
        float drawCorner = Math.max(0.01f, corner);
        canvas.drawRoundRect(bounds, drawCorner, drawCorner, paint);
      }
    } else if (exitMedia == null) {
      int alpha =
          fadeOutCroppedTile && towardViewer
              ? Math.round(255f * (1f - Motion.smoothstep(Math.min(1f, progress / 0.65f))))
              : 255;
      if (alpha > 0) {
        placeholderPaint.setAlpha(alpha);
        float drawCorner = Math.max(0.01f, corner);
        canvas.drawRoundRect(bounds, drawCorner, drawCorner, placeholderPaint);
      }
    }
    if (saved != -1) canvas.restoreToCount(saved);
    if (translateSave != -1) canvas.restoreToCount(translateSave);
  }

  private void drawElevationShadow(Canvas canvas, float corner, float strength) {
    float outerSpread = shadowSpreadOuter * strength;
    float outerOffset = shadowOffsetOuter * strength;
    shadowBounds.set(
        bounds.left - outerSpread,
        bounds.top - outerSpread * .45f + outerOffset,
        bounds.right + outerSpread,
        bounds.bottom + outerSpread + outerOffset);
    shadowPaint.setColor(0x00000000);
    shadowPaint.setAlpha(Math.round(36 * strength));
    float outerCorner = corner + outerSpread * .55f;
    canvas.drawRoundRect(shadowBounds, outerCorner, outerCorner, shadowPaint);
  }

  private void updateShaderMatrix(Bitmap bmp, BitmapShader sh, Matrix m) {
    if (bmp == null || sh == null || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) {
      return;
    }
    float scale = Math.max(bounds.width() / bmp.getWidth(), bounds.height() / bmp.getHeight());
    m.setScale(scale, scale);
    m.postTranslate(
        bounds.centerX() - bmp.getWidth() * scale / 2f,
        bounds.centerY() - bmp.getHeight() * scale / 2f);
    sh.setLocalMatrix(m);
  }

  private static float mix(float a, float b, float t) {
    return a + (b - a) * t;
  }

  private void releaseVelocity() {
    if (velocityTracker != null) {
      velocityTracker.recycle();
      velocityTracker = null;
    }
  }

  private void captureCurrentFrameInto(RectF targetBounds, RectF targetClip) {
    if (!lastDrawnBounds.isEmpty()) {
      targetBounds.set(lastDrawnBounds);
      targetClip.set(lastDrawnClip.isEmpty() ? lastDrawnBounds : lastDrawnClip);
    } else if (!start.isEmpty() && !end.isEmpty()) {
      float t = progress;
      targetBounds.set(
          mix(start.left, end.left, t),
          mix(start.top, end.top, t),
          mix(start.right, end.right, t),
          mix(start.bottom, end.bottom, t));
      targetBounds.offset(driftX, driftY);
      targetClip.set(
          mix(startClip.left, endClip.left, t),
          mix(startClip.top, endClip.top, t),
          mix(startClip.right, endClip.right, t),
          mix(startClip.bottom, endClip.bottom, t));
      targetClip.offset(driftX, driftY);
    }
  }

  private void triggerDoubleTapZoom(float tapX, float tapY) {
    if (finished || onDoubleTapZoom == null) return;
    RectF currentBounds = new RectF();
    captureCurrentFrameInto(currentBounds, new RectF());
    float corner = lastDrawnCorner;
    float bg = currentBackdropFactor;
    float ch = currentChromeFactor;
    stopAnimator();
    deferLockRelease = true;
    try {
      cleanup(false, false);
      onDoubleTapZoom.onDoubleTap(currentBounds, corner, bg, ch, tapX, tapY);
    } finally {
      deferLockRelease = false;
      releaseRefreshLock();
    }
  }

  boolean touch(MotionEvent event) {
    if (!towardViewer || finished) return false;
    switch (event.getActionMasked()) {
      case MotionEvent.ACTION_DOWN:
        if (onDoubleTapZoom != null && lastTapUpTime > 0L) {
          long dt = event.getEventTime() - lastTapUpTime;
          float dxTap = event.getX() - lastTapX;
          float dyTap = event.getY() - lastTapY;
          lastTapUpTime = 0L;
          if (dt >= 0L
              && dt <= doubleTapTimeout
              && dxTap * dxTap + dyTap * dyTap <= doubleTapSlopSq) {
            tracking = false;
            dragging = false;
            releaseVelocity();
            if (pending != null) {
              queuedDoubleTap = true;
              queuedTapX = event.getX();
              queuedTapY = event.getY();
            } else {
              triggerDoubleTapZoom(event.getX(), event.getY());
            }
            return true;
          }
        }
        tracking = true;
        dragging = false;
        movedPastSlop = false;
        downX = event.getX();
        downY = event.getY();
        downTime = event.getEventTime();
        heldProgress = progress;
        releaseVelocity();
        velocityTracker = VelocityTracker.obtain();
        velocityTracker.addMovement(event);
        break;
      case MotionEvent.ACTION_MOVE:
        if (!tracking) break;
        if (velocityTracker != null) velocityTracker.addMovement(event);
        float dx = event.getX() - downX;
        float dy = event.getY() - downY;
        if (dx * dx + dy * dy > (float) slop * slop) movedPastSlop = true;
        if (!dragging && pending == null && dy > slop && dy > Math.abs(dx) * 1.2f) {
          stopAnimator();
          heldProgress = progress;
          dragging = true;
          captureCurrentFrameInto(grabBounds, grabClip);
          grabBackdrop = currentBackdropFactor;
          grabChrome = currentChromeFactor;
          grabCorner = lastDrawnCorner;
        }
        if (dragging && !grabBounds.isEmpty()) {
          float travel = Math.max(dragMinTravel, viewportHeight() * .30f);
          float travelY = Math.max(0f, dy - slop);
          float dismissP = Math.min(1f, travelY / travel);
          float scale = 1f - .24f * dismissP;
          float lateralBlend = Math.min(1f, travelY / Math.max(1f, slop * 2f));
          float moveX = dx * .78f * lateralBlend;
          float moveY = travelY * .85f;
          float cx = grabBounds.centerX();
          float cy = grabBounds.centerY();
          bounds.set(
              cx + (grabBounds.left - cx) * scale + moveX,
              cy + (grabBounds.top - cy) * scale + moveY,
              cx + (grabBounds.right - cx) * scale + moveX,
              cy + (grabBounds.bottom - cy) * scale + moveY);
          activeClip.set(
              cx + (grabClip.left - cx) * scale + moveX,
              cy + (grabClip.top - cy) * scale + moveY,
              cx + (grabClip.right - cx) * scale + moveX,
              cy + (grabClip.bottom - cy) * scale + moveY);
          float corner = mix(grabCorner, Math.max(radius, dismissCornerMax), dismissP);
          float nextBg = grabBackdrop * (1f - dismissP);
          float nextChrome = grabChrome * (1f - dismissP) * (1f - dismissP);
          float nextP = heldProgress * (1f - dismissP);
          applyVisualState(bounds, activeClip, corner, nextBg, nextChrome, nextP);
          if (dismissP >= 1f) {
            tracking = false;
            dragging = false;
            towardViewer = false;
            releaseVelocity();
            finish();
          }
        }
        break;
      case MotionEvent.ACTION_UP:
      case MotionEvent.ACTION_CANCEL:
        if (!tracking) break;
        float vx = 0f, vy = 0f;
        if (velocityTracker != null) {
          velocityTracker.addMovement(event);
          velocityTracker.computeCurrentVelocity(1000);
          vx = velocityTracker.getXVelocity();
          vy = velocityTracker.getYVelocity();
          releaseVelocity();
        }
        tracking = false;
        boolean wasDragging = dragging;
        if (event.getActionMasked() == MotionEvent.ACTION_UP
            && !wasDragging
            && !movedPastSlop
            && event.getEventTime() - downTime <= tapTimeout) {
          lastTapUpTime = event.getEventTime();
          lastTapX = event.getX();
          lastTapY = event.getY();
        }
        float dragDy = event.getY() - downY;
        boolean dismiss =
            event.getActionMasked() == MotionEvent.ACTION_UP
                && wasDragging
                && (dragDy > dismissDragThreshold || (dragDy > slop && vy > flingVelocity));
        dragging = false;
        if (dismiss) {
          postTouchFling = true;
          dismissFromCurrentFrame(vx, Math.max(0f, vy));
        } else if (pending != null) {
          // Pre-draw listener will launch the opening animation as soon as layout is ready.
        } else if (wasDragging) {
          postTouchFling = true;
          resumeOpenFromCurrentFrame(vx, vy);
        } else if (!animRunning && !finished) {
          if (customPath) resumeOpenFromCurrentFrame(0f, 0f);
          else settleStandard(true, scaledRemainingDuration(true), 0f);
        }
        break;
      default:
        break;
    }
    return true;
  }

  private void dismissFromCurrentFrame(float vx, float vy) {
    if (!towardViewer || finished) return;
    towardViewer = false;
    captureCurrentFrameInto(fromBounds, fromClip);
    fromCorner = lastDrawnCorner;
    fromBackdrop = currentBackdropFactor;
    fromChrome = currentChromeFactor;
    fromProgress = progress;
    customPath = true;
    driftX = 0f;
    driftY = 0f;
    if (onStartClosing != null) onStartClosing.run();
    if (pending != null || fromBounds.isEmpty()) {
      finish();
      return;
    }
    int millis = scaledRemainingDuration(false);
    settleCustom(false, millis, vx, vy);
  }

  private void resumeOpenFromCurrentFrame(float vx, float vy) {
    if (finished) return;
    towardViewer = true;
    captureCurrentFrameInto(fromBounds, fromClip);
    fromCorner = lastDrawnCorner;
    fromBackdrop = currentBackdropFactor;
    fromChrome = currentChromeFactor;
    fromProgress = progress;
    customPath = true;
    driftX = 0f;
    driftY = 0f;
    if (pending != null || fromBounds.isEmpty()) {
      finish();
      return;
    }
    int millis = scaledRemainingDuration(true);
    settleCustom(true, millis, vx * .35f, vy * .35f);
  }

  private int scaledRemainingDuration(boolean opening) {
    float distance = Math.abs((opening ? 1f : 0f) - progress);
    int base = Math.round(150 + 150 * distance);
    if (settings != null) return Math.min(duration, settings.duration(base));
    return Math.round(Math.min(duration, base));
  }

  private void settleCustom(boolean opening, int millis, float vx, float vy) {
    stopAnimator();
    if (millis <= 0) {
      finish();
      return;
    }
    int vw = viewportWidth();
    int vh = viewportHeight();
    animCustom = true;
    animDurationMs = millis;
    animVx = vx;
    animVy = vy;
    animMaxDriftX = vw * .09f;
    animMaxDriftY = vh * .12f;
    animInitialSlope = 0f;
    startAnimator(millis);
  }

  private void settleStandard(boolean opening, int millis, float dragVelocityY) {
    stopAnimator();
    float target = opening ? 1f : 0f;
    float dist = target - progress;
    if (millis <= 0 || Math.abs(dist) < .001f) {
      finish();
      return;
    }
    int vw = viewportWidth();
    int vh = viewportHeight();
    float durationSec = millis / 1000f;
    float launch = 0f;
    if (dragVelocityY != 0f) {
      float travel = Math.max(dragMinTravel, vh * .30f);
      float progressRate = -dragVelocityY / travel;
      float slope = progressRate * durationSec / dist;
      launch = Math.max(0f, Math.min(2.5f, slope));
    }
    animCustom = false;
    animDurationMs = millis;
    animFrom = progress;
    animDist = dist;
    animVx = !opening ? releaseVelocityX : 0f;
    animVy = !opening ? Math.max(0f, releaseVelocityY) : 0f;
    animMaxDriftX = vw * .08f;
    animMaxDriftY = vh * .11f;
    animInitialSlope = launch;
    startAnimator(millis);
  }

  private void startAnimator(int millis) {
    animStartNanos = System.nanoTime();
    animRunning = true;
    syncMotionOffsetElapsed(0f);
    ensureRefreshLock();
    if (postTouchFling && refreshLock != null && refreshLockHeld) {
      refreshLock.startFling(this, viewer);
    }
    ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
    a.setDuration(millis);
    a.setInterpolator(null);
    a.addUpdateListener(
        v -> {
          if (anim == a && animRunning) {
            stepAnimation(System.nanoTime());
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
            if (anim != a) return;
            anim = null;
            animRunning = false;
            if (!canceled) finish();
          }
        });
    anim = a;
    a.start();
  }

  private void stepAnimation(long frameTimeNanos) {
    if (!animRunning) return;
    float elapsedMs = Math.max(0f, (frameTimeNanos - animStartNanos) * 1e-6f);
    float rawFrac = animDurationMs > 0 ? Math.min(1f, elapsedMs / animDurationMs) : 1f;
    if (rawFrac >= 1f) {
      finish();
      return;
    }
    syncMotionOffsetElapsed(elapsedMs);
    ensureRefreshLock();
    if (refreshLock != null && refreshLockHeld) refreshLock.pulse(this, viewer);
    float durationSec = animDurationMs / 1000f;
    driftX = Motion.momentumDrift(rawFrac, animVx, durationSec, animMaxDriftX);
    driftY = Motion.momentumDrift(rawFrac, animVy, durationSec, animMaxDriftY);
    if (animCustom) {
      updateCustom(Motion.EMPHASIZED.getInterpolation(rawFrac));
    } else if (animInitialSlope > .05f) {
      float s = rawFrac;
      float eased = s * s * (3f - 2f * s) + animInitialSlope * s * (1f - s) * (1f - s);
      updateStandard(Math.max(0f, Math.min(1f, animFrom + animDist * eased)));
    } else {
      float eased = Motion.EMPHASIZED.getInterpolation(rawFrac);
      updateStandard(animFrom + animDist * eased);
    }
  }

  private void stopAnimator() {
    animRunning = false;
    if (anim != null) {
      ValueAnimator a = anim;
      anim = null;
      a.removeAllListeners();
      a.cancel();
    }
  }

  void returnToTile() {
    returnToTile(0f, 0f);
  }

  private void returnToTile(float dragVelocityX, float dragVelocityY) {
    if (!towardViewer || finished) return;
    towardViewer = false;
    releaseVelocityX = dragVelocityX;
    releaseVelocityY = dragVelocityY;
    if (onStartClosing != null) onStartClosing.run();
    if (pending != null) {
      finish();
      return;
    }
    if (customPath || dragging) {
      if (dragging) postTouchFling = true;
      dragging = false;
      tracking = false;
      captureCurrentFrameInto(fromBounds, fromClip);
      fromCorner = lastDrawnCorner;
      fromBackdrop = currentBackdropFactor;
      fromChrome = currentChromeFactor;
      fromProgress = progress;
      customPath = true;
      settleCustom(false, scaledRemainingDuration(false), dragVelocityX, dragVelocityY);
    } else {
      settleStandard(false, scaledRemainingDuration(false), dragVelocityY);
    }
  }

  void cancel() {
    cancel(true);
  }

  void cancel(boolean restoreTile) {
    if (finished) return;
    stopAnimator();
    cleanup(restoreTile);
  }

  private void finish() {
    if (finished) return;
    driftX = 0f;
    driftY = 0f;
    if (customPath) updateCustom(1f);
    else updateStandard(towardViewer ? 1f : 0f);
    cleanup(true);
    complete.accept(towardViewer);
  }

  private void releaseRefreshLock() {
    if (refreshLock != null && refreshLockHeld) {
      refreshLockHeld = false;
      refreshLock.release(this);
    }
  }

  private void cleanup(boolean restoreTile) {
    cleanup(restoreTile, true);
  }

  private void cleanup(boolean restoreTile, boolean releaseLock) {
    stopAnimator();
    if (releaseLock) releaseRefreshLock();
    finished = true;
    releaseVelocity();
    if (pending != null) {
      pending.removeListener();
      pending = null;
    }
    viewer.removeView(this);
    if (restoreTile && isTileBound()) tile.setVisibility(VISIBLE);
    media.setVisibility(VISIBLE);
    viewer.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
  }

  @Override
  protected void onDetachedFromWindow() {
    if (!deferLockRelease) releaseRefreshLock();
    super.onDetachedFromWindow();
  }
}
