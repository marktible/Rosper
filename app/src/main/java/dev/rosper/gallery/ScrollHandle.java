package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.graphics.*;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.*;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.recyclerview.widget.RecyclerView;
import com.google.android.material.appbar.AppBarLayout;
import java.util.Collections;
import java.util.List;

/** A right-edge handle with its own touch target, independent of grid paging gestures. */
@SuppressLint("ViewConstructor")
final class ScrollHandle extends View {
  private static final long EXCLUSION_THROTTLE_MS = 120L;
  private final MainActivity a;
  private Timeline timeline;
  private final AppBarLayout header;
  private final View stage;
  private TextView bubble;
  private String lastBubbleText = "";
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Rect hit = new Rect();
  private final List<Rect> exclusionRects = Collections.singletonList(hit);
  private final Runnable fade = this::fade;
  private final int dp1, dp3, dp4, dp6, dp8, dp12, dp18, dp24, dp56;
  private final int primaryColor, onPrimaryColor;
  private boolean dragging, revealed, fadingOut, hasExclusion, refreshLockHeld, postDragFading;
  private int bubbleAnimGen;
  private float grab, dragTop, fraction, dragVisual;
  private long lastExclusionUpdateMs;
  private ValueAnimator widthAnimator;
  private final RecyclerView.OnScrollListener listener =
      new RecyclerView.OnScrollListener() {
        @Override
        public void onScrolled(RecyclerView v, int dx, int dy) {
          if (dy != 0 || a.settings.pinnedScrollbar()) reveal(false);
          else invalidateThumb(false);
        }

        @Override
        public void onScrollStateChanged(RecyclerView v, int state) {
          if (state == RecyclerView.SCROLL_STATE_IDLE) {
            updateExclusion(true);
            scheduleFade();
          } else {
            reveal(false);
          }
        }
      };

  ScrollHandle(MainActivity a, AppBarLayout header, View stage) {
    super(a);
    DisplayRefresh.requestHighFrameRate(this);
    this.a = a;
    this.header = header;
    this.stage = stage;
    dp1 = a.dp(1);
    dp3 = a.dp(3);
    dp4 = a.dp(4);
    dp6 = a.dp(6);
    dp8 = a.dp(8);
    dp12 = a.dp(12);
    dp18 = a.dp(18);
    dp24 = a.dp(24);
    dp56 = a.dp(56);
    primaryColor = a.color(R.color.primary);
    onPrimaryColor = a.color(R.color.on_primary);
    setContentDescription("Scroll through gallery");
    setFocusable(false);
    setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    setAlpha(0f);
    header.addOnOffsetChangedListener(
        (AppBarLayout.OnOffsetChangedListener)
            (bar, offset) -> {
              if (dragging) {
                float currentTop =
                    (stage.getVisibility() == VISIBLE
                            ? Math.max(0, stage.getTop())
                            : Math.max(0, header.getBottom()))
                        + dp4;
                if (currentTop < dragTop) dragTop = currentTop;
              }
              invalidateThumb(false);
            });
  }

  private void syncA11yFocusability() {
    boolean accessible = revealed && usable();
    if (isFocusable() != accessible) setFocusable(accessible);
    int mode =
        accessible ? IMPORTANT_FOR_ACCESSIBILITY_AUTO : IMPORTANT_FOR_ACCESSIBILITY_NO;
    if (getImportantForAccessibility() != mode) setImportantForAccessibility(mode);
  }

  private void updateRefreshLock() {
    boolean active = dragging || widthAnimator != null || postDragFading;
    if (active && (!refreshLockHeld || !a.motionRefreshLock.hasHolder(this))) {
      refreshLockHeld = true;
      a.motionRefreshLock.acquire(this, this);
    } else if (!active && refreshLockHeld) {
      refreshLockHeld = false;
      a.motionRefreshLock.release(this);
    }
  }

  void setBubble(TextView bubble) {
    this.bubble = bubble;
    DisplayRefresh.requestHighFrameRate(bubble);
  }

  private boolean isRtl() {
    return getLayoutDirection() == LAYOUT_DIRECTION_RTL;
  }

