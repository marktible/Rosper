package dev.rosper.gallery;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.Outline;
import android.graphics.drawable.BitmapDrawable;
import android.view.*;
import android.widget.ImageView;
import androidx.recyclerview.widget.*;
import java.util.List;
import java.util.concurrent.Future;
import java.util.function.BiConsumer;

final class BurstStrip extends RecyclerView.Adapter<BurstStrip.Frame> {
  interface Choose {
    void frame(int index, Bitmap preview);
  }

  private static final Object SELECTION = new Object();
  private static final float UNSELECTED_SCALE = .88f;
  private static final float UNSELECTED_ALPHA = .74f;
  final RecyclerView view;
  final MainActivity activity;
  final Choose choose;
  BiConsumer<Library.Item, Bitmap> onThumbLoaded;
  private final int thumbEdge, pad, cornerRadius, selectedColor, tileColor;
  private final ViewOutlineProvider frameOutline;
  List<Library.Item> frames = List.of();
  int selected;

  BurstStrip(MainActivity a, Choose choose) {
    this.activity = a;
    this.choose = choose;
    thumbEdge = a.dp(58);
    pad = a.dp(3);
    cornerRadius = a.dp(6);
    selectedColor = a.color(R.color.primary);
    tileColor = a.color(R.color.tile);
    frameOutline =
        new ViewOutlineProvider() {
          @Override
          public void getOutline(View v, Outline outline) {
            outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), cornerRadius);
          }
        };
    view = new RecyclerView(a);
    DisplayRefresh.requestHighFrameRate(view);
    view.setLayoutManager(new LinearLayoutManager(a, RecyclerView.HORIZONTAL, false));
    view.setAdapter(this);
    view.setHasFixedSize(true);
    view.setItemViewCacheSize(8);
    view.setItemAnimator(null);
    Ui.pad(view, 6, 2, 6, 2);
    view.setClipToPadding(false);
  }

  int thumbEdge() {
    return thumbEdge;
  }

  Bitmap previewFor(Library.Item item) {
    if (item == null) return null;
    for (int i = 0; i < view.getChildCount(); i++) {
      if (view.getChildViewHolder(view.getChildAt(i)) instanceof Frame h
          && item.equals(h.item)
          && h.image.getDrawable() instanceof BitmapDrawable bd) {
        Bitmap b = bd.getBitmap();
        if (b != null && !b.isRecycled()) return b;
      }
    }
    return null;
  }

  @SuppressLint("NotifyDataSetChanged")
  void show(List<Library.Item> items, int index) {
    boolean sameBurst = frames == items;
    if (!sameBurst) {
      frames = items;
      selected = index;
      notifyDataSetChanged();
    } else {
      int old = selected;
      selected = index;
      if (old != index) {
        notifyItemChanged(old, SELECTION);
        notifyItemChanged(index, SELECTION);
      }
    }
    int vis = items.size() > 1 ? View.VISIBLE : View.GONE;
    if (view.getVisibility() != vis) view.setVisibility(vis);
    if (items.size() > 1) {
      if (sameBurst && activity.settings.duration(1) > 0) view.smoothScrollToPosition(index);
      else view.scrollToPosition(index);
    }
  }

  static class Frame extends RecyclerView.ViewHolder {
    final ImageView image;
    Future<?> job;
    Library.Item item;
    int token;
    boolean selectedState;

    Frame(ImageView image) {
      super(image);
      this.image = image;
    }
  }

  public Frame onCreateViewHolder(ViewGroup parent, int type) {
    ImageView image = new ImageView(activity);
    image.setLayoutParams(new RecyclerView.LayoutParams(thumbEdge, -1));
    image.setScaleType(ImageView.ScaleType.CENTER_CROP);
    image.setPadding(pad, pad, pad, pad);
    image.setBackgroundColor(tileColor);
    image.setOutlineProvider(frameOutline);
    image.setClipToOutline(true);
    image.setScaleX(UNSELECTED_SCALE);
    image.setScaleY(UNSELECTED_SCALE);
    image.setAlpha(UNSELECTED_ALPHA);
    Frame h = new Frame(image);
    image.setOnClickListener(
        v -> {
          int p = h.getBindingAdapterPosition();
          if (p != RecyclerView.NO_POSITION)
            choose.frame(
                p, h.image.getDrawable() instanceof BitmapDrawable tile ? tile.getBitmap() : null);
        });
    return h;
  }

  public int getItemCount() {
    return frames.size();
  }

  @Override
  public void onBindViewHolder(Frame h, int index, List<Object> payloads) {
    if (payloads.contains(SELECTION)) markSelected(h, index, true);
    else onBindViewHolder(h, index);
  }

  private void markSelected(Frame h, int index, boolean animate) {
    boolean isSelected = index == selected;
    boolean changed = h.selectedState != isSelected;
    h.selectedState = isSelected;
    if (changed) {
      h.image.setBackgroundColor(isSelected ? selectedColor : tileColor);
      h.image.setSelected(isSelected);
    }
    float targetScale = isSelected ? 1f : UNSELECTED_SCALE;
    float targetAlpha = isSelected ? 1f : UNSELECTED_ALPHA;
    int dur = animate && changed ? activity.settings.duration(170) : 0;
    h.image.animate().cancel();
    if (dur == 0) {
      h.image.setScaleX(targetScale);
      h.image.setScaleY(targetScale);
      h.image.setAlpha(targetAlpha);
    } else {
      h.image
          .animate()
          .scaleX(targetScale)
          .scaleY(targetScale)
          .alpha(targetAlpha)
          .setDuration(dur)
          .setInterpolator(Motion.EMPHASIZED)
          .start();
    }
  }

  public void onBindViewHolder(Frame h, int index) {
    var item = frames.get(index);
    boolean reuse = item.equals(h.item) && h.image.getDrawable() != null;
    markSelected(h, index, false);
    h.image.setContentDescription("Burst frame " + (index + 1) + " of " + frames.size());
    if (reuse) return;
    h.token++;
    activity.images.cancel(h.job);
    h.job = null;
    h.item = item;
    h.image.setImageDrawable(null);
    int token = h.token;
    h.job =
        activity.images.thumbnail(
            item,
            thumbEdge,
            b -> {
              if (h.token == token) {
                h.image.setImageBitmap(b);
                if (b != null && !b.isRecycled() && onThumbLoaded != null) {
                  onThumbLoaded.accept(item, b);
                }
              }
            });
  }

  void cancelPending() {
    for (int i = 0; i < view.getChildCount(); i++) {
      if (view.getChildViewHolder(view.getChildAt(i)) instanceof Frame h) {
        h.token++;
        activity.images.cancel(h.job);
        h.job = null;
      }
    }
  }

  public void onViewRecycled(Frame h) {
    h.token++;
    h.item = null;
    activity.images.cancel(h.job);
    h.job = null;
    h.image.animate().cancel();
    h.image.setImageDrawable(null);
    h.selectedState = false;
    h.image.setBackgroundColor(tileColor);
    h.image.setSelected(false);
    h.image.setScaleX(UNSELECTED_SCALE);
    h.image.setScaleY(UNSELECTED_SCALE);
    h.image.setAlpha(UNSELECTED_ALPHA);
  }
}
