package dev.rosper.gallery;

import android.content.*;
import android.graphics.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import androidx.recyclerview.widget.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Future;

final class Timeline extends RecyclerView.Adapter<Timeline.Holder> {
  record Row(String title, String subtitle, Library.Stack stack, boolean album) {}

  private final MainActivity a;
  private final Images images;
  private final List<Row> rows = new ArrayList<>();
  final RecyclerView view;
  private final GridLayoutManager layout;
  private int columns;
  private int[] rowPositions = {}, rowTops = {};
  private int rowCount, extent, measuredWidth = -1;
  private boolean albumGrid;

  Timeline(MainActivity a, Images images) {
    this.a = a;
    this.images = images;
    view = new RecyclerView(a);
    columns = a.settings.columns(a.getResources().getConfiguration().screenWidthDp, false);
    layout = new GridLayoutManager(a, columns);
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

  int show(List<Library.Stack> stacks, boolean albums) {
    rows.clear();
    int screen = a.getResources().getConfiguration().screenWidthDp;
    albumGrid = albums;
    measuredWidth = -1;
    columns = a.settings.columns(screen, albums);
    layout.setSpanCount(columns);
    if (albums) {
      Map<String, List<Library.Stack>> folders = new LinkedHashMap<>();
      for (var stack : stacks)
        folders.computeIfAbsent(stack.cover().folder(), k -> new ArrayList<>()).add(stack);
      for (var group : folders.values()) {
        Library.Stack first = group.get(0);
        rows.add(
            new Row(
                Library.album(first.cover()),
                group.size() + (group.size() == 1 ? " item" : " items"),
                first,
                true));
      }
    } else {
      LocalDate last = null;
      boolean undated = false;
      ZoneId zone = ZoneId.systemDefault();
      DateTimeFormatter past = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.getDefault());
      DateTimeFormatter format = DateTimeFormatter.ofPattern("EEEE, MMM d", Locale.getDefault());
      LocalDate today = LocalDate.now();
      for (var stack : stacks) {
        var item = stack.cover();
        LocalDate day = Instant.ofEpochMilli(item.time()).atZone(zone).toLocalDate();
        if (!day.equals(last) || undated != (item.time() == 0)) {
          String section =
              item.time() == 0
                  ? "Date unknown"
                  : day.equals(today)
                      ? "Today"
                      : day.equals(today.minusDays(1))
                          ? "Yesterday"
                          : day.format(day.getYear() == today.getYear() ? format : past);

          rows.add(new Row(section, "", null, false));
          last = day;
          undated = item.time() == 0;
        }
        rows.add(new Row("", "", stack, false));
      }
    }
    notifyDataSetChanged();
    return albums ? rows.size() : stacks.size();
  }

  // Each date heading starts a new visual row. Cache its pixel offset together with the
  // tile rows so a long drag can jump directly to the target without binding skipped tiles.
  private void measureRows() {
    if (measuredWidth == view.getWidth()) return;
    measuredWidth = view.getWidth();
    int edge = Math.max(48, (measuredWidth - a.dp(20)) / columns);
    int tileHeight = albumGrid ? (int) (edge * 1.12f) : edge;
    TextView heading = heading();
    heading.setText("Today");
    heading.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
    int headingHeight = heading.getMeasuredHeight();
    rowPositions = new int[rows.size()];
    rowTops = new int[rows.size()];
    extent = 0;
    rowCount = 0;
    int span = 0;
    for (int p = 0; p < rows.size(); p++) {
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
    return Math.max(
        0, Math.min(1, (rowTops[row] - layout.getDecoratedTop(child)) / (float) distance));
  }

  void scrollToFraction(float fraction) {
    int offset = Math.round(fraction * scrollDistance());
    if (rowCount == 0) return;
    int row = Arrays.binarySearch(rowTops, 0, rowCount, offset);
    if (row < 0) row = -row - 2;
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
    ImageView image;
    TextView badge, caption, fallback, check;
    Future<?> job;
    Library.Item item;
    int token, edge;

    Holder(View v) {
      super(v);
    }

    void release() {
      token++;
      images.cancel(job);
      job = null;
      item = null;
    }
  }

  private TextView heading() {
    TextView label = Ui.label(a, "", 16, a.color(R.color.ink));
    Ui.pad(label, 6, 8, 6, 5);
    label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    return label;
  }

  @Override
  public Holder onCreateViewHolder(ViewGroup parent, int type) {
    if (type == 0) return new Holder(heading());
    FrameLayout cell = new FrameLayout(a);
    cell.setLayoutParams(new RecyclerView.LayoutParams(-1, 1));
    Ui.pad(cell, 2, 2, 2, 2);
    FrameLayout tile = new FrameLayout(a);
    tile.setBackground(Ui.shape(a.color(R.color.tile), Ui.dp(a, 9)));
    tile.setClipToOutline(true);
    cell.addView(tile, -1, -1);
    Holder h = new Holder(cell);
    h.image = new ImageView(a);
    h.image.setScaleType(ImageView.ScaleType.CENTER_CROP);
    tile.addView(h.image, -1, -1);
    h.fallback = Ui.label(a, "", 12, a.color(R.color.muted));
    h.fallback.setGravity(Gravity.CENTER);
    Ui.pad(h.fallback, 8, 0, 8, 0);
    tile.addView(h.fallback, -1, -1);
    h.badge = Ui.label(a, "", 11, 0xffffffff);
    h.badge.setBackground(Ui.shape(0xb8221c18, Ui.dp(a, 10)));
    Ui.pad(h.badge, 7, 3, 7, 3);
    FrameLayout.LayoutParams badge =
        new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
    badge.setMargins(Ui.dp(a, 6), 0, Ui.dp(a, 6), Ui.dp(a, 6));
    tile.addView(h.badge, badge);
    h.caption = Ui.label(a, "", 15, -1);
    Ui.pad(h.caption, 12, 22, 12, 12);
    h.caption.setBackground(
        new android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] {0x00000000, 0xcb000000}));
    h.caption.setMaxLines(2);
    h.caption.setEllipsize(TextUtils.TruncateAt.END);
    tile.addView(h.caption, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
    h.check = Ui.label(a, "✓", 15, 0xffffffff);
    h.check.setGravity(Gravity.CENTER);
    h.check.setBackground(Ui.shape(a.color(R.color.primary), a.dp(16)));
    FrameLayout.LayoutParams flag =
        new FrameLayout.LayoutParams(a.dp(25), a.dp(25), Gravity.TOP | Gravity.END);
    flag.setMargins(0, a.dp(5), a.dp(5), 0);
    tile.addView(h.check, flag);
    return h;
  }