  private float slideOffset() {
    return isRtl() ? -dp6 : dp6;
  }

  private void resetBubbleImmediately() {
    bubbleAnimGen++;
    lastBubbleText = "";
    postDragFading = false;
    if (bubble != null) {
      bubble.animate().setListener(null).setUpdateListener(null).cancel();
      bubble.setAlpha(0f);
      bubble.setVisibility(INVISIBLE);
    }
  }

  private void updateBubble(boolean visible) {
    if (bubble == null) return;
    if (!visible || timeline == null || !usable()) {
      lastBubbleText = "";
      if (bubble.getVisibility() == VISIBLE) {
        int gen = ++bubbleAnimGen;
        bubble.animate().setListener(null).setUpdateListener(null).cancel();
        int dur = a.settings.duration(170);
        if (dur == 0) {
          postDragFading = false;
          bubble.setAlpha(0f);
          bubble.setVisibility(INVISIBLE);
          updateRefreshLock();
        } else {
          postDragFading = true;
          updateRefreshLock();
          bubble
              .animate()
              .alpha(0f)
              .scaleX(.92f)
              .scaleY(.92f)
              .setDuration(dur)
              .setInterpolator(Motion.DECELERATE)
              .setUpdateListener(
                  v -> {
                    if (bubbleAnimGen == gen && refreshLockHeld) {
                      a.motionRefreshLock.pulse(ScrollHandle.this, ScrollHandle.this);
                    }
                  })
              .setListener(
                  new AnimatorListenerAdapter() {
                    private boolean handled;

                    private void done(boolean canceled) {
                      if (handled || bubbleAnimGen != gen) return;
                      handled = true;
                      bubble.animate().setListener(null).setUpdateListener(null);
                      postDragFading = false;
                      if (!canceled && !dragging) bubble.setVisibility(INVISIBLE);
                      updateRefreshLock();
                    }

                    @Override
                    public void onAnimationCancel(Animator animation) {
                      done(true);
                    }

                    @Override
                    public void onAnimationEnd(Animator animation) {
                      done(false);
                    }
                  })
              .start();
        }
      } else if (postDragFading) {
        postDragFading = false;
        updateRefreshLock();
      }
      return;
    }
    if (postDragFading) {
      bubbleAnimGen++;
      bubble.animate().setListener(null).setUpdateListener(null).cancel();
      postDragFading = false;
      updateRefreshLock();
    }
    String label = timeline.sectionLabelAt(fraction);
    if (label.isEmpty()) {
      bubbleAnimGen++;
      bubble.animate().setListener(null).setUpdateListener(null).cancel();
      if (bubble.getVisibility() == VISIBLE) bubble.setVisibility(INVISIBLE);
      return;
    }
    boolean changed = !label.equals(lastBubbleText);
    if (changed) {
      if (!lastBubbleText.isEmpty()) a.haptic(this, HapticFeedbackConstants.CLOCK_TICK);
      lastBubbleText = label;
      bubble.setText(label);
    }
    float topTrack = trackTop();
    float height = thumbHeight(topTrack);
    float thumbMid = topTrack + travel(topTrack, height) * fraction + height * .5f;
    float bubbleHeight = bubble.getHeight() > 0 ? bubble.getHeight() : a.dp(36);
    float y =
        Math.max(
            topTrack, Math.min(getHeight() - dp4 - bubbleHeight, thumbMid - bubbleHeight * .5f));
    bubble.setTranslationY(y);
    if (bubble.getVisibility() != VISIBLE || bubble.getAlpha() < .99f) {
      bubbleAnimGen++;
      bubble.animate().setListener(null).setUpdateListener(null).cancel();
      bubble.setVisibility(VISIBLE);
      int dur = a.settings.duration(150);
      if (dur == 0) {
        bubble.setAlpha(1f);
        bubble.setScaleX(1f);
        bubble.setScaleY(1f);
      } else {
        if (bubble.getAlpha() <= .05f) {
          bubble.setScaleX(.92f);
          bubble.setScaleY(.92f);
        }
        bubble
            .animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(dur)
            .setInterpolator(Motion.EMPHASIZED_DECELERATE)
            .start();
      }
    }
  }

