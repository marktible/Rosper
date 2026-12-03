package dev.rosper.gallery;

import android.content.*;
import android.graphics.*;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.*;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.*;
import androidx.recyclerview.widget.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Future;

final class Timeline extends RecyclerView.Adapter<Timeline.Holder> {
  record Row(String title, String subtitle, Library.Stack stack, boolean album) {}

  private static final Typeface HEADING_TYPEFACE =
      Typeface.create("sans-serif-medium", Typeface.NORMAL);
  private static final Interpolator SELECTION_INTERPOLATOR =
      new PathInterpolator(.2f, 0f, 0f, 1f);
  private static Locale cachedLocale;
  private static DateTimeFormatter cachedPast, cachedRecent;

  private final MainActivity a;
  private final Images images;
  private final List<Row> rows = new ArrayList<>();
  final RecyclerView view;
  private final GridLayoutManager layout;
  private final int pad2, pad3, pad5, pad6, pad7, pad8, pad12, pad20, pad22;
  private final int tileRadius, badgeRadius, checkRadius, checkSize, checkMargin, badgeMargin;
  private final int inkColor, mutedColor, tileColor, primaryColor;
  private final ViewOutlineProvider tileOutline;
  private int columns;
  private int[] rowPositions = {}, rowTops = {};
  private int rowCount, extent, measuredWidth = -1, headingHeight = -1;
  private boolean albumGrid;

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

  private static void ensureFormatters() {
    Locale locale = Locale.getDefault();
    if (!locale.equals(cachedLocale)) {
      cachedLocale = locale;
      cachedPast = DateTimeFormatter.ofPattern("MMM d, yyyy", locale);
      cachedRecent = DateTimeFormatter.ofPattern("EEEE, MMM d", locale);
    }
  }

  int show(List<Library.Stack> stacks, boolean albums) {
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
    if (albums == albumGrid && nextColumns == columns && next.equals(rows)) {
      return albums ? rows.size() : stacks.size();
    }
    albumGrid = albums;
    measuredWidth = -1;
    if (nextColumns != columns) {
      columns = nextColumns;
      layout.setSpanCount(columns);
      layout.setInitialPrefetchItemCount(columns * 2);
      view.setItemViewCacheSize(Math.max(12, columns * 3));
    }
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
      boolean section = rows.get(p).stack == null;
      if (section || span == 0) {
        rowPositions[rowCount] = p;
        rowTops[rowCount++] = extent;
        extent += section ? headingHeight : tileHeight;
      }
      span = section ? 0 : (span + 1) % columns;
    }
    extent += view.getPaddingBottom();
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
    return rows.get(p).stack == null ? 0 : 1;
  }

  @Override
  public int getItemCount() {
    return rows.size();
  }

  final class Holder extends RecyclerView.ViewHolder {
    FrameLayout tile;
    ColorDrawable tileBg;
    ImageView image;
    TextView badge, caption, fallback, check;
    Future<?> job;
    Library.Item item;
    Row row;
    String badgeText, captionText;
    int token, edge;
    boolean hasOpaqueBitmap, clearedBg, selectedState, animatingSelection;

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

  @Override
  public Holder onCreateViewHolder(ViewGroup parent, int type) {
    if (type == 0) return new Holder(heading());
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
    h.badge.setBackground(Ui.shape(0xb8221c18, badgeRadius));
    h.badge.setPadding(pad7, pad3, pad7, pad3);
    h.badge.setVisibility(View.GONE);
    FrameLayout.LayoutParams badge =
        new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
    badge.setMargins(badgeMargin, 0, badgeMargin, badgeMargin);
    tile.addView(h.badge, badge);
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
            if (h.animatingSelection) {
              h.image.animate().cancel();
              h.check.animate().cancel();
              h.image.setAlpha(1f);
              h.image.setScaleX(1f);
              h.image.setScaleY(1f);
              h.check.setVisibility(View.GONE);
              h.animatingSelection = false;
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
    boolean clearBg = h.hasOpaqueBitmap && !h.selectedState;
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
    h.job =
        images.thumbnail(
            item,
            Math.min(1280, edge),
            bitmap -> {
              if (h.token != token) return;
              if (bitmap != null) {
                h.image.setImageBitmap(bitmap);
                h.hasOpaqueBitmap = !bitmap.hasAlpha();
                updateTileBackground(h);
              } else {
                h.hasOpaqueBitmap = false;
                updateTileBackground(h);
                h.fallback.setText(item.name());
                h.fallback.setVisibility(View.VISIBLE);
              }
            });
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
    float targetAlpha = selected ? .65f : 1f;
    float targetScale = selected ? .92f : 1f;
    if (!changed && !animate && !holder.animatingSelection) {
      if (holder.image.getAlpha() != targetAlpha) holder.image.setAlpha(targetAlpha);
      if (holder.image.getScaleX() != targetScale) {
        holder.image.setScaleX(targetScale);
        holder.image.setScaleY(targetScale);
      }
      int checkVis = selected ? View.VISIBLE : View.GONE;
      if (holder.check.getVisibility() != checkVis) holder.check.setVisibility(checkVis);
      return;
    }
    holder.image.animate().cancel();
    holder.check.animate().cancel();
    int dur = animate && changed ? a.settings.duration(150) : 0;
    if (dur == 0) {
      holder.animatingSelection = false;
      holder.image.setAlpha(targetAlpha);
      holder.image.setScaleX(targetScale);
      holder.image.setScaleY(targetScale);
      holder.check.setVisibility(selected ? View.VISIBLE : View.GONE);
      holder.check.setAlpha(selected ? 1f : 0f);
      holder.check.setScaleX(selected ? 1f : .6f);
      holder.check.setScaleY(selected ? 1f : .6f);
    } else {
      holder.animatingSelection = true;
      holder.image
          .animate()
          .alpha(targetAlpha)
          .scaleX(targetScale)
          .scaleY(targetScale)
          .setDuration(dur)
          .setInterpolator(SELECTION_INTERPOLATOR)
          .withEndAction(() -> holder.animatingSelection = false)
          .start();
      if (selected) {
        holder.check.setVisibility(View.VISIBLE);
        holder.check.setAlpha(0f);
        holder.check.setScaleX(.6f);
        holder.check.setScaleY(.6f);
        holder.check
            .animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(dur)
            .setInterpolator(SELECTION_INTERPOLATOR)
            .start();
      } else {
        holder.check
            .animate()
            .alpha(0f)
            .scaleX(.6f)
            .scaleY(.6f)
            .setDuration(dur)
            .setInterpolator(SELECTION_INTERPOLATOR)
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
    h.selectedState = false;
    h.animatingSelection = false;
    updateTileBackground(h);
  }
}