  @Override
  public void onBindViewHolder(Holder h, int p) {
    Row row = rows.get(p);
    if (row.stack == null) {
      ((TextView) h.itemView).setText(row.title);
      return;
    }
    var stack = row.stack;
    var item = stack.cover();
    int width =
        view.getWidth() > 0 ? view.getWidth() : a.getResources().getDisplayMetrics().widthPixels;
    int edge = Math.max(48, (width - Ui.dp(a, 20)) / columns);
    boolean reuse = item.equals(h.item) && edge == h.edge;
    if (!reuse) {
      h.release();
      h.item = item;
      h.edge = edge;
      h.image.setImageDrawable(null);
      h.fallback.setText("");
    }
    h.itemView.getLayoutParams().height = row.album ? (int) (edge * 1.12f) : edge;
    h.itemView.requestLayout();
    String badge =
        item.video()
            ? "▶  Video"
            : stack.motion() != null
                ? "Live"
                : stack.members().size() > 1
                    ? "Burst · " + stack.members().size()
                    : item.jxl() ? "JXL" : "";
    h.badge.setText(badge);
    h.badge.setVisibility(!row.album && !badge.isEmpty() ? View.VISIBLE : View.GONE);
    h.caption.setText(row.title + "\n" + row.subtitle);
    h.caption.setVisibility(row.album ? View.VISIBLE : View.GONE);
    h.itemView.setContentDescription(
        row.album ? row.title + ", " + row.subtitle : item.name() + " " + badge);
    bindSelection(h, row);
    h.itemView.setOnClickListener(
        v -> {
          if (row.album) a.openAlbum(item.folder());
          else if (a.selecting()) a.toggleSelection(item);
          else a.openFromTile(stack, h.image);
        });
    h.itemView.setOnLongClickListener(
        row.album
            ? null
            : v -> {
              a.toggleSelection(item);
              return true;
            });
    h.itemView.setLongClickable(!row.album);
    if (reuse) return;
    int token = h.token;
    h.job =
        images.thumbnail(
            item,
            Math.min(1280, edge),
            bitmap -> {
              if (h.token != token) return;
              if (bitmap != null) h.image.setImageBitmap(bitmap);
              else h.fallback.setText(item.name());
            });
  }

  void updateSelection() {
    for (int i = 0; i < view.getChildCount(); i++)
      updateSelection((Holder) view.getChildViewHolder(view.getChildAt(i)));
  }

  @Override
  public void onViewAttachedToWindow(Holder holder) {
    super.onViewAttachedToWindow(holder);
    updateSelection(holder);
  }

  private void updateSelection(Holder holder) {
    int position = holder.getBindingAdapterPosition();
    if (position != RecyclerView.NO_POSITION && rows.get(position).stack != null)
      bindSelection(holder, rows.get(position));
  }

  private void bindSelection(Holder holder, Row row) {
    boolean selected = !row.album && a.selected(row.stack.cover());
    holder.itemView.setSelected(selected);
    holder.check.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
    holder.image.setAlpha(selected ? .65f : 1f);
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
    int width =
        view.getWidth() > 0 ? view.getWidth() : a.getResources().getDisplayMetrics().widthPixels;
    return Math.min(1280, Math.max(48, (width - Ui.dp(a, 20)) / columns));
  }

  @Override
  public void onViewRecycled(Holder h) {
    h.release();
    if (h.image != null) h.image.setImageDrawable(null);
  }
}