  private boolean usable() {
    return timeline != null
        && getVisibility() == VISIBLE
        && timeline.view.isShown()
        && timeline.view.getWidth() > 0
        && timeline.scrollDistance() > 0;
  }

  private float trackTop() {
    if (dragging) return dragTop;
    return (stage.getVisibility() == VISIBLE
            ? Math.max(0, stage.getTop())
            : Math.max(0, header.getBottom()))
        + dp4;
  }

  private float thumbHeight(float topTrack) {
    return Math.min(dp56, Math.max(0, getHeight() - dp4 - topTrack));
  }

  private float thumbHeight() {
    return thumbHeight(trackTop());
  }

  private float travel(float topTrack, float height) {
    return Math.max(1, getHeight() - dp4 - topTrack - height);
  }

  private float travel() {
    float topTrack = trackTop();
    return travel(topTrack, thumbHeight(topTrack));
  }

  private float thumbTop() {
    float topTrack = trackTop();
    float height = thumbHeight(topTrack);
    return topTrack + travel(topTrack, height) * (dragging ? fraction : timeline.scrollFraction());
  }

  private void reveal(boolean forceExclusion) {
    if (!usable()) return;
    removeCallbacks(fade);
    if (!revealed || fadingOut || getAlpha() < 1f) {
      boolean wasHidden = !revealed && getAlpha() <= .02f;
      fadingOut = false;
      revealed = true;
      animate().cancel();
      int dur = dragging ? 0 : a.settings.duration(140);
      if (dur == 0) {
        setAlpha(1f);
        setTranslationX(0f);
      } else {
        if (wasHidden) setTranslationX(slideOffset());
        animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(dur)
            .setInterpolator(Motion.EMPHASIZED_DECELERATE)
            .start();
      }
      forceExclusion = true;
    }
    syncA11yFocusability();
    invalidateThumb(forceExclusion);
    if (!dragging && timeline.view.getScrollState() == RecyclerView.SCROLL_STATE_IDLE) {
      scheduleFade();
    }
  }

  private void scheduleFade() {
    removeCallbacks(fade);
    if (timeline != null
        && !dragging
        && !a.settings.pinnedScrollbar()
        && !isFocused()
        && timeline.view.getScrollState() == RecyclerView.SCROLL_STATE_IDLE) {
      postDelayed(fade, 1000);
    }
  }

  private void fade() {
    if (dragging || a.settings.pinnedScrollbar()) return;
    clearExclusion();
    revealed = false;
    syncA11yFocusability();
    int dur = a.settings.duration(210);
    if (dur == 0) {
      fadingOut = false;
      setAlpha(0f);
      setTranslationX(0f);
    } else {
      fadingOut = true;
      animate()
          .alpha(0f)
          .translationX(slideOffset())
          .setDuration(dur)
          .setInterpolator(Motion.DECELERATE)
          .withEndAction(() -> fadingOut = false)
          .start();
    }
  }

