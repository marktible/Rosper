package dev.rosper.gallery;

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
  private static DateTimeFormatter cachedPast, cachedRecent;

  private final MainActivity a;
  private final Images images;
  private final List<Row> rows = new ArrayList<>();
  final RecyclerView view;
  private final GridLayoutManager layout;
  private final int pad2, pad3, pad5, pad6, pad7, pad8, pad12, pad14, pad20, pad22;
  private final int tileRadius, badgeRadius, checkRadius, checkSize, checkMargin, badgeMargin;
  private final int inkColor, mutedColor, tileColor, primaryColor, onPrimaryColor, selectedColor;
  private final ViewOutlineProvider tileOutline;
  private DefaultItemAnimator removalAnimator;
  private final Runnable detachAnimator = this::detachAnimatorWhenIdle;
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
    tileRadius = a.dp(9);
    badgeRadius = a.dp(10);
    checkRadius = a.dp(16);
    checkSize = a.dp(25);
    checkMargin = a.dp(5);
    badgeMargin = a.dp(6);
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
            outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), tileRadius);
          }
        };
    view = new RecyclerView(a);
    columns = a.settings.columns(a.getResources().getConfiguration().screenWidthDp, false);
    layout = new GridLayoutManager(a, columns);
    layout.setInitialPrefetchItemCount(columns * 2);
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
    view.setItemViewCacheSize(Math.max(12, columns * 3));
    view.setHasFixedSize(true);
    view.setItemAnimator(null);
    Ui.pad(view, 10, 0, 10, 12);
    view.setClipToPadding(false);
    view.addOnScrollListener(
        new RecyclerView.OnScrollListener() {
          @Override
          public void onScrollStateChanged(RecyclerView recycler, int state) {
            if (state == RecyclerView.SCROLL_STATE_IDLE) a.prefetchTiles(Timeline.this);
          }
        });
  }

  void clearAnimations() {
    view.removeCallbacks(detachAnimator);
    if (removalAnimator != null) {
      removalAnimator.endAnimations();
      if (view.getItemAnimator() == removalAnimator) view.setItemAnimator(null);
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
    }
  }

  int show(List<Library.Stack> stacks, boolean albums) {
    return show(stacks, albums, false, null);
  }

  int show(List<Library.Stack> stacks, boolean albums, boolean trash, TrashBanner banner) {
    int screen = a.getResources().getConfiguration().screenWidthDp;
    int nextColumns = a.settings.columns(screen, albums);
    List<Row> next = new ArrayList<>(albums ? Math.min(stacks.size(), 64) : stacks.size() + 16);
    if (albums) {
      Map<String, List<Library.Stack>> folders = new LinkedHashMap<>();
      for (var stack : stacks)
        folders.computeIfAbsent(stack.cover().folder(), k -> new ArrayList<>()).add(stack);
      for (var group : folders.values()) {
        Library.Stack first = group.get(0);
        next.add(
            new Row(
                Library.album(first.cover()),
                group.size() + (group.size() == 1 ? " item" : " items"),
                first,
                true));
      }
    } else if (trash) {
      if (banner != null && !stacks.isEmpty()) {
        next.add(new Row("", "", null, false, banner, "", false));
      }
      for (var stack : stacks) {
        var cover = stack.cover();
        next.add(
            new Row("", "", stack, false, null, a.trashShortExpiry(cover), a.isTrashUrgent(cover)));
      }
    } else {
      ensureFormatters();
      LocalDate last = null;
      boolean undated = false;
      ZoneId zone = ZoneId.systemDefault();
      DateTimeFormatter past = cachedPast;
      DateTimeFormatter format = cachedRecent;
      LocalDate today = LocalDate.now();
      LocalDate yesterday = today.minusDays(1);
      int thisYear = today.getYear();
      for (var stack : stacks) {
        var item = stack.cover();
        boolean isUndated = item.time() == 0;
        LocalDate day =
            isUndated ? null : Instant.ofEpochMilli(item.time()).atZone(zone).toLocalDate();
        if (undated != isUndated || (!isUndated && !day.equals(last))) {
          String section =
              isUndated
                  ? "Date unknown"
                  : day.equals(today)
                      ? "Today"
                      : day.equals(yesterday)
                          ? "Yesterday"
                          : day.format(day.getYear() == thisYear ? format : past);

          next.add(new Row(section, "", null, false));
          last = day;
          undated = isUndated;
        }
        next.add(new Row("", "", stack, false));
      }
    }
    if (albums == albumGrid && trash == trashGrid && nextColumns == columns && next.equals(rows)) {
      return albums ? rows.size() : stacks.size();
    }
    boolean canDiff =
        albums == albumGrid
            && trash == trashGrid
            && nextColumns == columns
            && !rows.isEmpty()
            && !next.isEmpty()
            && Math.abs(rows.size() - next.size()) <= 32
            && next.size() <= 400;
    albumGrid = albums;
    trashGrid = trash;
    measuredWidth = -1;
    if (nextColumns != columns) {
      columns = nextColumns;
      layout.setSpanCount(columns);
      layout.setInitialPrefetchItemCount(columns * 2);
      view.setItemViewCacheSize(Math.max(12, columns * 3));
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
      heading.setText("Today");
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
    Holder h = createBannerHolder();
    bindBanner(h, banner);
    h.itemView.measure(
        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
    return h.itemView.getMeasuredHeight();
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
    ImageView image;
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
    boolean hasStateDescription;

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
    return label;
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
    h.bannerAction.setTypeface(HEADING_TYPEFACE);
    h.bannerAction.setBackground(Ui.shape(primaryColor, badgeRadius));
    h.bannerAction.setPadding(pad12, pad6, pad12, pad6);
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
    h.bannerSchedule.setTypeface(HEADING_TYPEFACE);
    h.bannerSchedule.setBackground(Ui.shape(selectedColor, badgeRadius));
    h.bannerSchedule.setPadding(pad12, pad6, pad12, pad6);
    h.bannerSchedule.setContentDescription("Change auto-delete schedule");
    h.bannerSchedule.setTooltipText("Change auto-delete schedule");
    h.bannerSchedule.setOnClickListener(v -> a.openTrashSchedule());
    bannerActions.addView(h.bannerSchedule, -2, -2);
    h.bannerSilent = Ui.label(a, "Enable silent", 13, primaryColor);
    h.bannerSilent.setTypeface(HEADING_TYPEFACE);
    h.bannerSilent.setBackground(Ui.shape(selectedColor, badgeRadius));
    h.bannerSilent.setPadding(pad12, pad6, pad12, pad6);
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

  @Override
  public Holder onCreateViewHolder(ViewGroup parent, int type) {
    if (type == 0) return new Holder(heading());
    if (type == 2) return createBannerHolder();
    FrameLayout cell = new FrameLayout(a);
    cell.setLayoutParams(new RecyclerView.LayoutParams(-1, 1));
    cell.setPadding(pad2, pad2, pad2, pad2);
    FrameLayout tile = new FrameLayout(a);
    ColorDrawable tileBg = new ColorDrawable(tileColor);
    tile.setBackground(tileBg);
    tile.setOutlineProvider(tileOutline);
    tile.setClipToOutline(true);
    cell.addView(tile, -1, -1);
    Holder h = new Holder(cell);
    h.tile = tile;
    h.tileBg = tileBg;
    h.image = new ImageView(a);
    h.image.setScaleType(ImageView.ScaleType.CENTER_CROP);
    tile.addView(h.image, -1, -1);
    h.fallback = Ui.label(a, "", 12, mutedColor);
    h.fallback.setGravity(Gravity.CENTER);
    h.fallback.setPadding(pad8, 0, pad8, 0);
    h.fallback.setVisibility(View.GONE);
    tile.addView(h.fallback, -1, -1);
    h.badge = Ui.label(a, "", 11, 0xffffffff);
    h.badge.setBackground(Ui.shape(NORMAL_BADGE_COLOR, badgeRadius));
    h.badge.setPadding(pad7, pad3, pad7, pad3);
    h.badge.setVisibility(View.GONE);
    FrameLayout.LayoutParams badge =
        new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
    badge.setMargins(badgeMargin, 0, badgeMargin, badgeMargin);
    tile.addView(h.badge, badge);
    h.expiryNormalBg = Ui.shape(NORMAL_BADGE_COLOR, badgeRadius);
    h.expiryUrgentBg = Ui.shape(URGENT_BADGE_COLOR, badgeRadius);
    h.expiry = Ui.label(a, "", 11, 0xffffffff);
    h.expiry.setTypeface(HEADING_TYPEFACE);
    h.expiry.setBackground(h.expiryNormalBg);
    h.expiry.setPadding(pad7, pad3, pad7, pad3);
    h.expiry.setVisibility(View.GONE);
    h.expiry.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    FrameLayout.LayoutParams expiryParams =
        new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
    expiryParams.setMargins(badgeMargin, badgeMargin, badgeMargin, 0);
    tile.addView(h.expiry, expiryParams);
    h.caption = Ui.label(a, "", 15, -1);
    h.caption.setPadding(pad12, pad22, pad12, pad12);
    h.caption.setBackground(
        new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, new int[] {0x00000000, 0xcb000000}));
    h.caption.setMaxLines(2);
    h.caption.setEllipsize(TextUtils.TruncateAt.END);
    h.caption.setVisibility(View.GONE);
    tile.addView(h.caption, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
    h.check = Ui.label(a, "✓", 15, 0xffffffff);
    h.check.setGravity(Gravity.CENTER);
    h.check.setBackground(Ui.shape(primaryColor, checkRadius));
    h.check.setVisibility(View.GONE);
    FrameLayout.LayoutParams flag =
        new FrameLayout.LayoutParams(checkSize, checkSize, Gravity.TOP | Gravity.END);
    flag.setMargins(0, checkMargin, checkMargin, 0);
    tile.addView(h.check, flag);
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
              h.check.animate().cancel();
              h.image.setAlpha(1f);
              h.image.setScaleX(1f);
              h.image.setScaleY(1f);
              h.check.setVisibility(View.GONE);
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
          if (r == null || r.stack == null || r.album) return false;
          a.toggleSelection(r.stack.cover());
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
    int width =
        view.getWidth() > 0 ? view.getWidth() : a.getResources().getDisplayMetrics().widthPixels;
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
    boolean reuse = item.equals(h.item) && edge == h.edge;
    if (!reuse) {
      h.release();
      h.fadingThumb = false;
      h.image.animate().cancel();
      h.item = item;
      h.edge = edge;
      h.image.setImageDrawable(null);
      updateTileBackground(h);
      if (h.fallback.getVisibility() != View.GONE) {
        h.fallback.setVisibility(View.GONE);
        h.fallback.setText("");
      }
    }
    int targetHeight = row.album ? (int) (edge * 1.12f) : edge;
    ViewGroup.LayoutParams lp = h.itemView.getLayoutParams();
    if (lp.height != targetHeight) {
      lp.height = targetHeight;
      h.itemView.setLayoutParams(lp);
    }
    String badge =
        row.album
            ? ""
            : item.video()
                ? "▶  Video"
                : stack.motion() != null
                    ? "Live"
                    : stack.members().size() > 1
                        ? "Burst · " + stack.members().size()
                        : item.jxl() ? "JXL" : "";
    if (!badge.isEmpty()) {
      if (!badge.equals(h.badgeText)) {
        h.badgeText = badge;
        h.badge.setText(badge);
      }
      if (h.badge.getVisibility() != View.VISIBLE) h.badge.setVisibility(View.VISIBLE);
    } else if (h.badge.getVisibility() != View.GONE) {
      h.badge.setVisibility(View.GONE);
    }
    if (!row.expiryShort.isEmpty()) {
      if (!row.expiryShort.equals(h.expiryText)) {
        h.expiryText = row.expiryShort;
        h.expiry.setText(row.expiryShort);
      }
      if (h.expiryUrgentState != row.expiryUrgent) {
        h.expiryUrgentState = row.expiryUrgent;
        h.expiry.setBackground(row.expiryUrgent ? h.expiryUrgentBg : h.expiryNormalBg);
      }
      if (h.expiry.getVisibility() != View.VISIBLE) h.expiry.setVisibility(View.VISIBLE);
      String expiryA11y = a.trashExpiryLabel(item);
      ViewCompat.setStateDescription(h.itemView, expiryA11y.isEmpty() ? null : expiryA11y);
      h.hasStateDescription = !expiryA11y.isEmpty();
    } else {
      if (h.expiry.getVisibility() != View.GONE) h.expiry.setVisibility(View.GONE);
      if (h.hasStateDescription) {
        ViewCompat.setStateDescription(h.itemView, null);
        h.hasStateDescription = false;
      }
    }
    if (row.album) {
      String caption = row.title + "\n" + row.subtitle;
      if (!caption.equals(h.captionText)) {
        h.captionText = caption;
        h.caption.setText(caption);
      }
      if (h.caption.getVisibility() != View.VISIBLE) h.caption.setVisibility(View.VISIBLE);
    } else if (h.caption.getVisibility() != View.GONE) {
      h.caption.setVisibility(View.GONE);
    }
    if (h.itemView.isLongClickable() != !row.album) h.itemView.setLongClickable(!row.album);
    h.itemView.setContentDescription(
        row.album ? row.title + ", " + row.subtitle : item.name() + " " + badge);
    bindSelection(h, row, false);
    if (reuse) return;
    int token = h.token;
    boolean[] sync = {true};
    h.job =
        images.thumbnail(
            item,
            Math.min(1280, edge),
            bitmap -> {
              if (h.token != token) return;
              if (bitmap != null) {
                h.image.setImageBitmap(bitmap);
                h.hasOpaqueBitmap = !bitmap.hasAlpha();
                int fadeDur = !sync[0] && !h.animatingSelection ? a.settings.duration(140) : 0;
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
                h.fallback.setText(item.name());
                h.fallback.setVisibility(View.VISIBLE);
              }
            });
    sync[0] = false;
  }

  void updateSelection() {
    for (int i = 0; i < view.getChildCount(); i++)
      updateSelection((Holder) view.getChildViewHolder(view.getChildAt(i)), true);
  }

  @Override
  public void onViewAttachedToWindow(Holder holder) {
    super.onViewAttachedToWindow(holder);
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
      int checkVis = selected ? View.VISIBLE : View.GONE;
      if (holder.check.getVisibility() != checkVis) holder.check.setVisibility(checkVis);
      return;
    }
    holder.fadingThumb = false;
    holder.image.animate().cancel();
    holder.check.animate().cancel();
    int dur = animate && changed ? a.settings.duration(180) : 0;
    if (dur == 0) {
      holder.animatingSelection = false;
      holder.image.setAlpha(targetAlpha);
      holder.image.setScaleX(targetScale);
      holder.image.setScaleY(targetScale);
      holder.check.setVisibility(selected ? View.VISIBLE : View.GONE);
      holder.check.setAlpha(selected ? 1f : 0f);
      holder.check.setScaleX(selected ? 1f : .45f);
      holder.check.setScaleY(selected ? 1f : .45f);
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
        holder.check.setVisibility(View.VISIBLE);
        holder.check.setAlpha(0f);
        holder.check.setScaleX(.45f);
        holder.check.setScaleY(.45f);
        holder
            .check
            .animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(a.settings.duration(210))
            .setInterpolator(Motion.SPRING_POP)
            .start();
      } else {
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
                  if (!holder.selectedState) holder.check.setVisibility(View.GONE);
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
