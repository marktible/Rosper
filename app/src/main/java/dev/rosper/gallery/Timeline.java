package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import androidx.core.view.ViewCompat;
import androidx.recyclerview.widget.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Future;

final class Timeline extends RecyclerView.Adapter<Timeline.Holder> {
  record TrashBanner(
      String summary,
      String policy,
      int expiredCount,
      String expiredSize,
      boolean showEnableSilent) {}

  record Row(
      String title,
      String subtitle,
      Library.Stack stack,
      boolean album,
      TrashBanner banner,
      String expiryShort,
      boolean expiryUrgent) {
    Row(String title, String subtitle, Library.Stack stack, boolean album) {
      this(title, subtitle, stack, album, null, "", false);
    }
  }

  private static final Typeface HEADING_TYPEFACE =
      Typeface.create("sans-serif-medium", Typeface.NORMAL);
  private static final int URGENT_BADGE_COLOR = 0xd9b3261e;
  private static final int NORMAL_BADGE_COLOR = 0xb8221c18;
  private static Locale cachedLocale;
  private static DateTimeFormatter cachedPast, cachedRecent, cachedMonth;

  private final MainActivity a;
  private final Images images;
  private final List<Row> rows = new ArrayList<>();
  final RecyclerView view;
  private final GridLayoutManager layout;
  private final int pad1, pad2, pad3, pad5, pad6, pad7, pad8, pad12, pad14, pad20, pad22;
  private final int badgeRadius,
      checkRadius,
      checkSize,
      checkMargin,
      badgeMargin,
      favSize,
      autoScrollEdge;
  private final int inkColor, mutedColor, tileColor, primaryColor, onPrimaryColor, selectedColor;
  private int currentTileRadius, currentTilePad, appearanceVersion, boundEdge;
  private final ViewOutlineProvider tileOutline;
  private Holder bannerMeasureHolder;
  private DefaultItemAnimator removalAnimator;
  private final Runnable detachAnimator = this::detachAnimatorWhenIdle;
  private final ScaleGestureDetector gridPinch;
  private float pinchAccum = 1f;
  private boolean pinchingGrid;
  private boolean dragSelecting, dragSelectTarget, flingLockHeld;
  private final Object flingLockToken = new Object();
  private ValueAnimator flingAnimator;
  private long flingLastNanos;
  private float flingVelocityY, flingRemainderY;
  private int dragSelectAnchor = RecyclerView.NO_POSITION;
  private int dragSelectLast = RecyclerView.NO_POSITION;
  private HashSet<android.net.Uri> dragSelectBase;
  private float dragSelectX, dragSelectY;
  private final Runnable dragAutoScroll = this::stepDragAutoScroll;
  private int columns;
  private int[] rowPositions = {}, rowTops = {};
  private int rowCount, extent, measuredWidth = -1, headingHeight = -1;
  private boolean albumGrid, trashGrid;

  Timeline(MainActivity a, Images images) {
    this(a, images, null);
  }