  private void animateWidth(float target) {
    if (widthAnimator != null) {
      widthAnimator.removeAllListeners();
      widthAnimator.cancel();
      widthAnimator = null;
    }
    int dur = a.settings.duration(140);
    if (dur == 0 || Math.abs(dragVisual - target) < .001f) {
      dragVisual = target;
      updateRefreshLock();
      invalidate();
      return;
    }
    ValueAnimator anim = ValueAnimator.ofFloat(dragVisual, target);
    anim.setDuration(dur);
    anim.setInterpolator(Motion.EMPHASIZED);
    anim.addUpdateListener(
        animation -> {
          dragVisual = (float) animation.getAnimatedValue();
          if (refreshLockHeld) a.motionRefreshLock.pulse(this, this);
          invalidate();
        });
    anim.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationEnd(Animator animation) {
            if (widthAnimator != anim) return;
            widthAnimator = null;
            updateRefreshLock();
          }
        });
    widthAnimator = anim;
    updateRefreshLock();
    anim.start();
  }

  void attach(Timeline next) {
    if (timeline != next) {
      if (dragging) endDrag();
      if (timeline != null) timeline.view.removeOnScrollListener(listener);
      timeline = next;
      if (timeline != null) timeline.view.addOnScrollListener(listener);
    }
    boolean enabled = next != null;
    int vis = enabled ? VISIBLE : GONE;
    if (getVisibility() != vis) setVisibility(vis);
    animate().cancel();
    if (widthAnimator != null) {
      widthAnimator.removeAllListeners();
      widthAnimator.cancel();
      widthAnimator = null;
    }
    dragVisual = 0f;
    resetBubbleImmediately();
    updateRefreshLock();
    removeCallbacks(fade);
    boolean pinned = enabled && a.settings.pinnedScrollbar();
    revealed = pinned;
    fadingOut = false;
    setAlpha(pinned ? 1f : 0f);
    setTranslationX(0f);
    syncA11yFocusability();
    invalidateThumb(true);
  }

  @Override
  protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
    super.onLayout(changed, left, top, right, bottom);
    invalidateThumb(true);
  }

  @Override
  protected void onDetachedFromWindow() {
    removeCallbacks(fade);
    animate().cancel();
    if (widthAnimator != null) {
      widthAnimator.removeAllListeners();
      widthAnimator.cancel();
      widthAnimator = null;
    }
    resetBubbleImmediately();
    dragging = false;
    updateRefreshLock();
    super.onDetachedFromWindow();
  }

  static boolean shouldUpdateExclusionDuringScroll(
      boolean forceExclusion, boolean dragging, int scrollState) {
    return forceExclusion || (!dragging && scrollState != RecyclerView.SCROLL_STATE_SETTLING);
  }

  private void invalidateThumb(boolean forceExclusion) {
    if (revealed || fadingOut || getAlpha() > 0f) {
      invalidate();
    }
    if (!revealed || !usable()) {
      clearExclusion();
      return;
    }
    if (forceExclusion) {
      updateExclusion(true);
    } else if (shouldUpdateExclusionDuringScroll(
        false, dragging, timeline.view.getScrollState())) {
      long now = SystemClock.uptimeMillis();
      if (!hasExclusion || now - lastExclusionUpdateMs >= EXCLUSION_THROTTLE_MS) {
        updateExclusion(false);
      }
    }
  }

  private void updateExclusion(boolean exact) {
    if (!revealed || !usable()) {
      clearExclusion();
      return;
    }
    float topTrack = trackTop();
    float height = thumbHeight(topTrack);
    float top =
        topTrack + travel(topTrack, height) * (dragging ? fraction : timeline.scrollFraction());
    int hitTop = Math.max(0, (int) top - dp4);
    int hitBottom = Math.min(getHeight(), (int) Math.ceil(top + height) + dp4);
    if (hasExclusion
        && hit.right == getWidth()
        && (exact
            ? (hit.top == hitTop && hit.bottom == hitBottom)
            : Math.abs(hit.top - hitTop) < dp24)) {
      return;
    }
    hit.set(0, hitTop, getWidth(), hitBottom);
    hasExclusion = true;
    lastExclusionUpdateMs = SystemClock.uptimeMillis();
    setSystemGestureExclusionRects(exclusionRects);
  }

  private void clearExclusion() {
    if (hasExclusion) {
      hasExclusion = false;
      hit.setEmpty();
      setSystemGestureExclusionRects(List.of());
    }
  }

  @Override
  protected void onDraw(Canvas c) {
    if (!usable()) return;
    float topTrack = trackTop();
    float height = thumbHeight(topTrack);
    float top =
        topTrack + travel(topTrack, height) * (dragging ? fraction : timeline.scrollFraction());
    float extraH = dp6 * .5f * dragVisual;
    float drawTop = Math.max(topTrack, top - extraH);
    float drawBottom = Math.min(getHeight() - dp4, top + height + extraH);
    float width = dp12 + (dp18 - dp12) * dragVisual;
    float left, right;
    if (isRtl()) {
      left = dp3;
      right = left + width;
    } else {
      right = getWidth() - dp3;
      left = right - width;
    }
    float radius = Math.min(dp8 + dp1 * dragVisual, width * .5f);
    paint.setColor(primaryColor);
    c.drawRoundRect(left, drawTop, right, drawBottom, radius, radius, paint);
    paint.setColor(onPrimaryColor);
    float midX = (left + right) * .5f;
    float midY = (drawTop + drawBottom) * .5f;
    c.drawCircle(midX, midY - dp4, dp1, paint);
    c.drawCircle(midX, midY, dp1, paint);
    c.drawCircle(midX, midY + dp4, dp1, paint);
  }

  @Override
  public boolean onTouchEvent(MotionEvent event) {
    float y = event.getY();
    switch (event.getActionMasked()) {
      case MotionEvent.ACTION_DOWN:
        if (!usable() || y < trackTop()) return false;
        float top = thumbTop();
        float height = thumbHeight();
        boolean onThumb = getAlpha() > .05f && y >= top - dp8 && y <= top + height + dp8;
        boolean nearEdge = isRtl() ? event.getX() <= dp12 : event.getX() >= getWidth() - dp12;
        if (!onThumb && !nearEdge) return false;
        timeline.view.stopScroll();
        dragTop = trackTop();
        fraction = timeline.scrollFraction();
        grab = onThumb ? y - top : height * .5f;
        dragging = true;
        updateRefreshLock();
        getParent().requestDisallowInterceptTouchEvent(true);
        header.setExpanded(false, false);
        animateWidth(1f);
        reveal(false);
        if (!onThumb) move(y);
        else updateBubble(true);
        return true;
      case MotionEvent.ACTION_MOVE:
        if (dragging) move(y);
        return dragging;
      case MotionEvent.ACTION_UP:
        if (!dragging) return false;
        move(y);
        performClick();
        endDrag();
        return true;
      case MotionEvent.ACTION_CANCEL:
        endDrag();
        return true;
      default:
        return dragging;
    }
  }

  private void move(float y) {
    fraction = Math.max(0, Math.min(1, (y - trackTop() - grab) / travel()));
    timeline.scrollToFraction(fraction);
    if (refreshLockHeld) a.motionRefreshLock.pulse(this, this);
    updateBubble(true);
    invalidate();
  }

  private void endDrag() {
    boolean wasDragging = dragging;
    dragging = false;
    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
    animateWidth(0f);
    updateBubble(false);
    updateRefreshLock();
    if (wasDragging && refreshLockHeld) {
      a.motionRefreshLock.startFling(this, this);
    }
    invalidateThumb(true);
    scheduleFade();
  }

  @Override
  public boolean performClick() {
    super.performClick();
    return true;
  }

  @Override
  protected void onFocusChanged(boolean focused, int direction, Rect prior) {
    super.onFocusChanged(focused, direction, prior);
    if (focused) reveal(true);
    else scheduleFade();
  }

  @Override
  public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
    super.onInitializeAccessibilityNodeInfo(info);
    info.setClassName(SeekBar.class.getName());
    info.setEnabled(usable());
    if (!usable()) return;
    info.setScrollable(true);
    info.setRangeInfo(
        AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
            0,
            100,
            timeline.scrollFraction() * 100));
    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS);
    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
  }

  @Override
  public boolean performAccessibilityAction(int action, Bundle args) {
    if (usable()) {
      float current = timeline.scrollFraction();
      if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) current += .1f;
      else if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) current -= .1f;
      else if (action == android.R.id.accessibilityActionSetProgress && args != null)
        current = args.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE) / 100f;
      else return super.performAccessibilityAction(action, args);
      header.setExpanded(false, false);
      float target = Math.max(0, Math.min(1, current));
      timeline.scrollToFraction(target);
      String section = timeline.sectionLabelAt(target);
      if (!section.isEmpty()) androidx.core.view.ViewCompat.setStateDescription(this, section);
      reveal(true);
      return true;
    }
    return super.performAccessibilityAction(action, args);
  }
}
