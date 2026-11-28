package dev.rosper.gallery;

import android.graphics.*;
import android.os.Bundle;
import android.view.*;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.SeekBar;
import androidx.recyclerview.widget.RecyclerView;
import com.google.android.material.appbar.AppBarLayout;
import java.util.List;

/** A right-edge handle with its own touch target, independent of grid paging gestures. */
final class ScrollHandle extends View {
  private final MainActivity a;
  private Timeline timeline;
  private final AppBarLayout header;
  private final View stage;
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Rect hit = new Rect();
  private final Runnable fade = this::fade;
  private boolean dragging;
  private float grab, dragTop, fraction;
  private final RecyclerView.OnScrollListener listener =
      new RecyclerView.OnScrollListener() {
        @Override
        public void onScrolled(RecyclerView v, int dx, int dy) {
          if (dy != 0 || a.settings.pinnedScrollbar()) reveal();
          else updateThumb();
        }

        @Override
        public void onScrollStateChanged(RecyclerView v, int state) {
          if (state == RecyclerView.SCROLL_STATE_IDLE) scheduleFade();
          else reveal();
        }
      };

  ScrollHandle(MainActivity a, AppBarLayout header, View stage) {
    super(a);
    this.a = a;
    this.header = header;
    this.stage = stage;
    setContentDescription("Scroll through gallery");
    setFocusable(true);
    setAlpha(0);
    header.addOnOffsetChangedListener(
        (AppBarLayout.OnOffsetChangedListener) (bar, offset) -> updateThumb());
  }

  private boolean usable() {
    return timeline != null
        && getVisibility() == VISIBLE
        && stage.getVisibility() == VISIBLE
        && timeline.view.getVisibility() == VISIBLE
        && timeline.view.getWidth() > 0
        && timeline.scrollDistance() > 0;
  }

  private float trackTop() {
    return dragging ? dragTop : Math.max(0, stage.getTop()) + a.dp(4);
  }

  private float thumbHeight() {
    return Math.min(a.dp(56), Math.max(0, getHeight() - a.dp(4) - trackTop()));
  }

  private float travel() {
    return Math.max(1, getHeight() - a.dp(4) - trackTop() - thumbHeight());
  }

  private float thumbTop() {
    return trackTop() + travel() * (dragging ? fraction : timeline.scrollFraction());
  }

  private void reveal() {
    if (!usable()) return;
    animate().cancel();
    setAlpha(1);
    updateThumb();
    scheduleFade();
  }

  private void scheduleFade() {
    removeCallbacks(fade);
    if (timeline != null
        && !dragging
        && !a.settings.pinnedScrollbar()
        && !isFocused()
        && timeline.view.getScrollState() == RecyclerView.SCROLL_STATE_IDLE)
      postDelayed(fade, 1000);
  }

  private void fade() {
    if (dragging || a.settings.pinnedScrollbar()) return;
    setSystemGestureExclusionRects(List.of());
    animate().alpha(0).setDuration(a.settings.duration(200)).start();
  }

  void attach(Timeline next) {
    if (timeline != next) {
      if (dragging) endDrag();
      if (timeline != null) timeline.view.removeOnScrollListener(listener);
      timeline = next;
      if (timeline != null) timeline.view.addOnScrollListener(listener);
    }
    boolean enabled = next != null;
    setVisibility(enabled ? VISIBLE : GONE);
    animate().cancel();
    removeCallbacks(fade);
    setAlpha(enabled && a.settings.pinnedScrollbar() ? 1 : 0);
    updateThumb();
  }

  @Override
  protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
    super.onLayout(changed, left, top, right, bottom);
    updateThumb();
  }

  private void updateThumb() {
    invalidate();
    if (getAlpha() < 1 || !usable()) {
      if (!getSystemGestureExclusionRects().isEmpty()) setSystemGestureExclusionRects(List.of());
      return;
    }
    float top = thumbTop();
    int hitTop = Math.max(0, (int) top - a.dp(4));
    int hitBottom = Math.min(getHeight(), (int) Math.ceil(top + thumbHeight()) + a.dp(4));
    if (hit.top == hitTop
        && hit.bottom == hitBottom
        && hit.right == getWidth()
        && !getSystemGestureExclusionRects().isEmpty()) return;
    hit.set(0, hitTop, getWidth(), hitBottom);
    setSystemGestureExclusionRects(List.of(new Rect(hit)));
  }

  @Override
  protected void onDraw(Canvas c) {
    if (!usable()) return;
    float top = thumbTop(), bottom = top + thumbHeight();
    float right = getWidth() - a.dp(3), left = right - a.dp(dragging ? 16 : 12);
    paint.setColor(a.color(R.color.primary));
    c.drawRoundRect(left, top, right, bottom, a.dp(8), a.dp(8), paint);
    paint.setColor(a.color(R.color.on_primary));
    float midX = (left + right) / 2, midY = (top + bottom) / 2;
    for (int n = -1; n <= 1; n++) c.drawCircle(midX, midY + n * a.dp(4), a.dp(1), paint);
  }

  @Override
  public boolean onTouchEvent(MotionEvent event) {
    float y = event.getY();
    switch (event.getActionMasked()) {
      case MotionEvent.ACTION_DOWN:
        if (!usable() || y < trackTop()) return false;
        float top = thumbTop();
        boolean onThumb =
            getAlpha() > .05f && y >= top - a.dp(8) && y <= top + thumbHeight() + a.dp(8);
        if (!onThumb && event.getX() < getWidth() - a.dp(12)) return false;
        timeline.view.stopScroll();
        dragTop = trackTop();
        fraction = timeline.scrollFraction();
        grab = onThumb ? y - top : thumbHeight() * .5f;
        dragging = true;
        getParent().requestDisallowInterceptTouchEvent(true);
        header.setExpanded(false, false);
        reveal();
        if (!onThumb) move(y);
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
    updateThumb();
  }

  private void endDrag() {
    dragging = false;
    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
    updateThumb();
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
    if (focused) reveal();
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
      timeline.scrollToFraction(Math.max(0, Math.min(1, current)));
      reveal();
      return true;
    }
    return super.performAccessibilityAction(action, args);
  }
}
