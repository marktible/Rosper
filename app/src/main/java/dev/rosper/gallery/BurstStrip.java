package dev.rosper.gallery;

import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.view.*;
import android.widget.ImageView;
import androidx.recyclerview.widget.*;
import java.util.List;
import java.util.concurrent.Future;

final class BurstStrip extends RecyclerView.Adapter<BurstStrip.Frame> {
  interface Choose {
    void frame(int index, Bitmap preview);
  }

  private static final Object SELECTION = new Object();
  final RecyclerView view;
  final MainActivity activity;
  final Choose choose;
  List<Library.Item> frames = List.of();
  int selected;

  BurstStrip(MainActivity a, Choose choose) {
    this.activity = a;
    this.choose = choose;
    view = new RecyclerView(a);
    view.setLayoutManager(new LinearLayoutManager(a, RecyclerView.HORIZONTAL, false));
    view.setAdapter(this);
    view.setItemAnimator(null);
    Ui.pad(view, 6, 2, 6, 2);
  }

  void show(List<Library.Item> items, int index) {
    if (frames != items) {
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
    view.setVisibility(items.size() > 1 ? View.VISIBLE : View.GONE);
    if (items.size() > 1) view.scrollToPosition(index);
  }

  static class Frame extends RecyclerView.ViewHolder {
    final ImageView image;
    Future<?> job;
    Library.Item item;

    Frame(ImageView image) {
      super(image);
      this.image = image;
    }
  }

  public Frame onCreateViewHolder(ViewGroup parent, int type) {
    ImageView image = new ImageView(activity);
    image.setLayoutParams(new RecyclerView.LayoutParams(activity.dp(58), -1));
    image.setScaleType(ImageView.ScaleType.CENTER_CROP);
    return new Frame(image);
  }

  public int getItemCount() {
    return frames.size();
  }

  @Override
  public void onBindViewHolder(Frame h, int index, List<Object> payloads) {
    if (payloads.contains(SELECTION)) markSelected(h, index);
    else onBindViewHolder(h, index);
  }

  private void markSelected(Frame h, int index) {
    h.image.setBackgroundColor(
        index == selected ? activity.color(R.color.primary) : activity.color(R.color.tile));
    h.image.setSelected(index == selected);
  }

  public void onBindViewHolder(Frame h, int index) {
    activity.images.cancel(h.job);
    var item = frames.get(index);
    h.item = item;
    h.image.setImageDrawable(null);
    Ui.pad(h.image, 3, 3, 3, 3);
    markSelected(h, index);
    h.image.setContentDescription("Burst frame " + (index + 1) + " of " + frames.size());
    h.image.setOnClickListener(
        v -> {
          int p = h.getBindingAdapterPosition();
          if (p != RecyclerView.NO_POSITION)
            choose.frame(
                p, h.image.getDrawable() instanceof BitmapDrawable tile ? tile.getBitmap() : null);
        });
    h.job =
        activity.images.thumbnail(
            item,
            activity.dp(58),
            b -> {
              if (item.equals(h.item)) h.image.setImageBitmap(b);
            });
  }

  public void onViewRecycled(Frame h) {
    h.item = null;
    activity.images.cancel(h.job);
    h.image.setImageDrawable(null);
  }
}