  Timeline(MainActivity a, Images images, RecyclerView.RecycledViewPool sharedPool) {
    this.a = a;
    this.images = images;
    pad1 = a.dp(1);
    pad2 = a.dp(2);
    pad3 = a.dp(3);
    pad5 = a.dp(5);
    pad6 = a.dp(6);
    pad7 = a.dp(7);
    pad8 = a.dp(8);
    pad12 = a.dp(12);
    pad14 = a.dp(14);
    pad20 = a.dp(20);
    pad22 = a.dp(22);
    currentTileRadius = a.dp(a.settings.tileCornerRadiusDp());
    currentTilePad = a.dp(a.settings.tilePaddingDp());
    badgeRadius = a.dp(10);
    checkRadius = a.dp(16);
    checkSize = a.dp(25);
    checkMargin = a.dp(5);
    badgeMargin = a.dp(6);
    favSize = a.dp(20);
    autoScrollEdge = a.dp(56);
    inkColor = a.color(R.color.ink);
    mutedColor = a.color(R.color.muted);
    tileColor = a.color(R.color.tile);
    primaryColor = a.color(R.color.primary);
    onPrimaryColor = a.color(R.color.on_primary);
    selectedColor = a.color(R.color.selected);
    tileOutline =
        new ViewOutlineProvider() {
          @Override
          public void getOutline(View v, Outline outline) {
            outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), currentTileRadius);
          }
        };
    view = new RecyclerView(a);
    DisplayRefresh.requestHighFrameRate(view);
    gridPinch =
        new ScaleGestureDetector(
            a,
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
              @Override
              public boolean onScaleBegin(ScaleGestureDetector d) {
                if (albumGrid || trashGrid || a.selecting() || rows.size() <= 1) return false;
                pinchingGrid = true;
                pinchAccum = 1f;
                return true;
              }

              @Override
              public boolean onScale(ScaleGestureDetector d) {
                if (!pinchingGrid) return false;
                pinchAccum *= d.getScaleFactor();
                if (pinchAccum >= 1.24f || pinchAccum <= 0.80f) {
                  boolean zoomIn = pinchAccum >= 1.24f;
                  pinchAccum = 1f;
                  int widthDp = a.getResources().getConfiguration().screenWidthDp;
                  if (a.settings.stepGridDensity(zoomIn, widthDp)) {
                    a.haptic(view, HapticFeedbackConstants.CLOCK_TICK);
                    a.onLibraryPreferencesChanged();
                  }
                }
                return true;
              }

              @Override
              public void onScaleEnd(ScaleGestureDetector d) {
                pinchingGrid = false;
                pinchAccum = 1f;
              }
            });
    gridPinch.setQuickScaleEnabled(false);
    columns = a.settings.columns(a.getResources().getConfiguration().screenWidthDp, false);
    layout = new GridLayoutManager(a, columns);
    layout.setInitialPrefetchItemCount(columns * 3);
    layout.setSpanSizeLookup(
        new GridLayoutManager.SpanSizeLookup() {
          @Override
          public int getSpanSize(int p) {
            return rows.get(p).stack == null ? columns : 1;
          }
        });
    layout.getSpanSizeLookup().setSpanIndexCacheEnabled(true);
    layout.getSpanSizeLookup().setSpanGroupIndexCacheEnabled(true);
    view.setLayoutManager(layout);
    view.setAdapter(this);
    if (sharedPool != null) view.setRecycledViewPool(sharedPool);
    view.setItemViewCacheSize(Math.max(16, columns * 4));
    view.setHasFixedSize(true);
    view.setItemAnimator(null);
    view.addOnLayoutChangeListener(
        (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
          int newW = right - left, oldW = oldRight - oldLeft;
          if (newW > 0 && newW != oldW) {
            measuredWidth = -1;
            int nextEdge = rawTileEdge();
            if (nextEdge != boundEdge && !rows.isEmpty()) {
              boundEdge = nextEdge;
              updateVisibleTileHeights(nextEdge);
            }
          }
        });
    Ui.pad(view, 10, 0, 10, 12);
    view.setClipToPadding(false);
    view.addOnScrollListener(
        new RecyclerView.OnScrollListener() {
          @Override
          public void onScrollStateChanged(RecyclerView recycler, int state) {
            boolean active = state != RecyclerView.SCROLL_STATE_IDLE || flingAnimator != null;
            if (active && (!flingLockHeld || !a.motionRefreshLock.hasHolder(flingLockToken))) {
              flingLockHeld = true;
              a.motionRefreshLock.acquire(flingLockToken, view);
            } else if (!active && flingLockHeld) {
              flingLockHeld = false;
              a.motionRefreshLock.release(flingLockToken);
            }
        if (state == RecyclerView.SCROLL_STATE_IDLE && flingAnimator == null) {
          a.prefetchTiles(Timeline.this);
        }
          }
        });
    // Intercept vertical flings with a custom ValueAnimator flinger only on vivo/iQOO devices so
    // OEM OverScroller hooks (e.g. OriginOS 7 fling_curvelocity=7000) never throttle fast grid
    // flings down to 90 Hz. Other devices keep native RecyclerView.fling() and GapWorker prefetch.
    if (DisplayRefresh.needsOemMotionWorkaround()) {
      view.setOnFlingListener(
          new RecyclerView.OnFlingListener() {
            @Override
            public boolean onFling(int velocityX, int velocityY) {
              return startSmoothFling(velocityY);
            }
          });
    }
    view.addOnAttachStateChangeListener(
        new View.OnAttachStateChangeListener() {
          @Override
          public void onViewAttachedToWindow(View v) {}

          @Override
          public void onViewDetachedFromWindow(View v) {
            stopSmoothFling(false);
            releaseFlingLock();
          }
        });
    view.addOnItemTouchListener(
        new RecyclerView.SimpleOnItemTouchListener() {
          @Override
          public boolean onInterceptTouchEvent(RecyclerView rv, MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN && flingAnimator != null) {
              stopSmoothFling(false);
            }
            if (dragSelecting) {
              if (action == MotionEvent.ACTION_MOVE) {
                handleDragSelectMove(e.getX(), e.getY());
                return true;
              }
              if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                endDragSelect();
                return true;
              }
            }
            if (!albumGrid && !trashGrid && !a.selecting() && e.getPointerCount() >= 2) {
              gridPinch.onTouchEvent(e);
              if (pinchingGrid) return true;
            }
            return false;
          }

          @Override
          public void onTouchEvent(RecyclerView rv, MotionEvent e) {
            int action = e.getActionMasked();
            if (dragSelecting) {
              if (action == MotionEvent.ACTION_MOVE) {
                handleDragSelectMove(e.getX(), e.getY());
              } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                endDragSelect();
              }
              return;
            }
            gridPinch.onTouchEvent(e);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
              pinchingGrid = false;
              pinchAccum = 1f;
            }
          }
        });
  }

  private static final float FLING_DECAY_TAU_SEC = 0.42f;
  private static final float FLING_STOP_VEL_PX = 40f;
  private static final float FLING_MAX_DT_SEC = 0.05f;

  private boolean startSmoothFling(int velocityY) {
    int minVel = view.getMinFlingVelocity();
    if (Math.abs(velocityY) < minVel) return false;
    int maxVel = view.getMaxFlingVelocity();
    float clamped = Math.max(-maxVel, Math.min(maxVel, velocityY));
    if (!view.canScrollVertically(clamped > 0f ? 1 : -1)) return false;
    stopSmoothFling(false);
    flingVelocityY = clamped;
    flingRemainderY = 0f;
    flingLastNanos = System.nanoTime();
    if (!flingLockHeld || !a.motionRefreshLock.hasHolder(flingLockToken)) {
      flingLockHeld = true;
      a.motionRefreshLock.acquire(flingLockToken, view);
    }
    ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
    anim.setDuration(4000L);
    anim.setInterpolator(null);
    anim.addUpdateListener(
        v -> {
          if (flingAnimator != anim) return;
          long now = System.nanoTime();
          float dt = (now - flingLastNanos) * 1e-9f;
          flingLastNanos = now;
          if (dt <= 0f) return;
          if (dt > FLING_MAX_DT_SEC) dt = FLING_MAX_DT_SEC;
          float factor = (float) Math.exp(-dt / FLING_DECAY_TAU_SEC);
          float nextVel = flingVelocityY * factor;
          float dist =
              (flingVelocityY * FLING_DECAY_TAU_SEC * (1f - factor)) + flingRemainderY;
          int dy = Math.round(dist);
          flingRemainderY = dist - dy;
          flingVelocityY = nextVel;
          if (dy != 0) {
            if (!view.canScrollVertically(dy)) {
              stopSmoothFling(true);
              return;
            }
            view.scrollBy(0, dy);
          }
          if (Math.abs(flingVelocityY) < FLING_STOP_VEL_PX) {
            stopSmoothFling(true);
          }
        });
    anim.addListener(
        new AnimatorListenerAdapter() {
          private boolean canceled;

          @Override
          public void onAnimationCancel(Animator animation) {
            canceled = true;
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            if (flingAnimator != anim) return;
            flingAnimator = null;
            if (!canceled) {
              releaseFlingLock();
              a.prefetchTiles(Timeline.this);
            }
          }
        });
    flingAnimator = anim;
    anim.start();
    return true;
  }

  private void stopSmoothFling(boolean prefetch) {
    ValueAnimator anim = flingAnimator;
    if (anim != null) {
      flingAnimator = null;
      anim.cancel();
    }
    flingVelocityY = 0f;
    flingRemainderY = 0f;
    if (prefetch && view.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) {
      view.stopScroll();
    }
    releaseFlingLock();
    if (prefetch) a.prefetchTiles(this);
  }

  private void releaseFlingLock() {
    if (flingLockHeld) {
      flingLockHeld = false;
      a.motionRefreshLock.release(flingLockToken);
    }
  }

  void clearAnimations() {
    endDragSelect();
    stopSmoothFling(false);
    releaseFlingLock();
    view.removeCallbacks(detachAnimator);
    if (removalAnimator != null) {
      removalAnimator.endAnimations();
      if (view.getItemAnimator() == removalAnimator) view.setItemAnimator(null);
    }
  }

  private void updateVisibleTileHeights(int edge) {
    for (int i = 0; i < view.getChildCount(); i++) {
      Holder h = (Holder) view.getChildViewHolder(view.getChildAt(i));
      if (h.row == null || h.row.stack == null) continue;
      h.edge = edge;
      int targetHeight = h.row.album ? (int) (edge * 1.12f) : edge;
      ViewGroup.LayoutParams lp = h.itemView.getLayoutParams();
      if (lp.height != targetHeight) {
        lp.height = targetHeight;
        h.itemView.setLayoutParams(lp);
      }
    }
  }

  private void startDragSelect(int pos, boolean target) {
    dragSelecting = true;
    dragSelectTarget = target;
    dragSelectAnchor = pos;
    dragSelectLast = pos;
    dragSelectBase = a.selectionSnapshot();
    if (view.getParent() != null) view.getParent().requestDisallowInterceptTouchEvent(true);
  }

  private void endDragSelect() {
    if (!dragSelecting) return;
    dragSelecting = false;
    dragSelectAnchor = RecyclerView.NO_POSITION;
    dragSelectLast = RecyclerView.NO_POSITION;
    dragSelectBase = null;
    view.removeCallbacks(dragAutoScroll);
    if (view.getParent() != null) view.getParent().requestDisallowInterceptTouchEvent(false);
  }

  private void handleDragSelectMove(float x, float y) {
    handleDragSelectMove(x, y, true);
  }

  private void handleDragSelectMove(float x, float y, boolean scheduleAutoScroll) {
    dragSelectX = x;
    dragSelectY = y;
    View child = view.findChildViewUnder(x, y);
    if (child != null) {
      int pos = view.getChildAdapterPosition(child);
      if (pos != RecyclerView.NO_POSITION && pos != dragSelectLast) {
        int anchor = dragSelectAnchor != RecyclerView.NO_POSITION ? dragSelectAnchor : pos;
        int prevMin = Math.min(anchor, dragSelectLast == RecyclerView.NO_POSITION ? pos : dragSelectLast);
        int prevMax = Math.max(anchor, dragSelectLast == RecyclerView.NO_POSITION ? pos : dragSelectLast);
        int currMin = Math.min(anchor, pos);
        int currMax = Math.max(anchor, pos);
        int spanMin = Math.min(prevMin, currMin);
        int spanMax = Math.max(prevMax, currMax);
        boolean changed = false;
        for (int i = spanMin; i <= spanMax && i < rows.size(); i++) {
          Row r = rows.get(i);
          if (r.stack == null || r.album) continue;
          Library.Item cover = r.stack.cover();
          boolean desired =
              (i >= currMin && i <= currMax)
                  ? dragSelectTarget
                  : (dragSelectBase != null && dragSelectBase.contains(cover.uri()));
          if (a.setItemSelected(cover, desired)) changed = true;
        }
        dragSelectLast = pos;
        if (changed) {
          a.haptic(view, HapticFeedbackConstants.CLOCK_TICK);
          a.onBatchSelectionChanged();
        }
      }
    }
    if (scheduleAutoScroll) {
      int h = view.getHeight();
      if (h > 0 && (y < autoScrollEdge || y > h - autoScrollEdge)) {
        view.removeCallbacks(dragAutoScroll);
        view.postOnAnimation(dragAutoScroll);
      } else {
        view.removeCallbacks(dragAutoScroll);
      }
    }
  }

  private void stepDragAutoScroll() {
    if (!dragSelecting) return;
    int h = view.getHeight();
    if (h <= 0) return;
    int dy = 0;
    if (dragSelectY < autoScrollEdge) {
      float ratio = Math.max(0f, (autoScrollEdge - dragSelectY) / autoScrollEdge);
      dy = -Math.max(4, Math.round(ratio * a.dp(14)));
    } else if (dragSelectY > h - autoScrollEdge) {
      float ratio = Math.max(0f, (dragSelectY - (h - autoScrollEdge)) / autoScrollEdge);
      dy = Math.max(4, Math.round(ratio * a.dp(14)));
    }
    if (dy != 0 && view.canScrollVertically(dy)) {
      view.scrollBy(0, dy);
      handleDragSelectMove(dragSelectX, dragSelectY, false);
      view.postOnAnimation(dragAutoScroll);
    }
  }

  void refreshAppearance() {
    currentTileRadius = a.dp(a.settings.tileCornerRadiusDp());
    currentTilePad = a.dp(a.settings.tilePaddingDp());
    appearanceVersion++;
    for (int i = 0; i < view.getChildCount(); i++) {
      Holder h = (Holder) view.getChildViewHolder(view.getChildAt(i));
      applyAppearance(h);
    }
  }

  private void applyAppearance(Holder h) {
    int p = h.getBindingAdapterPosition();
    if (p < 0 || p >= rows.size() || rows.get(p).stack == null) return;
    h.boundAppearanceVersion = appearanceVersion;
    if (h.itemView.getPaddingLeft() != currentTilePad) {
      h.itemView.setPadding(currentTilePad, currentTilePad, currentTilePad, currentTilePad);
    }
    if (h.tile != null) {
      h.tile.setClipToOutline(currentTileRadius > 0);
      h.tile.invalidateOutline();
    }
    bindBadgesAndFavorite(h, rows.get(p));
  }

  void updateFavorites() {
    appearanceVersion++;
    for (int i = 0; i < view.getChildCount(); i++) {
      Holder h = (Holder) view.getChildViewHolder(view.getChildAt(i));
      int p = h.getBindingAdapterPosition();
      if (p < 0 || p >= rows.size() || rows.get(p).stack == null) continue;
      h.boundAppearanceVersion = appearanceVersion;
      bindFavoriteHeart(h, rows.get(p));
    }
  }

  private void detachAnimatorWhenIdle() {
    if (removalAnimator == null || view.getItemAnimator() != removalAnimator) return;
    removalAnimator.isRunning(
        () -> {
          if (view.getItemAnimator() == removalAnimator) view.setItemAnimator(null);
        });
  }

  private static void ensureFormatters() {
    Locale locale = Locale.getDefault();
    if (!locale.equals(cachedLocale)) {
      cachedLocale = locale;
      cachedPast = DateTimeFormatter.ofPattern("MMM d, yyyy", locale);
      cachedRecent = DateTimeFormatter.ofPattern("EEEE, MMM d", locale);
      cachedMonth = DateTimeFormatter.ofPattern("MMMM yyyy", locale);
    }
  }

  int show(List<Library.Stack> stacks, boolean albums) {
    return show(stacks, albums, false, null);
  }

  @SuppressLint("NotifyDataSetChanged")
  int show(List<Library.Stack> stacks, boolean albums, boolean trash, TrashBanner banner) {
    int screen = a.getResources().getConfiguration().screenWidthDp;
    int nextColumns = a.settings.columns(screen, albums);
    List<Row> next = new ArrayList<>(albums ? Math.min(stacks.size(), 64) : stacks.size() + 16);
    if (albums) {
      Map<String, List<Library.Stack>> folders = new LinkedHashMap<>();
      for (var stack : stacks)
        folders.computeIfAbsent(stack.cover().folder(), k -> new ArrayList<>()).add(stack);
      var groups = new ArrayList<>(folders.values());
      int albumSort = a.settings.albumSort();
      if (albumSort == GallerySettings.ALBUM_SORT_NAME) {
        groups.sort(
            (g1, g2) ->
                Library.album(g1.get(0).cover())
                    .compareToIgnoreCase(Library.album(g2.get(0).cover())));
      } else if (albumSort == GallerySettings.ALBUM_SORT_COUNT) {
        groups.sort(
            (g1, g2) -> {
              int cmp = Integer.compare(g2.size(), g1.size());
              return cmp != 0
                  ? cmp
                  : Library.album(g1.get(0).cover())
                      .compareToIgnoreCase(Library.album(g2.get(0).cover()));
            });
      }
      Map<String, Integer> nameCounts = new HashMap<>(groups.size() * 2);
      for (var group : groups) {
        String leaf = Library.album(group.get(0).cover());
        nameCounts.merge(leaf.toLowerCase(Locale.ROOT), 1, Integer::sum);
      }
      for (var group : groups) {
        Library.Stack first = group.get(0);
        String leaf = Library.album(first.cover());
        String displayTitle = leaf;
        if (nameCounts.getOrDefault(leaf.toLowerCase(Locale.ROOT), 0) > 1) {
          String parent = Library.parentFolderName(first.cover().folder());
          if (!parent.isEmpty()) displayTitle = leaf + " (" + parent + ")";
        }
        next.add(
            new Row(
                displayTitle,
                group.size() + (group.size() == 1 ? " item" : " items"),
                first,
                true));
      }
    } else if (trash) {
      if (banner != null && !stacks.isEmpty()) {
        next.add(new Row("", "", null, false, banner, "", false));
      }
      TrashRetention.Snapshot snapshot = a.trashSnapshot();
      for (var stack : stacks) {
        var cover = stack.cover();
        next.add(
            new Row(
                "",
                "",
                stack,
                false,
                null,
                snapshot.shortExpiry(cover),
                snapshot.isUrgent(cover)));
      }
    } else {
      int sortMode = a.settings.photoSort();
      boolean showDateHeaders =
          sortMode == GallerySettings.SORT_NEWEST || sortMode == GallerySettings.SORT_OLDEST;
      if (!showDateHeaders) {
        for (var stack : stacks) next.add(new Row("", "", stack, false));
      } else {
        ensureFormatters();
        boolean byMonth = a.settings.groupByMonth();
        long bucketStartMs = Long.MAX_VALUE;
        long bucketEndMs = Long.MIN_VALUE;
        boolean undated = false;
        ZoneId zone = ZoneId.systemDefault();
        DateTimeFormatter past = cachedPast;
        DateTimeFormatter format = cachedRecent;
        DateTimeFormatter monthFmt = cachedMonth;
        LocalDate today = LocalDate.now(zone);
        LocalDate yesterday = today.minusDays(1);
        int thisYear = today.getYear();
        for (int i = 0; i < stacks.size(); i++) {
          var stack = stacks.get(i);
          long t = stack.cover().time();
          boolean isUndated = t <= 0;
          if (isUndated) {
            if (!undated) {
              next.add(new Row("Date unknown", "", null, false));
              undated = true;
              bucketStartMs = Long.MAX_VALUE;
              bucketEndMs = Long.MIN_VALUE;
            }
          } else if (undated || t < bucketStartMs || t >= bucketEndMs) {
            undated = false;
            LocalDate day = Instant.ofEpochMilli(t).atZone(zone).toLocalDate();
            if (byMonth) {
              YearMonth ym = YearMonth.from(day);
              bucketStartMs = ym.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli();
              bucketEndMs =
                  ym.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli();
              next.add(new Row(ym.format(monthFmt), "", null, false));
            } else {
              bucketStartMs = day.atStartOfDay(zone).toInstant().toEpochMilli();
              bucketEndMs = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
              String section =
                  day.equals(today)
                      ? "Today"
                      : day.equals(yesterday)
                          ? "Yesterday"
                          : day.format(day.getYear() == thisYear ? format : past);
              next.add(new Row(section, "", null, false));
            }
          }
          next.add(new Row("", "", stack, false));
        }
      }
    }
    if (albums == albumGrid && trash == trashGrid && nextColumns == columns && next.equals(rows)) {
      int currentEdge = rawTileEdge();
      if (currentEdge != boundEdge) {
        boundEdge = currentEdge;
        measuredWidth = -1;
        updateVisibleTileHeights(currentEdge);
      }
      return albums ? rows.size() : stacks.size();
    }
    boolean canDiff =
        albums == albumGrid
            && trash == trashGrid
            && nextColumns == columns
            && !rows.isEmpty()
            && !next.isEmpty()
            && ((next.size() <= 400 && Math.abs(rows.size() - next.size()) <= 32)
                || (next.size() <= 1500 && Math.abs(rows.size() - next.size()) <= 16));
    albumGrid = albums;
    trashGrid = trash;
    measuredWidth = -1;
    if (nextColumns != columns) {
      columns = nextColumns;
      layout.setSpanCount(columns);
      layout.setInitialPrefetchItemCount(columns * 3);
      view.setItemViewCacheSize(Math.max(16, columns * 4));
    }
    if (canDiff) {
      List<Row> oldRows = new ArrayList<>(rows);
      DiffUtil.DiffResult diff =
          DiffUtil.calculateDiff(
              new DiffUtil.Callback() {
                @Override
                public int getOldListSize() {
                  return oldRows.size();
                }

                @Override
                public int getNewListSize() {
                  return next.size();
                }

                @Override
                public boolean areItemsTheSame(int oldPos, int newPos) {
                  Row o = oldRows.get(oldPos), n = next.get(newPos);
                  if (o.banner != null || n.banner != null)
                    return o.banner != null && n.banner != null;
                  if (o.stack == null || n.stack == null)
                    return o.stack == null && n.stack == null && o.title.equals(n.title);
                  return o.album == n.album && o.stack.cover().uri().equals(n.stack.cover().uri());
                }

                @Override
                public boolean areContentsTheSame(int oldPos, int newPos) {
                  return oldRows.get(oldPos).equals(next.get(newPos));
                }
              },
              false);
      rows.clear();
      rows.addAll(next);
      layout.getSpanSizeLookup().invalidateSpanIndexCache();
      layout.getSpanSizeLookup().invalidateSpanGroupIndexCache();
      int dur = a.settings.duration(180);
      if (dur > 0) {
        if (removalAnimator == null) {
          removalAnimator = new DefaultItemAnimator();
          removalAnimator.setSupportsChangeAnimations(false);
          removalAnimator.setChangeDuration(0);
        }
        removalAnimator.setRemoveDuration(dur);
        removalAnimator.setMoveDuration(dur);
        removalAnimator.setAddDuration(dur);
        view.removeCallbacks(detachAnimator);
        view.setItemAnimator(removalAnimator);
        diff.dispatchUpdatesTo(this);
        view.post(detachAnimator);
      } else {
        clearAnimations();
        diff.dispatchUpdatesTo(this);
      }
      return albums ? rows.size() : stacks.size();
    }
    clearAnimations();
    rows.clear();
    rows.addAll(next);
    notifyDataSetChanged();
    return albums ? rows.size() : stacks.size();
  }

  // Each date heading starts a new visual row. Cache its pixel offset together with the
  // tile rows so a long drag can jump directly to the target without binding skipped tiles.
  private void measureRows() {
    if (measuredWidth == view.getWidth()) return;
    measuredWidth = view.getWidth();
    int edge = Math.max(48, (measuredWidth - pad20) / columns);
    int tileHeight = albumGrid ? (int) (edge * 1.12f) : edge;
    if (headingHeight < 0) {
      TextView heading = heading();
      heading.setText(R.string.date_today);
      heading.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
      headingHeight = heading.getMeasuredHeight();
    }
    int size = rows.size();
    if (rowPositions.length < size) {
      rowPositions = new int[size];
      rowTops = new int[size];
    }
    extent = 0;
    rowCount = 0;
    int span = 0;
    for (int p = 0; p < size; p++) {
      Row r = rows.get(p);
      boolean section = r.stack == null;
      if (section || span == 0) {
        rowPositions[rowCount] = p;
        rowTops[rowCount++] = extent;
        if (r.banner != null) {
          extent += measureBannerHeight(r.banner, Math.max(0, measuredWidth - pad20));
        } else {
          extent += section ? headingHeight : tileHeight;
        }
      }
      span = section ? 0 : (span + 1) % columns;
    }
    extent += view.getPaddingBottom();
  }

  private int measureBannerHeight(TrashBanner banner, int widthPx) {
    if (bannerMeasureHolder == null) bannerMeasureHolder = createBannerHolder();
    bindBanner(bannerMeasureHolder, banner);
    bannerMeasureHolder.itemView.measure(
        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
    return bannerMeasureHolder.itemView.getMeasuredHeight();
  }

  String sectionLabelAt(float fraction) {
    int distance = scrollDistance();
    if (rowCount == 0 || rows.isEmpty()) return "";
    int offset = Math.round(Math.max(0f, Math.min(1f, fraction)) * distance);
    int row = Arrays.binarySearch(rowTops, 0, rowCount, offset);
    if (row < 0) row = -row - 2;
    row = Math.max(0, Math.min(rowCount - 1, row));
    int pos = rowPositions[row];
    if (pos < 0 || pos >= rows.size()) return "";
    if (albumGrid) {
      Row r = rows.get(pos);
      return r.title != null ? r.title : "";
    }
    int sortMode = a.settings.photoSort();
    if (!trashGrid
        && (sortMode == GallerySettings.SORT_NEWEST || sortMode == GallerySettings.SORT_OLDEST)) {
      for (int i = pos; i >= 0; i--) {
        Row r = rows.get(i);
        if (r.stack == null && r.banner == null && !r.title.isEmpty()) return r.title;
      }
    }
    Row r = rows.get(pos);
    if (r.stack != null) {
      var cover = r.stack.cover();
      if (!trashGrid && sortMode == GallerySettings.SORT_NAME && !cover.name().isEmpty()) {
        int cp = cover.name().codePointAt(0);
        return new String(Character.toChars(Character.toUpperCase(cp)));
      }
      if (!trashGrid && sortMode == GallerySettings.SORT_SIZE && cover.size() > 0L) {
        return android.text.format.Formatter.formatShortFileSize(a, cover.size());
      }
      if (cover.time() > 0L) {
        ensureFormatters();
        return Instant.ofEpochMilli(cover.time())
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
            .format(cachedMonth);
      }
    }
    return "";
  }

  int scrollDistance() {
    measureRows();
    return Math.max(0, extent - view.getHeight());
  }

  float scrollFraction() {
    int distance = scrollDistance();
    int p = layout.findFirstVisibleItemPosition();
    View child = layout.findViewByPosition(p);
    if (distance == 0 || child == null || p < 0 || rowCount == 0) return 0;
    int row = Arrays.binarySearch(rowPositions, 0, rowCount, p);
    if (row < 0) row = -row - 2;
    row = Math.max(0, Math.min(rowCount - 1, row));
    return Math.max(
        0, Math.min(1, (rowTops[row] - layout.getDecoratedTop(child)) / (float) distance));
  }

  void scrollToFraction(float fraction) {
    int offset = Math.round(fraction * scrollDistance());
    if (rowCount == 0) return;
    int row = Arrays.binarySearch(rowTops, 0, rowCount, offset);
    if (row < 0) row = -row - 2;
    row = Math.max(0, Math.min(rowCount - 1, row));
    layout.scrollToPositionWithOffset(rowPositions[row], rowTops[row] - offset);
  }

  @Override
  public int getItemViewType(int p) {
    Row r = rows.get(p);
    if (r.banner != null) return 2;
    return r.stack == null ? 0 : 1;
  }

  @Override
  public int getItemCount() {
    return rows.size();
  }

  final class Holder extends RecyclerView.ViewHolder {
    FrameLayout tile;
    ColorDrawable tileBg;
    GradientDrawable expiryNormalBg, expiryUrgentBg;
    ImageView image, favHeart;
    TextView badge, caption, fallback, check, expiry;
    TextView bannerTitle, bannerPolicy, bannerAction, bannerSchedule, bannerSilent;
    Future<?> job;
    Library.Item item;
    Row row;
    String badgeText, captionText, expiryText;
    int token, edge;
    boolean hasOpaqueBitmap,
        clearedBg,
        selectedState,
        animatingSelection,
        fadingThumb,
        expiryUrgentState;
    boolean hasStateDescription, syncBinding;
    int boundAppearanceVersion;

    Holder(View v) {
      super(v);
    }

    void release() {
      token++;
      images.cancel(job);
      job = null;
      item = null;
      hasOpaqueBitmap = false;
    }
  }

  private TextView heading() {
    TextView label = Ui.label(a, "", 16, inkColor);
    label.setPadding(pad6, pad8, pad6, pad5);
    label.setTypeface(HEADING_TYPEFACE);
    ViewCompat.setAccessibilityHeading(label, true);
    return label;
  }

  private void styleBannerChip(TextView chip, int bgColor) {
    chip.setTypeface(HEADING_TYPEFACE);
    chip.setBackground(Ui.shape(bgColor, badgeRadius));
    chip.setPadding(pad12, pad8, pad12, pad8);
    chip.setMinHeight(a.dp(44));
    chip.setGravity(Gravity.CENTER);
    var ripple = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
    chip.setForeground(androidx.core.content.ContextCompat.getDrawable(a, ripple.resourceId));
    chip.setClipToOutline(true);
  }

  private Holder createBannerHolder() {
    FrameLayout wrap = new FrameLayout(a);
    wrap.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
    wrap.setPadding(pad2, pad6, pad2, pad8);
    LinearLayout card = Ui.column(a);
    card.setBackground(Ui.shape(tileColor, pad14));
    card.setPadding(pad14, pad12, pad14, pad12);
    wrap.addView(card, -1, -2);
    Holder h = new Holder(wrap);
    h.bannerTitle = Ui.label(a, "", 14, inkColor);
    h.bannerTitle.setTypeface(HEADING_TYPEFACE);
    card.addView(h.bannerTitle, -1, -2);
    h.bannerPolicy = Ui.label(a, "", 12, mutedColor);
    h.bannerPolicy.setPadding(0, pad3, 0, 0);
    card.addView(h.bannerPolicy, -1, -2);
    h.bannerAction = Ui.label(a, "", 13, onPrimaryColor);
    styleBannerChip(h.bannerAction, primaryColor);
    h.bannerAction.setSingleLine();
    h.bannerAction.setEllipsize(TextUtils.TruncateAt.END);
    h.bannerAction.setVisibility(View.GONE);
    h.bannerAction.setOnClickListener(v -> a.cleanupExpiredTrashDirect());
    var cleanupParams = new LinearLayout.LayoutParams(-2, -2);
    cleanupParams.topMargin = pad8;
    card.addView(h.bannerAction, cleanupParams);
    var bannerActions = Ui.row(a);
    var actionsParams = new LinearLayout.LayoutParams(-1, -2);
    actionsParams.topMargin = pad8;
    h.bannerSchedule = Ui.label(a, "Auto-delete", 13, primaryColor);
    styleBannerChip(h.bannerSchedule, selectedColor);
    h.bannerSchedule.setContentDescription("Change auto-delete schedule");
    h.bannerSchedule.setTooltipText("Change auto-delete schedule");
    h.bannerSchedule.setOnClickListener(v -> a.openTrashSchedule());
    bannerActions.addView(h.bannerSchedule, -2, -2);
    h.bannerSilent = Ui.label(a, "Enable silent", 13, primaryColor);
    styleBannerChip(h.bannerSilent, selectedColor);
    h.bannerSilent.setContentDescription("Allow silent auto-delete and trash");
    h.bannerSilent.setTooltipText("Allow silent auto-delete and trash");
    h.bannerSilent.setVisibility(View.GONE);
    h.bannerSilent.setOnClickListener(v -> a.requestManageMediaAccess());
    var silentParams = new LinearLayout.LayoutParams(-2, -2);
    silentParams.setMarginStart(pad8);
    bannerActions.addView(h.bannerSilent, silentParams);
    card.addView(bannerActions, actionsParams);
    return h;
  }

  private void bindBanner(Holder h, TrashBanner banner) {
    if (!banner.summary.contentEquals(h.bannerTitle.getText()))
      h.bannerTitle.setText(banner.summary);
    if (!banner.policy.contentEquals(h.bannerPolicy.getText()))
      h.bannerPolicy.setText(banner.policy);
    if (banner.expiredCount > 0) {
      String sizeNote = banner.expiredSize.isEmpty() ? "" : " (" + banner.expiredSize + ")";
      String label = "Clean up " + banner.expiredCount + " expired" + sizeNote;
      if (!label.contentEquals(h.bannerAction.getText())) h.bannerAction.setText(label);
      if (h.bannerAction.getVisibility() != View.VISIBLE)
        h.bannerAction.setVisibility(View.VISIBLE);
    } else if (h.bannerAction.getVisibility() != View.GONE) {
      h.bannerAction.setVisibility(View.GONE);
    }
    int silentVis = banner.showEnableSilent ? View.VISIBLE : View.GONE;
    if (h.bannerSilent.getVisibility() != silentVis) h.bannerSilent.setVisibility(silentVis);
  }

  private TextView ensureFallback(Holder h) {
    if (h.fallback != null) return h.fallback;
    TextView fallback = Ui.label(a, "", 11, mutedColor);
    fallback.setGravity(Gravity.CENTER);
    fallback.setMaxLines(2);
    fallback.setEllipsize(TextUtils.TruncateAt.MIDDLE);
    fallback.setAlpha(0.75f);
    fallback.setPadding(pad8, a.dp(24), pad8, a.dp(28));
    fallback.setVisibility(View.GONE);
    fallback.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    h.tile.addView(fallback, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
    h.fallback = fallback;
    return fallback;
  }

  private TextView ensureBadge(Holder h) {
    if (h.badge != null) return h.badge;
    TextView badgeView = Ui.label(a, "", 11, 0xffffffff);
    badgeView.setBackground(Ui.shape(NORMAL_BADGE_COLOR, badgeRadius));
    badgeView.setPadding(pad7, pad3, pad7, pad3);
    badgeView.setVisibility(View.GONE);
    badgeView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    FrameLayout.LayoutParams badge =
        new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
    badge.setMargins(badgeMargin, 0, badgeMargin, badgeMargin);
    h.tile.addView(badgeView, badge);
    h.badge = badgeView;
    return badgeView;
  }

  private TextView ensureExpiry(Holder h) {
    if (h.expiry != null) return h.expiry;
    h.expiryNormalBg = Ui.shape(NORMAL_BADGE_COLOR, badgeRadius);
    h.expiryUrgentBg = Ui.shape(URGENT_BADGE_COLOR, badgeRadius);
    TextView expiry = Ui.label(a, "", 11, 0xffffffff);
    expiry.setTypeface(HEADING_TYPEFACE);
    expiry.setBackground(h.expiryNormalBg);
    expiry.setPadding(pad7, pad3, pad7, pad3);
    expiry.setVisibility(View.GONE);
    expiry.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    FrameLayout.LayoutParams expiryParams =
        new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
    expiryParams.setMargins(badgeMargin, badgeMargin, badgeMargin, 0);
    h.tile.addView(expiry, expiryParams);
    h.expiry = expiry;
    return expiry;
  }

  private TextView ensureCaption(Holder h) {
    if (h.caption != null) return h.caption;
    TextView caption = Ui.label(a, "", 15, -1);
    caption.setPadding(pad12, pad22, pad12, pad12);
    caption.setBackground(
        new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, new int[] {0x00000000, 0xcb000000}));
    caption.setMaxLines(2);
    caption.setEllipsize(TextUtils.TruncateAt.END);
    caption.setVisibility(View.GONE);
    caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    h.tile.addView(caption, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
    h.caption = caption;
    return caption;
  }

  private TextView ensureCheck(Holder h) {
    if (h.check != null) return h.check;
    TextView check = Ui.label(a, "✓", 15, 0xffffffff);
    check.setGravity(Gravity.CENTER);
    check.setBackground(Ui.shape(primaryColor, checkRadius));
    check.setVisibility(View.GONE);
    check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    FrameLayout.LayoutParams flag =
        new FrameLayout.LayoutParams(checkSize, checkSize, Gravity.TOP | Gravity.END);
    flag.setMargins(0, checkMargin, checkMargin, 0);
    h.tile.addView(check, flag);
    h.check = check;
    return check;
  }

  private ImageView ensureFavHeart(Holder h) {
    if (h.favHeart != null) return h.favHeart;
    ImageView favHeart = new ImageView(a);
    favHeart.setImageResource(R.drawable.ic_heart);
    favHeart.setImageTintList(android.content.res.ColorStateList.valueOf(0xffffffff));
    favHeart.setBackground(Ui.shape(NORMAL_BADGE_COLOR, favSize));
    favHeart.setPadding(pad3, pad3, pad3, pad3);
    favHeart.setVisibility(View.GONE);
    favHeart.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    FrameLayout.LayoutParams heartParams =
        new FrameLayout.LayoutParams(favSize, favSize, Gravity.TOP | Gravity.START);
    heartParams.setMargins(badgeMargin, badgeMargin, 0, 0);
    h.tile.addView(favHeart, heartParams);
    h.favHeart = favHeart;
    return favHeart;
  }

  @Override
  public Holder onCreateViewHolder(ViewGroup parent, int type) {
    if (type == 0) return new Holder(heading());
    if (type == 2) return createBannerHolder();
    FrameLayout cell = new FrameLayout(a);
    cell.setLayoutParams(new RecyclerView.LayoutParams(-1, 1));
    cell.setPadding(currentTilePad, currentTilePad, currentTilePad, currentTilePad);
    FrameLayout tile = new FrameLayout(a);
    ColorDrawable tileBg = new ColorDrawable(tileColor);
    tile.setBackground(tileBg);
    tile.setOutlineProvider(tileOutline);
    tile.setClipToOutline(currentTileRadius > 0);
    cell.addView(tile, -1, -1);
    Holder h = new Holder(cell);
    h.tile = tile;
    h.tileBg = tileBg;
    h.image =
        new androidx.appcompat.widget.AppCompatImageView(a) {
          @Override
          public boolean hasOverlappingRendering() {
            return false;
          }
        };
    h.image.setScaleType(ImageView.ScaleType.CENTER_CROP);
    tile.addView(h.image, -1, -1);
    cell.setOnClickListener(
        v -> {
          Row r = h.row;
          if (r == null || r.stack == null) return;
          var item = r.stack.cover();
          if (r.album) a.openAlbum(item.folder());
          else if (a.selecting()) a.toggleSelection(item);
          else {
            if (h.animatingSelection || h.fadingThumb) {
              h.image.animate().cancel();
              if (h.check != null) {
                h.check.animate().cancel();
                h.check.setVisibility(View.GONE);
              }
              h.image.setAlpha(1f);
              h.image.setScaleX(1f);
              h.image.setScaleY(1f);
              h.animatingSelection = false;
              h.fadingThumb = false;
              updateTileBackground(h);
            }
            a.openFromTile(r.stack, h.image);
          }
        });
    cell.setOnLongClickListener(
        v -> {
          Row r = h.row;
          if (r == null || r.stack == null) return false;
          if (r.album) {
            a.haptic(v, HapticFeedbackConstants.LONG_PRESS);
            a.promptHideAlbum(r.stack.cover().folder(), r.title);
            return true;
          }
          a.haptic(v, HapticFeedbackConstants.LONG_PRESS);
          var cover = r.stack.cover();
          a.toggleSelection(cover);
          int pos = h.getBindingAdapterPosition();
          if (pos != RecyclerView.NO_POSITION) startDragSelect(pos, a.selected(cover));
          return true;
        });
    return h;
  }

  private void updateTileBackground(Holder h) {
    if (h.tile == null) return;
    boolean clearBg = h.hasOpaqueBitmap && !h.selectedState && !h.fadingThumb;
    if (h.clearedBg == clearBg) return;
    h.clearedBg = clearBg;
    h.tile.setBackground(clearBg ? null : h.tileBg);
  }

  private int rawTileEdge() {
    int width = view.getWidth() > 0 ? view.getWidth() : a.safeAreaWidth();
    return Math.max(48, (width - pad20) / columns);
  }

  @Override
  public void onBindViewHolder(Holder h, int p) {
    Row row = rows.get(p);
    h.row = row;
    if (row.banner != null) {
      bindBanner(h, row.banner);
      return;
    }
    if (row.stack == null) {
      TextView heading = (TextView) h.itemView;
      if (!row.title.contentEquals(heading.getText())) heading.setText(row.title);
      return;
    }
    var stack = row.stack;
    var item = stack.cover();
    int edge = rawTileEdge();
    boundEdge = edge;
    h.boundAppearanceVersion = appearanceVersion;
    boolean reuse = item.equals(h.item) && edge == h.edge;
    int decodeEdge = Math.min(1280, edge);
    Bitmap cached = null;
    if (!reuse) {
      h.release();
      h.fadingThumb = false;
      h.image.animate().cancel();
      h.item = item;
      h.edge = edge;
      if (h.fallback != null && h.fallback.getVisibility() != View.GONE) {
        h.fallback.setVisibility(View.GONE);
        h.fallback.setText("");
      }
      cached = images.cached(item, decodeEdge);
      if (cached != null) {
        h.image.setImageBitmap(cached);
        h.hasOpaqueBitmap = !cached.hasAlpha();
        updateTileBackground(h);
      } else {
        h.image.setImageDrawable(null);
        h.hasOpaqueBitmap = false;
        updateTileBackground(h);
      }
    }
    if (h.itemView.getPaddingLeft() != currentTilePad) {
      h.itemView.setPadding(currentTilePad, currentTilePad, currentTilePad, currentTilePad);
    }
    boolean clip = currentTileRadius > 0;
    if (h.tile.getClipToOutline() != clip) h.tile.setClipToOutline(clip);
    int targetHeight = row.album ? (int) (edge * 1.12f) : edge;
    ViewGroup.LayoutParams lp = h.itemView.getLayoutParams();
    if (lp.height != targetHeight) {
      lp.height = targetHeight;
      h.itemView.setLayoutParams(lp);
    }
    String a11yBadge = bindBadgesAndFavorite(h, row);
    if (!row.expiryShort.isEmpty()) {
      TextView expiry = ensureExpiry(h);
      if (!row.expiryShort.equals(h.expiryText)) {
        h.expiryText = row.expiryShort;
        expiry.setText(row.expiryShort);
      }
      if (h.expiryUrgentState != row.expiryUrgent) {
        h.expiryUrgentState = row.expiryUrgent;
        expiry.setBackground(row.expiryUrgent ? h.expiryUrgentBg : h.expiryNormalBg);
      }
      if (expiry.getVisibility() != View.VISIBLE) expiry.setVisibility(View.VISIBLE);
      String expiryA11y = a.trashExpiryLabel(item);
      ViewCompat.setStateDescription(h.itemView, expiryA11y.isEmpty() ? null : expiryA11y);
      h.hasStateDescription = !expiryA11y.isEmpty();
    } else {
      if (h.expiry != null && h.expiry.getVisibility() != View.GONE) h.expiry.setVisibility(View.GONE);
      if (h.hasStateDescription) {
        ViewCompat.setStateDescription(h.itemView, null);
        h.hasStateDescription = false;
      }
    }
    if (row.album) {
      TextView captionView = ensureCaption(h);
      String caption = row.title + "\n" + row.subtitle;
      if (!caption.equals(h.captionText)) {
        h.captionText = caption;
        captionView.setText(caption);
      }
      if (captionView.getVisibility() != View.VISIBLE) captionView.setVisibility(View.VISIBLE);
    } else if (h.caption != null && h.caption.getVisibility() != View.GONE) {
      h.caption.setVisibility(View.GONE);
    }
    if (!h.itemView.isLongClickable()) h.itemView.setLongClickable(true);
    h.itemView.setContentDescription(
        row.album
            ? row.title + ", " + row.subtitle
            : a11yBadge.isEmpty() ? item.name() : item.name() + " " + a11yBadge);
    bindSelection(h, row, false);
    if (reuse || cached != null) return;
    int token = h.token;
    h.syncBinding = true;
    h.job =
        images.thumbnail(
            item,
            decodeEdge,
            bitmap -> {
              if (h.token != token) return;
              if (bitmap != null) {
                h.image.setImageBitmap(bitmap);
                h.hasOpaqueBitmap = !bitmap.hasAlpha();
                int fadeDur =
                    !h.syncBinding
                            && !h.animatingSelection
                            && view.getScrollState() != RecyclerView.SCROLL_STATE_SETTLING
                        ? a.settings.duration(140)
                        : 0;
                if (fadeDur > 0) {
                  float targetAlpha = h.selectedState ? .72f : 1f;
                  h.fadingThumb = true;
                  updateTileBackground(h);
                  h.image.animate().cancel();
                  h.image.setAlpha(0f);
                  h.image
                      .animate()
                      .alpha(targetAlpha)
                      .setDuration(fadeDur)
                      .setInterpolator(Motion.DECELERATE)
                      .withEndAction(
                          () -> {
                            if (h.token == token) {
                              h.fadingThumb = false;
                              updateTileBackground(h);
                            }
                          })
                      .start();
                } else {
                  h.fadingThumb = false;
                  updateTileBackground(h);
                }
              } else {
                h.hasOpaqueBitmap = false;
                h.fadingThumb = false;
                updateTileBackground(h);
                TextView fb = ensureFallback(h);
                fb.setText(item.name());
                fb.setVisibility(View.VISIBLE);
              }
            });
    h.syncBinding = false;
  }

  private String bindBadgesAndFavorite(Holder h, Row row) {
    var stack = row.stack;
    var item = stack.cover();
    String a11yBadge =
        row.album
            ? ""
            : item.video()
                ? "▶  Video"
                : stack.motion() != null
                    ? "Live"
                    : stack.members().size() > 1
                        ? "Burst · " + stack.members().size()
                        : item.jxl() ? "JXL" : "";
    String visualBadge = a11yBadge;
    if (!row.album && item.video() && item.duration() > 0L) {
      String formatted = Library.formatDuration(item.duration());
      if (!formatted.isEmpty()) visualBadge = "▶ " + formatted;
    }
    if (!visualBadge.isEmpty() && a.settings.showBadges()) {
      TextView badgeView = ensureBadge(h);
      if (!visualBadge.equals(h.badgeText)) {
        h.badgeText = visualBadge;
        badgeView.setText(visualBadge);
      }
      if (badgeView.getVisibility() != View.VISIBLE) badgeView.setVisibility(View.VISIBLE);
    } else if (h.badge != null && h.badge.getVisibility() != View.GONE) {
      h.badge.setVisibility(View.GONE);
    }
    bindFavoriteHeart(h, row);
    return a11yBadge;
  }

  private void bindFavoriteHeart(Holder h, Row row) {
    boolean showFav =
        !row.album
            && !trashGrid
            && row.expiryShort.isEmpty()
            && a.settings.showFavoriteHearts()
            && a.isFavorite(row.stack.cover());
    if (showFav) {
      ImageView heart = ensureFavHeart(h);
      if (heart.getVisibility() != View.VISIBLE) heart.setVisibility(View.VISIBLE);
    } else if (h.favHeart != null && h.favHeart.getVisibility() != View.GONE) {
      h.favHeart.setVisibility(View.GONE);
    }
  }

  void updateSelection() {
    for (int i = 0; i < view.getChildCount(); i++)
      updateSelection((Holder) view.getChildViewHolder(view.getChildAt(i)), true);
  }

  @Override
  public void onViewAttachedToWindow(Holder holder) {
    super.onViewAttachedToWindow(holder);
    if (holder.boundAppearanceVersion != appearanceVersion) applyAppearance(holder);
    int edge = rawTileEdge();
    if (holder.row != null && holder.row.stack != null && holder.edge != edge) {
      holder.edge = edge;
      int targetHeight = holder.row.album ? (int) (edge * 1.12f) : edge;
      ViewGroup.LayoutParams lp = holder.itemView.getLayoutParams();
      if (lp.height != targetHeight) {
        lp.height = targetHeight;
        holder.itemView.setLayoutParams(lp);
      }
    }
    updateSelection(holder, false);
  }

  private void updateSelection(Holder holder, boolean animate) {
    int position = holder.getBindingAdapterPosition();
    if (position != RecyclerView.NO_POSITION && rows.get(position).stack != null)
      bindSelection(holder, rows.get(position), animate);
  }

  private void bindSelection(Holder holder, Row row, boolean animate) {
    boolean selected = !row.album && a.selected(row.stack.cover());
    boolean changed = selected != holder.selectedState;
    holder.selectedState = selected;
    if (holder.itemView.isSelected() != selected) holder.itemView.setSelected(selected);
    updateTileBackground(holder);
    float targetAlpha = selected ? .72f : 1f;
    float targetScale = selected ? .89f : 1f;
    if (!changed && !animate && !holder.animatingSelection && !holder.fadingThumb) {
      if (holder.image.getAlpha() != targetAlpha) holder.image.setAlpha(targetAlpha);
      if (holder.image.getScaleX() != targetScale) {
        holder.image.setScaleX(targetScale);
        holder.image.setScaleY(targetScale);
      }
      if (selected) {
        TextView check = ensureCheck(holder);
        if (check.getVisibility() != View.VISIBLE) check.setVisibility(View.VISIBLE);
      } else if (holder.check != null && holder.check.getVisibility() != View.GONE) {
        holder.check.setVisibility(View.GONE);
      }
      return;
    }
    holder.fadingThumb = false;
    holder.image.animate().cancel();
    if (holder.check != null) holder.check.animate().cancel();
    int dur = animate && changed ? a.settings.duration(180) : 0;
    if (dur == 0) {
      holder.animatingSelection = false;
      holder.image.setAlpha(targetAlpha);
      holder.image.setScaleX(targetScale);
      holder.image.setScaleY(targetScale);
      if (selected) {
        TextView check = ensureCheck(holder);
        check.setVisibility(View.VISIBLE);
        check.setAlpha(1f);
        check.setScaleX(1f);
        check.setScaleY(1f);
      } else if (holder.check != null) {
        holder.check.setVisibility(View.GONE);
        holder.check.setAlpha(0f);
        holder.check.setScaleX(.45f);
        holder.check.setScaleY(.45f);
      }
    } else {
      holder.animatingSelection = true;
      holder
          .image
          .animate()
          .alpha(targetAlpha)
          .scaleX(targetScale)
          .scaleY(targetScale)
          .setDuration(dur)
          .setInterpolator(Motion.EMPHASIZED)
          .withEndAction(() -> holder.animatingSelection = false)
          .start();
      if (selected) {
        TextView check = ensureCheck(holder);
        check.setVisibility(View.VISIBLE);
        check.setAlpha(0f);
        check.setScaleX(.45f);
        check.setScaleY(.45f);
        check
            .animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(a.settings.duration(210))
            .setInterpolator(Motion.SPRING_POP)
            .start();
      } else if (holder.check != null) {
        holder
            .check
            .animate()
            .alpha(0f)
            .scaleX(.45f)
            .scaleY(.45f)
            .setDuration(a.settings.duration(130))
            .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
            .withEndAction(
                () -> {
                  if (!holder.selectedState && holder.check != null) {
                    holder.check.setVisibility(View.GONE);
                  }
                })
            .start();
      }
    }
  }

  ImageView visibleTile(Library.Item item) {
    for (int i = 0; i < view.getChildCount(); i++) {
      var holder = (Holder) view.getChildViewHolder(view.getChildAt(i));
      int p = holder.getBindingAdapterPosition();
      if (p < 0 || p >= rows.size()) continue;
      Row row = rows.get(p);
      if (row.stack != null
          && !row.album
          && row.stack.cover().uri().equals(item.uri())
          && holder.image.getDrawable() != null) return holder.image;
    }
    return null;
  }

  List<Library.Item> upcomingJxl() {
    int first = Math.max(0, layout.findFirstVisibleItemPosition());
    int from = Math.max(first, layout.findLastVisibleItemPosition() + 1);
    var candidates = new LinkedHashSet<Library.Item>();
    for (int i = from; i < Math.min(rows.size(), from + 160) && candidates.size() < 24; i++)
      collectJxl(candidates, rows.get(i));
    for (int i = first - 1; i >= Math.max(0, first - 60) && candidates.size() < 32; i--)
      collectJxl(candidates, rows.get(i));
    return new ArrayList<>(candidates);
  }

  private void collectJxl(Set<Library.Item> candidates, Row row) {
    if (row.stack != null && row.stack.cover().jxl()) candidates.add(row.stack.cover());
  }

  int tileEdge() {
    return Math.min(1280, rawTileEdge());
  }

  @Override
  public void onViewRecycled(Holder h) {
    h.release();
    h.row = null;
    if (h.image != null) {
      h.image.animate().cancel();
      h.image.setImageDrawable(null);
      h.image.setVisibility(View.VISIBLE);
      h.image.setAlpha(1f);
      h.image.setScaleX(1f);
      h.image.setScaleY(1f);
    }
    if (h.check != null) {
      h.check.animate().cancel();
      h.check.setVisibility(View.GONE);
      h.check.setAlpha(1f);
      h.check.setScaleX(1f);
      h.check.setScaleY(1f);
    }
    if (h.expiry != null) h.expiry.setVisibility(View.GONE);
    if (h.favHeart != null) h.favHeart.setVisibility(View.GONE);
    if (h.fallback != null) {
      h.fallback.setVisibility(View.GONE);
      h.fallback.setText("");
    }
    if (h.hasStateDescription) {
      ViewCompat.setStateDescription(h.itemView, null);
      h.hasStateDescription = false;
    }
    h.selectedState = false;
    h.animatingSelection = false;
    h.fadingThumb = false;
    updateTileBackground(h);
  }
}
