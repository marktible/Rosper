package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.*;
import android.widget.*;
import androidx.exifinterface.media.ExifInterface;
import androidx.media3.common.*;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.extractor.jpeg.JpegExtractor;
import androidx.media3.ui.PlayerControlView;
import androidx.media3.ui.PlayerView;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class Viewer {
  private static final float[] VIDEO_SPEEDS = {.25f, .5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f};
  private static final int VIDEO_FRAME_TIMEOUT_MS = 48;
  private static final int VIDEO_FRAME_MAX_EDGE = 1440;
  private static final int ANIM_BUFFERS = 3;

  private static final class CachedEntry {
    final Bitmap bitmap;
    final boolean fullRes;
    final int sourceWidth, sourceHeight;
    final boolean hasGainmap;
    volatile Boolean motionPhoto;

    CachedEntry(
        Bitmap bitmap, boolean fullRes, int sourceWidth, int sourceHeight, boolean hasGainmap) {
      this.bitmap = bitmap;
      this.fullRes = fullRes;
      this.sourceWidth = sourceWidth;
      this.sourceHeight = sourceHeight;
      this.hasGainmap = hasGainmap;
    }
  }

  private static ThreadFactory threadFactory(String name, int priority) {
    return task ->
        new Thread(
            () -> {
              android.os.Process.setThreadPriority(priority);
              task.run();
            },
            name);
  }

  final FrameLayout view;
  private final MainActivity a;
  private Library.Stack stack;
  private final BurstStrip burst;
  private final ExecutorService preloader =
      Executors.newSingleThreadExecutor(
          threadFactory("rosper-preload", android.os.Process.THREAD_PRIORITY_BACKGROUND));
  private final ThreadPoolExecutor metadata;
  private final Map<Library.Item, Future<?>> pendingPreloads = new HashMap<>();
  private final android.util.LruCache<Library.Item, CachedEntry> nearby =
      new android.util.LruCache<>(
          (int) Math.min(32L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 10)) {
        @Override
        protected int sizeOf(Library.Item key, CachedEntry entry) {
          return Math.max(1, entry.bitmap.getAllocationByteCount());
        }
      };
  private int sourceWidth, sourceHeight;
  private volatile int detailRequest;
  private long lastViewportChangeMs;
  private boolean detailScheduled;
  private final Runnable loadDetail = this::loadDetail;
  private volatile Library.Item currentItem, leftItem, rightItem;

  private final FrameLayout stage;
  private final SwipeStage swipe;
  private final LinearLayout bar, headerLabels, bottom, actions;
  private final MaterialButton restoreButton, trashDeleteButton, motionButton;
  private final ImageButton favoriteButton, shareButton, deleteButton;
  private final ColorStateList primaryTint, inkTint;
  private final int dp4, dp8, dp10, dp14, dp18, dp46, dp54;
  private final ColorDrawable backdrop;
  private PlayerControlView playback;
  private ImageView poster;
  private boolean dismissing, firstVideoFrame, chromeLayered, swipeLayered, hasShownItem;
  private androidx.core.graphics.Insets safeArea = androidx.core.graphics.Insets.NONE;
  private ZoomVideo videoZoom;
  private PlayerView video;
  private boolean showChrome = true, opening;
  private int colorMode = ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT;
  private final TextView name, caption;
  private final ZoomImage image;
  private TileTransition transition;
  private ValueAnimator exit;
  private Runnable interruptedClose;
  private volatile boolean closing;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          threadFactory("rosper-viewer", android.os.Process.THREAD_PRIORITY_DEFAULT));
  private int member;
  private volatile int generation;
  private volatile boolean closed;
  private volatile int animationEpoch;
  private int frame, loops;
  private long frameDelay, nextFrameDeadline;
  private final Bitmap[] animBitmaps = new Bitmap[ANIM_BUFFERS];
  private final BitmapDrawable[] animDrawables = new BitmapDrawable[ANIM_BUFFERS];
  private int animSlot;
  private final Choreographer choreographer = Choreographer.getInstance();
  private Choreographer.FrameCallback pendingFrameCallback;
  private volatile boolean paused;
  private boolean lifecyclePaused, dialogPaused;
  private boolean embedded, motionPlaying, resumePlayer, animationFinished;
  private ExoPlayer player;
  private final Player.Listener playerListener =
      new Player.Listener() {
        @Override
        public void onPlayerError(PlaybackException e) {
          if (video != null) error(e.getErrorCodeName());
        }

        @Override
        public void onRenderedFirstFrame() {
          if (video == null) return;
          firstVideoFrame = true;
          revealVideoFrame();
        }

        @Override
        public void onPlaybackParametersChanged(PlaybackParameters parameters) {
          if (video != null && playback != null) updateSpeedLabel(parameters.speed);
        }

        @Override
        public void onPlaybackStateChanged(int state) {
          if (video != null && state == Player.STATE_ENDED && motionPlaying && !closing) show();
        }
      };
  private Images.Session session;
  private JSONObject info;
  private Drawable drawable;

  Viewer(MainActivity activity, Library.Stack stack, int member, boolean opening) {
    a = activity;
    this.stack = stack;
    this.member = member;
    this.opening = opening;
    metadata =
        new ThreadPoolExecutor(
            1,
            1,
            10L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            threadFactory("rosper-meta", android.os.Process.THREAD_PRIORITY_BACKGROUND));
    metadata.allowCoreThreadTimeOut(true);
    primaryTint = ColorStateList.valueOf(a.color(R.color.primary));
    inkTint = ColorStateList.valueOf(a.color(R.color.ink));
    dp4 = a.dp(4);
    dp8 = a.dp(8);
    dp10 = a.dp(10);
    dp14 = a.dp(14);
    dp18 = a.dp(18);
    dp46 = a.dp(46);
    dp54 = a.dp(54);
    view =
        new FrameLayout(a) {
          @Override
          public boolean dispatchTouchEvent(MotionEvent event) {
            if (transition != null) return transition.touch(event);
            return closing || super.dispatchTouchEvent(event);
          }
        };
    backdrop = new ColorDrawable(a.color(R.color.surface));
    view.setBackground(backdrop);
    bar = Ui.row(a);
    bar.setBackground(shade(GradientDrawable.Orientation.TOP_BOTTOM));
    bar.addView(
        Ui.icon(a, R.drawable.ic_back, "Back to library", a.color(R.color.ink), a::returnToLibrary),
        a.dp(48),
        a.dp(48));
    headerLabels = Ui.column(a);
    Ui.pad(headerLabels, 6, 0, 0, 0);
    name = Ui.label(a, "", 17, a.color(R.color.ink));
    name.setSingleLine();
    name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
    caption = Ui.label(a, "", 12, a.color(R.color.muted));
    headerLabels.addView(name);
    headerLabels.addView(caption);
    bar.addView(headerLabels, Ui.weight());
    bar.addView(
        Ui.icon(a, R.drawable.ic_info, "File details", a.color(R.color.ink), this::details),
        a.dp(48),
        a.dp(48));
    image = new ZoomImage(a);
    image.setOnClickListener(v -> toggleChrome());
    swipe =
        new SwipeStage(
            a,
            () ->
                videoZoom != null
                    ? videoZoom.isZoomed()
                    : image.getParent() != null && image.isZoomed(),
            this::canStep,
            this::step,
            a::returnToLibrary);
    stage = swipe.content;
    swipe.dismissProgress = this::dismissProgress;
    swipe.neighborPreview = d -> previewFor(d < 0 ? leftItem : rightItem);
    image.onViewportChanged =
        () -> {
          detailRequest++;
          if (image.isZoomed()) {
            lastViewportChangeMs = SystemClock.uptimeMillis();
            if (!detailScheduled) {
              detailScheduled = true;
              main.postDelayed(loadDetail, 90);
            }
          } else {
            if (detailScheduled) {
              detailScheduled = false;
              main.removeCallbacks(loadDetail);
            }
            image.clearDetail();
          }
        };
    view.addView(swipe, -1, -1);
    view.addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

    burst =
        new BurstStrip(
            a,
            (index, preview) -> {
              if (!closing && index != this.member) {
                this.member = index;
                show(preview);
              }
            });
    bottom = Ui.column(a);
    bottom.setBackground(shade(GradientDrawable.Orientation.BOTTOM_TOP));
    bottom.addView(burst.view, -1, a.dp(58));
    actions = Ui.row(a);
    actions.setGravity(Gravity.CENTER);
    int ink = a.color(R.color.ink);
    restoreButton = Ui.button(a, "Restore", () -> a.restore(item()));
    trashDeleteButton = Ui.button(a, "Delete permanently", () -> a.delete(stack, item()));
    int errorColor = MaterialColors.getColor(a, androidx.appcompat.R.attr.colorError, 0xFFB3261E);
    int errorContainer =
        MaterialColors.getColor(
            a, com.google.android.material.R.attr.colorErrorContainer, a.color(R.color.tile));
    int onErrorContainer =
        MaterialColors.getColor(
            a, com.google.android.material.R.attr.colorOnErrorContainer, errorColor);
    trashDeleteButton.setBackgroundTintList(ColorStateList.valueOf(errorContainer));
    trashDeleteButton.setTextColor(onErrorContainer);
    trashDeleteButton.setStrokeColor(ColorStateList.valueOf(errorColor));
    trashDeleteButton.setStrokeWidth(Math.max(1, a.dp(1)));
    LinearLayout.LayoutParams trashDeleteParams = new LinearLayout.LayoutParams(-2, -2);
    trashDeleteParams.setMarginStart(dp10);
    favoriteButton =
        Ui.icon(
            a,
            R.drawable.ic_heart_outline,
            "Add to favorites",
            ink,
            () -> {
              a.toggleFavorite(item());
              controls();
              animateFavoritePulse(a.isFavorite(item()));
            });
    motionButton =
        Ui.button(
            a,
            "Play live",
            () -> {
              if (motionPlaying) show();
              else
                play(
                    stack.motion() == null ? item() : stack.motion(),
                    embedded && stack.motion() == null);
            });
    shareButton = Ui.icon(a, R.drawable.ic_share, "Share", ink, () -> a.share(item()));
    deleteButton =
        Ui.icon(a, R.drawable.ic_delete, "Move to Trash", ink, () -> a.delete(stack, item()));
    actions.addView(restoreButton);
    actions.addView(trashDeleteButton, trashDeleteParams);
    actions.addView(favoriteButton, a.dp(58), a.dp(48));
    actions.addView(motionButton);
    actions.addView(shareButton, a.dp(48), a.dp(48));
    actions.addView(deleteButton, a.dp(48), a.dp(48));
    bottom.addView(actions, -1, dp54);
    view.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
  }

  private GradientDrawable shade(GradientDrawable.Orientation direction) {
    int surface = a.color(R.color.surface);
    var shade = new GradientDrawable();
    shade.setOrientation(direction);
    shade.setColors(new int[] {surface, surface, surface & 0x00ffffff}, new float[] {0f, .55f, 1f});
    return shade;
  }

  void insets(androidx.core.graphics.Insets insets) {
    safeArea = insets;
    bar.setPadding(insets.left + a.dp(4), insets.top + a.dp(4), insets.right + a.dp(6), dp10);
    bottom.setPadding(insets.left, a.dp(4), insets.right, insets.bottom);
  }

  private void setChromeHardwareLayer(boolean enabled) {
    if (chromeLayered == enabled) return;
    chromeLayered = enabled;
    int layer = enabled ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE;
    bar.setLayerType(layer, null);
    bottom.setLayerType(layer, null);
  }

  private void setSwipeHardwareLayer(boolean enabled) {
    if (swipeLayered == enabled) return;
    swipeLayered = enabled;
    swipe.setLayerType(enabled ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE, null);
  }

  private void toggleChrome() {
    if (opening || closing || closed) return;
    showChrome = !showChrome;
    a.viewerChrome(showChrome);
    if (showChrome && playback != null && video != null && player != null) playback.show();
    setChromeHardwareLayer(false);
    animateChrome(bar, -1);
    animateChrome(bottom, 1);
  }

  private void animateChrome(View controls, int direction) {
    controls.animate().cancel();
    if (showChrome) controls.setVisibility(View.VISIBLE);
    float alpha = showChrome ? 1f : 0f;
    float translation = showChrome ? 0 : direction * dp14;
    int duration = a.settings.duration(showChrome ? 220 : 170);
    if (duration == 0) {
      controls.setAlpha(alpha);
      controls.setTranslationY(translation);
      if (!showChrome) hideChrome(controls);
      return;
    }
    controls
        .animate()
        .withLayer()
        .alpha(alpha)
        .translationY(translation)
        .setInterpolator(showChrome ? Motion.EMPHASIZED_DECELERATE : Motion.EMPHASIZED_ACCELERATE)
        .setDuration(duration)
        .withEndAction(
            () -> {
              if (!showChrome) hideChrome(controls);
            })
        .start();
  }

  private void animateFavoritePulse(boolean favorited) {
    favoriteButton.animate().cancel();
    int dur = a.settings.duration(favorited ? 240 : 160);
    if (dur == 0) {
      favoriteButton.setScaleX(1f);
      favoriteButton.setScaleY(1f);
      return;
    }
    float startScale = favorited ? .72f : .86f;
    favoriteButton.setScaleX(startScale);
    favoriteButton.setScaleY(startScale);
    favoriteButton
        .animate()
        .scaleX(1f)
        .scaleY(1f)
        .setDuration(dur)
        .setInterpolator(favorited ? Motion.SPRING_POP : Motion.EMPHASIZED_DECELERATE)
        .start();
  }

  private void animateHeaderCrossfade() {
    headerLabels.animate().cancel();
    int dur = a.settings.duration(160);
    if (dur == 0) {
      headerLabels.setAlpha(1f);
      headerLabels.setTranslationY(0f);
      return;
    }
    headerLabels.setAlpha(.35f);
    headerLabels.setTranslationY(dp4);
    headerLabels
        .animate()
        .alpha(1f)
        .translationY(0f)
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_DECELERATE)
        .start();
  }

  private void hideChrome(View controls) {
    controls.setVisibility(View.INVISIBLE);
    if (controls == bottom && playback != null && video != null && player != null) playback.hide();
  }

  private void transitionChrome(float alpha) {
    if (!showChrome && !closing) return;
    bar.setAlpha(alpha);
    bottom.setAlpha(alpha);
    bar.setTranslationY(-(1f - alpha) * dp8);
    bottom.setTranslationY((1f - alpha) * dp8);
  }

  private void dismissProgress(float progress) {
    boolean active = progress > 0f;
    if (dismissing != active) {
      dismissing = active;
      a.showLibraryBehindViewer(dismissing);
      if (dismissing) {
        bar.animate().cancel();
        bottom.animate().cancel();
        if (showChrome) {
          setChromeHardwareLayer(true);
        } else {
          hideChrome(bar);
          hideChrome(bottom);
        }
      } else {
        setChromeHardwareLayer(false);
        if (showChrome) {
          bar.setVisibility(View.VISIBLE);
          bottom.setVisibility(View.VISIBLE);
        } else {
          hideChrome(bar);
          hideChrome(bottom);
        }
      }
    }
    backdrop.setAlpha(Math.round(255 * (1f - progress)));
    transitionChrome((1f - progress) * (1f - progress));
  }

  void finishOpening() {
    opening = false;
    a.getWindow().setColorMode(colorMode);
    if (firstVideoFrame) revealVideoFrame();
    if (drawable != null && image.getParent() == stage) {
      image.upgrade(drawable);
      startImageAnimation();
    }
    warmNeighbors();
  }

  private void startImageAnimation() {
    if (!paused && drawable instanceof Animatable anim) anim.start();
    if (session != null) {
      frameDelay = session.delay;
      nextFrameDeadline = 0L;
      scheduleFrame();
    }
  }

  private void updateColorMode(int requested) {
    colorMode = requested;
    if (!opening) a.getWindow().setColorMode(requested);
  }

  private void bindPlayback() {
    if (playback == null) {
      playback =
          (PlayerControlView) a.getLayoutInflater().inflate(R.layout.video_controls, bottom, false);
      bottom.addView(playback, 0);
      playback.findViewById(R.id.video_speed).setOnClickListener(v -> chooseSpeed());
    }
    playback.setPlayer(player);
    if (showChrome) playback.show();
    else playback.hide();
    updateSpeedLabel(player.getPlaybackParameters().speed);
  }

  private String formatSpeed(float speed) {
    return a.getString(
        R.string.video_speed_format, java.text.NumberFormat.getNumberInstance().format(speed));
  }

  private void updateSpeedLabel(float speed) {
    TextView label = playback.findViewById(R.id.video_speed);
    String value = formatSpeed(speed);
    label.setText(value);
    label.setContentDescription(a.getString(R.string.video_speed_description, value));
  }

  private void chooseSpeed() {
    ExoPlayer active = player;
    if (active == null || video == null) return;
    String[] labels = new String[VIDEO_SPEEDS.length];
    int selected = -1;
    for (int i = 0; i < VIDEO_SPEEDS.length; i++) {
      labels[i] = formatSpeed(VIDEO_SPEEDS[i]);
      if (active.getPlaybackParameters().speed == VIDEO_SPEEDS[i]) selected = i;
    }
    new MaterialAlertDialogBuilder(a)
        .setTitle(R.string.video_speed)
        .setSingleChoiceItems(
            labels,
            selected,
            (dialog, position) -> {
              if (player == active && video != null)
                active.setPlaybackSpeed(VIDEO_SPEEDS[position]);
              dialog.dismiss();
            })
        .show();
  }

  Library.Stack currentStack() {
    return stack;
  }

  Library.Item item() {
    return stack.members().get(member);
  }

  boolean containsAny(Set<Uri> removed) {
    for (var i : stack.allItems()) {
      if (removed.contains(i.uri())) return true;
    }
    return false;
  }

  void onItemsRemoved(Set<Uri> removed, Library.Stack replacement, Runnable onClosed) {
    if (closed || removed == null || removed.isEmpty()) return;
    for (var key : nearby.snapshot().keySet()) {
      if (removed.contains(key.uri())) nearby.remove(key);
    }
    var it = pendingPreloads.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      if (removed.contains(entry.getKey().uri())) {
        entry.getValue().cancel(false);
        it.remove();
      }
    }
    if (!containsAny(removed)) {
      leftItem = adjacentItem(-1);
      rightItem = adjacentItem(1);
      swipe.invalidatePreview();
      if (!opening && !closing) warmNeighbors();
      return;
    }
    if (replacement != null && !replacement.members().isEmpty()) {
      Library.Item previousItem = item();
      int previousIndex = member;
      boolean wasMotion = motionPlaying;
      stack = replacement;
      int keptIndex = -1;
      var members = replacement.members();
      for (int i = 0; i < members.size(); i++) {
        if (members.get(i).uri().equals(previousItem.uri())) {
          keptIndex = i;
          break;
        }
      }
      boolean motionRemoved =
          wasMotion && (replacement.motion() == null || removed.contains(previousItem.uri()));
      if (keptIndex >= 0 && !motionRemoved) {
        member = keptIndex;
        currentItem = item();
        leftItem = adjacentItem(-1);
        rightItem = adjacentItem(1);
        burst.show(stack.members(), member);
        caption.setText(captionFor(item()));
        controls();
        swipe.invalidatePreview();
        if (!opening && !closing) warmNeighbors();
      } else {
        member = Math.min(previousIndex, members.size() - 1);
        show();
        swipe.invalidatePreview();
      }
      return;
    }
    dismissAfterRemoval(onClosed);
  }

  private void dismissAfterRemoval(Runnable onClosed) {
    if (closed) return;
    closing = true;
    updatePaused();
    if (transition != null) {
      transition.cancel();
      transition = null;
      setChromeHardwareLayer(false);
    }
    if (exit != null) {
      exit.removeAllListeners();
      exit.cancel();
      exit = null;
      setChromeHardwareLayer(false);
      setSwipeHardwareLayer(false);
    }
    swipe.stopMotion();
    image.stopMotion();
    if (videoZoom != null) videoZoom.stopMotion();
    detailRequest++;
    detailScheduled = false;
    main.removeCallbacks(loadDetail);
    cancelPendingFrame();
    bar.animate().cancel();
    bottom.animate().cancel();
    int duration = a.settings.duration(160);
    if (duration == 0) {
      setChromeHardwareLayer(false);
      setSwipeHardwareLayer(false);
      onClosed.run();
      return;
    }
    a.showLibraryBehindViewer(true);
    boolean videoSurface =
        video != null
            && video.getVisibility() == View.VISIBLE
            && video.getVideoSurfaceView() instanceof SurfaceView;
    float background = backdrop.getAlpha() / 255f;
    float chrome = bar.getVisibility() == View.VISIBLE ? bar.getAlpha() : 0f;
    if (chrome > 0f) setChromeHardwareLayer(true);
    if (!videoSurface) setSwipeHardwareLayer(true);
    exit = ValueAnimator.ofFloat(0f, 1f);
    exit.setDuration(duration);
    exit.setInterpolator(Motion.EMPHASIZED);
    exit.addUpdateListener(
        animation -> {
          float t = (float) animation.getAnimatedValue(), remaining = 1f - t;
          float scale = videoSurface ? Math.max(.001f, remaining) : 1f - .12f * t;
          swipe.setScaleX(scale);
          swipe.setScaleY(scale);
          if (!videoSurface) swipe.setAlpha(remaining);
          backdrop.setAlpha(Math.round(255 * background * remaining));
          transitionChrome(chrome * remaining);
        });
    exit.addListener(
        new AnimatorListenerAdapter() {
          private boolean canceled;

          @Override
          public void onAnimationCancel(Animator animation) {
            canceled = true;
            setChromeHardwareLayer(false);
            setSwipeHardwareLayer(false);
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            exit = null;
            setChromeHardwareLayer(false);
            setSwipeHardwareLayer(false);
            if (!canceled) onClosed.run();
          }
        });
    exit.start();
  }

  private Bitmap previewFor(Library.Item item) {
    if (item == null) return null;
    CachedEntry entry = nearby.get(item);
    return entry != null ? entry.bitmap : a.images.cached(item, a.tileEdge());
  }

  private Library.Item adjacentItem(int delta) {
    int n = member + delta;
    if (n >= 0 && n < stack.members().size()) return stack.members().get(n);
    var next = a.neighbor(stack, delta);
    return next == null ? null : next.members().get(delta > 0 ? 0 : next.members().size() - 1);
  }

  private void warmNeighbors() {
    warm(rightItem);
    warm(leftItem);
  }

  private boolean isNearbyOrCurrent(Library.Item candidate) {
    return candidate != null
        && (candidate.equals(currentItem)
            || candidate.equals(leftItem)
            || candidate.equals(rightItem));
  }

  private void closeSessionAsync(Images.Session old) {
    if (old == null) return;
    if (!metadata.isShutdown()) {
      try {
        metadata.execute(old::close);
        return;
      } catch (RejectedExecutionException ignored) {
      }
    }
    old.close();
  }

  private void warm(Library.Item candidate) {
    if (closed || preloader.isShutdown() || candidate == null || nearby.get(candidate) != null)
      return;
    Future<?> existing = pendingPreloads.get(candidate);
    if (existing != null && !existing.isDone()) return;
    if (candidate.video()) {
      var job = a.images.thumbnail(candidate, a.tileEdge(), b -> {});
      if (job != null) pendingPreloads.put(candidate, job);
      return;
    }
    pendingPreloads.put(
        candidate,
        preloader.submit(
            () -> {
              if (closed || !isNearbyOrCurrent(candidate) || nearby.get(candidate) != null) return;
              try {
                int edge =
                    Math.min(
                        1600,
                        Math.max(
                            a.getResources().getDisplayMetrics().heightPixels,
                            a.getResources().getDisplayMetrics().widthPixels));
                Bitmap b;
                if (candidate.jxl()) {
                  try (Images.Session preview = new Images.Session(a, candidate, edge, 0)) {
                    b = preview.render(0);
                  }
                } else {
                  b =
                      ImageDecoder.decodeBitmap(
                          Images.source(a, candidate),
                          (dec, im, src) -> Images.scale(dec, im.getSize(), edge));
                }
                if (!closed && b != null && b.getAllocationByteCount() <= nearby.maxSize() / 2) {
                  b.prepareToDraw();
                  if (nearby.get(candidate) == null) {
                    nearby.put(candidate, new CachedEntry(b, false, 0, 0, false));
                  }
                  main.post(
                      () -> {
                        if (!closed
                            && !closing
                            && candidate.equals(item())
                            && drawable == null
                            && !motionPlaying
                            && image.getParent() == stage)
                          image.display(new BitmapDrawable(a.getResources(), b), true);
                      });
                }
              } catch (Exception | OutOfMemoryError ignored) {
              }
            }));
  }

  void openFrom(ImageView tile, Runnable finished, Runnable canceled) {
    int duration = a.settings.duration(325);
    if (duration == 0 || !(tile.getDrawable() instanceof BitmapDrawable source)) {
      finished.run();
      return;
    }
    Bitmap bitmap = source.getBitmap();
    if (!item().video()) image.display(new BitmapDrawable(a.getResources(), bitmap), true);
    else if (video != null) showVideoPoster(bitmap);
    if (showChrome) setChromeHardwareLayer(true);
    transition =
        new TileTransition(
            view,
            swipe,
            tile,
            bitmap,
            true,
            duration,
            backdrop,
            this::transitionChrome,
            arrived -> {
              transition = null;
              setChromeHardwareLayer(false);
              if (arrived) finished.run();
              else if (interruptedClose != null) interruptedClose.run();
              else canceled.run();
            });
    transition.start();
  }

  void closeTo(ImageView tile, float velocityX, float velocityY, Runnable finished) {
    if (closing) return;
    closing = true;
    if (transition != null) {
      interruptedClose = finished;
      transition.returnToTile();
      return;
    }
    boolean zoomed = videoZoom != null ? videoZoom.isZoomed() : image.isZoomed();
    int duration = a.settings.duration(zoomed ? 330 : 285);
    if (duration == 0) {
      setChromeHardwareLayer(false);
      finished.run();
      return;
    }
    swipe.stopMotion();
    image.stopMotion();
    if (videoZoom != null) videoZoom.stopMotion();
    detailRequest++;
    detailScheduled = false;
    main.removeCallbacks(loadDetail);
    bar.animate().cancel();
    bottom.animate().cancel();
    float background = backdrop.getAlpha() / 255f;
    float chrome = bar.getVisibility() == View.VISIBLE ? bar.getAlpha() : 0f;
    if (video != null && video.getVideoSurfaceView() instanceof SurfaceView surface) {
      closeVideo(surface, tile, duration, background, chrome, velocityX, velocityY, finished);
    } else if (image.getParent() == stage && image.getDrawable() != null) {
      RectF bounds = new RectF();
      image.imageBounds(bounds);
      closeMedia(
          tile, image, bounds, null, duration, background, chrome, velocityX, velocityY, finished);
    } else {
      fadeOut(background, chrome, velocityX, velocityY, finished);
    }
  }

  private void closeVideo(
      SurfaceView surface,
      ImageView tile,
      int duration,
      float background,
      float chrome,
      float velocityX,
      float velocityY,
      Runnable finished) {
    Runnable fallback = () -> fadeOut(background, chrome, velocityX, velocityY, finished);
    if (!firstVideoFrame || !surface.getHolder().getSurface().isValid()) {
      if (poster != null && poster.getDrawable() != null) {
        RectF bounds = new RectF(poster.getDrawable().getBounds());
        poster.getImageMatrix().mapRect(bounds);
        closeVideoFrame(
            tile, poster, bounds, duration, background, chrome, velocityX, velocityY, finished);
      } else {
        fallback.run();
      }
      return;
    }

    Matrix surfaceToStage = new Matrix(), stageToWindow = new Matrix();
    surface.transformMatrixToGlobal(surfaceToStage);
    stage.transformMatrixToGlobal(stageToWindow);
    if (!stageToWindow.invert(stageToWindow)) {
      fallback.run();
      return;
    }
    surfaceToStage.postConcat(stageToWindow);
    RectF bounds = new RectF(0, 0, surface.getWidth(), surface.getHeight());
    surfaceToStage.mapRect(bounds);
    Rect frameSize = surface.getHolder().getSurfaceFrame();
    if (frameSize.isEmpty() || bounds.isEmpty()) {
      fallback.run();
      return;
    }
    float scale =
        Math.min(
            1f, (float) VIDEO_FRAME_MAX_EDGE / Math.max(frameSize.width(), frameSize.height()));
    int width = Math.max(1, Math.round(frameSize.width() * scale));
    int height = Math.max(1, Math.round(frameSize.height() * scale));
    Format format = player.getVideoFormat();
    boolean hdr = format != null && ColorInfo.isTransferHdr(format.colorInfo);
    try {
      Bitmap frame =
          Bitmap.createBitmap(
              width,
              height,
              hdr ? Bitmap.Config.RGBA_F16 : Bitmap.Config.ARGB_8888,
              false,
              ColorSpace.get(hdr ? ColorSpace.Named.EXTENDED_SRGB : ColorSpace.Named.SRGB));
      // Keep the playback surface visible until its replacement is ready to draw.
      main.postDelayed(fallback, VIDEO_FRAME_TIMEOUT_MS);
      PixelCopy.request(
          surface,
          frame,
          result -> {
            if (closed || !main.hasCallbacks(fallback)) return;
            main.removeCallbacks(fallback);
            if (result != PixelCopy.SUCCESS) {
              fallback.run();
              return;
            }
            ImageView still = new ImageView(a);
            Matrix transform = new Matrix();
            transform.setRectToRect(new RectF(0, 0, width, height), bounds, Matrix.ScaleToFit.FILL);
            still.setScaleType(ImageView.ScaleType.MATRIX);
            still.setImageBitmap(frame);
            still.setImageMatrix(transform);
            still.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            stage.addView(still, -1, -1);
            closeVideoFrame(
                tile, still, bounds, duration, background, chrome, velocityX, velocityY, finished);
          },
          main);
    } catch (IllegalArgumentException | OutOfMemoryError ignored) {
      main.removeCallbacks(fallback);
      fallback.run();
    }
  }

  private void closeVideoFrame(
      ImageView tile,
      ImageView still,
      RectF bounds,
      int duration,
      float background,
      float chrome,
      float velocityX,
      float velocityY,
      Runnable finished) {
    // Use the visible crop as the starting rectangle, including any zoom and pan.
    if (!bounds.intersect(0, 0, stage.getWidth(), stage.getHeight())) bounds.setEmpty();
    Bitmap thumbnail =
        tile != null && tile.getDrawable() instanceof BitmapDrawable b ? b.getBitmap() : null;
    video.setVisibility(View.INVISIBLE);
    closeMedia(
        tile,
        still,
        bounds,
        thumbnail,
        duration,
        background,
        chrome,
        velocityX,
        velocityY,
        finished);
  }

  private void closeMedia(
      ImageView tile,
      View media,
      RectF bounds,
      Bitmap thumbnail,
      int duration,
      float background,
      float chrome,
      float velocityX,
      float velocityY,
      Runnable finished) {
    if (tile != null
        && tile.isAttachedToWindow()
        && tile.getLocalVisibleRect(new Rect())
        && !swipe.isPaging()
        && !bounds.isEmpty()) {
      if (chrome > 0f) setChromeHardwareLayer(true);
      transition =
          new TileTransition(
              view,
              swipe,
              tile,
              thumbnail,
              false,
              duration,
              backdrop,
              this::transitionChrome,
              arrived -> {
                transition = null;
                setChromeHardwareLayer(false);
                finished.run();
              });
      transition.startFrom(media, bounds, background, chrome, velocityX, velocityY);
    } else {
      fadeOut(background, chrome, velocityX, velocityY, finished);
    }
  }

  private void fadeOut(
      float background, float chrome, float velocityX, float velocityY, Runnable finished) {
    int duration = a.settings.duration(230);
    if (duration == 0) {
      setChromeHardwareLayer(false);
      setSwipeHardwareLayer(false);
      finished.run();
      return;
    }
    boolean videoSurface =
        video != null
            && video.getVisibility() == View.VISIBLE
            && video.getVideoSurfaceView() instanceof SurfaceView;
    boolean fromDismiss = swipe.dismissFraction() > 0f;
    float travelX = fromDismiss ? Math.max(-dp46, Math.min(dp46, velocityX * .020f)) : 0f;
    float travelY = fromDismiss ? dp54 + Math.min(dp46, Math.max(0f, velocityY) * .024f) : dp18;
    float dragX = stage.getTranslationX(), dragY = stage.getTranslationY();
    if (chrome > 0f) setChromeHardwareLayer(true);
    if (!videoSurface) setSwipeHardwareLayer(true);
    exit = ValueAnimator.ofFloat(0f, 1f);
    exit.setDuration(duration);
    exit.setInterpolator(Motion.EMPHASIZED);
    exit.addUpdateListener(
        animation -> {
          float t = (float) animation.getAnimatedValue(), remaining = 1f - t;
          // Keep an uncopied video surface opaque on Android versions without surface alpha.
          float scale = videoSurface ? Math.max(.001f, remaining) : 1f - .13f * t;
          swipe.setScaleX(scale);
          swipe.setScaleY(scale);
          // Preserve the drag offset in screen coordinates as the outer viewport shrinks.
          swipe.setTranslationX(dragX * (1f - scale) + travelX * t);
          swipe.setTranslationY(dragY * (1f - scale) + travelY * t);
          if (!videoSurface) swipe.setAlpha(remaining);
          backdrop.setAlpha(Math.round(255 * background * remaining));
          transitionChrome(chrome * remaining);
        });
    exit.addListener(
        new AnimatorListenerAdapter() {
          private boolean canceled;

          @Override
          public void onAnimationCancel(Animator animation) {
            canceled = true;
            setChromeHardwareLayer(false);
            setSwipeHardwareLayer(false);
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            exit = null;
            setChromeHardwareLayer(false);
            setSwipeHardwareLayer(false);
            if (!canceled) finished.run();
          }
        });
    exit.start();
  }

  private void loadDetail() {
    detailScheduled = false;
    if (!image.isZoomed()) return;
    long remaining = 90L - (SystemClock.uptimeMillis() - lastViewportChangeMs);
    if (remaining > 0L) {
      detailScheduled = true;
      main.postDelayed(loadDetail, remaining);
      return;
    }
    RectF normalized = image.viewport();
    if (normalized == null || drawable == null || drawable instanceof Animatable || motionPlaying)
      return;
    var selected = item();
    var active = session;
    if (active != null
        && (!selected.jxl()
            || active.channel >= 0
            || info.optInt("frames", 1) != 1
            || !info.isNull("gainmap"))) return;
    int sw = sourceWidth, sh = sourceHeight;
    if (sw <= 0 || sh <= 0) return;
    float scale = Math.min(1f, image.sourceScale());
    if (scale <= (float) drawable.getIntrinsicWidth() / sw * 1.04f
        || image.detailCovers(normalized, scale)) return;
    // Keep a margin around the visible crop so nearby pans can reuse the sharp pixels.
    normalized.inset(-normalized.width() * .12f, -normalized.height() * .12f);
    Rect area =
        new Rect(
            Math.max(0, (int) Math.floor(normalized.left * sw)),
            Math.max(0, (int) Math.floor(normalized.top * sh)),
            Math.min(sw, (int) Math.ceil(normalized.right * sw)),
            Math.min(sh, (int) Math.ceil(normalized.bottom * sh)));
    if (area.isEmpty()) return;
    int w = Math.max(1, Math.round(area.width() * scale)),
        h = Math.max(1, Math.round(area.height() * scale));
    int task = detailRequest, token = generation;
    boolean jxlOpaque =
        active != null
            && (info == null
                || info.optJSONArray("channels") == null
                || info.optJSONArray("channels").length() == 0);
    if (closed || worker.isShutdown()) return;
    worker.execute(
        () -> {
          if (task != detailRequest || token != generation) return;
          try {
            Bitmap b;
            if (active != null) b = active.detail(area, w, h);
            else
              b =
                  ImageDecoder.decodeBitmap(
                      Images.source(a, selected),
                      (dec, im, src) -> {
                        int tw = Math.max(1, Math.round(sw * scale)),
                            th = Math.max(1, Math.round(sh * scale));
                        dec.setTargetSize(tw, th);
                        int left = Math.min(tw - 1, Math.round(area.left * scale)),
                            top = Math.min(th - 1, Math.round(area.top * scale));
                        dec.setCrop(
                            new Rect(left, top, Math.min(tw, left + w), Math.min(th, top + h)));
                      });
            if (task != detailRequest || token != generation) return;
            boolean opaque = active != null ? jxlOpaque : !b.hasAlpha();
            b.prepareToDraw();
            RectF drawn =
                new RectF(
                    (float) area.left / sw,
                    (float) area.top / sh,
                    (float) area.right / sw,
                    (float) area.bottom / sh);
            main.post(
                () -> {
                  if (task == detailRequest && token == generation) image.detail(b, drawn, opaque);
                });
          } catch (Exception | OutOfMemoryError ignored) {
          }
        });
  }

  private void probeMotionPhoto(Library.Item item, int token, CachedEntry entry) {
    if (closed
        || a.inTrash()
        || metadata.isShutdown()
        || item.jxl()
        || !(item.mime().equals("image/jpeg")
            || item.name().toLowerCase(Locale.ROOT).matches(".*\\.jpe?g"))) return;
    metadata.execute(
        () -> {
          if (closed || token != generation) return;
          try (InputStream stream = a.getContentResolver().openInputStream(item.uri())) {
            if (stream != null) {
              byte[] xml = new ExifInterface(stream).getAttributeBytes(ExifInterface.TAG_XMP);
              boolean live = false;
              if (xml != null) {
                String xmp = new String(xml, StandardCharsets.UTF_8);
                live =
                    xmp.matches("(?s).*(?:MotionPhoto|MicroVideo)=[\"']1[\"'].*")
                        || xmp.contains(">MotionPhoto<")
                        || xmp.contains(":MotionPhoto>1<")
                        || xmp.contains(":MicroVideo>1<");
              }
              if (entry != null) entry.motionPhoto = live;
              if (live) {
                main.post(
                    () -> {
                      if (token == generation && !closing) {
                        embedded = true;
                        controls();
                      }
                    });
              }
            }
          } catch (Exception ignored) {
          }
        });
  }

  private String captionFor(Library.Item item) {
    if (a.inTrash()) {
      String expiry = a.trashExpiryLabel(item);
      String album = Library.album(item);
      StringBuilder text = new StringBuilder("In Trash");
      if (expiry != null && !expiry.isEmpty()) text.append(" · ").append(expiry);
      if (!album.isEmpty()) text.append(" · ").append(album);
      return text.toString();
    }
    return stack.members().size() > 1
        ? "Burst · " + (member + 1) + " of " + stack.members().size()
        : Library.album(item);
  }

  void show() {
    show(null);
  }

  private void show(Bitmap stripPreview) {
    var item = item();
    var nextLeft = adjacentItem(-1);
    var nextRight = adjacentItem(1);
    reset(!item.video(), item, nextLeft, nextRight);
    int token = generation;
    if (!opening) warmNeighbors();
    burst.show(stack.members(), member);
    String nextName = item.name();
    String nextCaption = captionFor(item);
    boolean headerChanged =
        hasShownItem
            && !opening
            && (!nextName.contentEquals(name.getText())
                || !nextCaption.contentEquals(caption.getText()));
    name.setText(nextName);
    caption.setText(nextCaption);
    hasShownItem = true;
    if (headerChanged && showChrome) animateHeaderCrossfade();
    controls();
    if (item.video()) {
      play(item, false);
      return;
    }
    if (image.getParent() != stage) stage.addView(image, -1, -1);
    CachedEntry cachedEntry = nearby.get(item);
    if (cachedEntry != null && cachedEntry.fullRes && !item.jxl()) {
      BitmapDrawable ready = new BitmapDrawable(a.getResources(), cachedEntry.bitmap);
      drawable = ready;
      sourceWidth = cachedEntry.sourceWidth;
      sourceHeight = cachedEntry.sourceHeight;
      image.sourceSize(sourceWidth, sourceHeight);
      updateColorMode(
          cachedEntry.hasGainmap
              ? ActivityInfo.COLOR_MODE_HDR
              : ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT);
      if (!opening || image.getDrawable() == null) image.display(ready, true);
      if (cachedEntry.motionPhoto != null) {
        embedded = cachedEntry.motionPhoto;
        if (embedded) controls();
      } else {
        probeMotionPhoto(item, token, cachedEntry);
      }
      return;
    }
    Bitmap preferred =
        cachedEntry != null ? cachedEntry.bitmap : a.images.cached(item, a.tileEdge());
    Bitmap cached = preferred == null ? stripPreview : preferred;
    if (cached != null) image.display(new BitmapDrawable(a.getResources(), cached), true);
    ProgressBar spinner = null;
    if (cached == null) {
      spinner = new ProgressBar(a);
      stage.addView(spinner, new FrameLayout.LayoutParams(a.dp(38), a.dp(38), Gravity.CENTER));
      int fadeIn = a.settings.duration(140);
      if (fadeIn > 0) {
        spinner.setAlpha(0f);
        spinner
            .animate()
            .alpha(1f)
            .setStartDelay(80)
            .setDuration(fadeIn)
            .setInterpolator(Motion.DECELERATE)
            .start();
      }
    }
    final ProgressBar loadingSpinner = spinner;
    var metrics = a.getResources().getDisplayMetrics();
    int viewportWidth = swipe.getWidth() > 0 ? swipe.getWidth() : metrics.widthPixels;
    int viewportHeight = swipe.getHeight() > 0 ? swipe.getHeight() : metrics.heightPixels;
    int edge = Math.min(4096, Math.round(1.35f * Math.max(viewportWidth, viewportHeight)));
    boolean wide = a.getResources().getConfiguration().isScreenWideColorGamut();
    boolean hdr = a.getWindowManager().getDefaultDisplay().isHdr() && Build.VERSION.SDK_INT >= 34;
    int display = hdr ? 2 : wide ? 1 : 3;
    if (closed || worker.isShutdown()) return;
    worker.execute(
        () -> {
          if (token != generation) return;
          Images.Session decoder = null;
          try {
            if (cached == null && item.jxl() && item.size() > 2 * 1024 * 1024) {
              Bitmap preview = Images.preview(a, item, 384);
              if (preview != null) {
                preview.prepareToDraw();
                main.post(
                    () -> {
                      if (token == generation
                          && !closing
                          && (!opening || image.getDrawable() == null)) {
                        if (loadingSpinner != null) stage.removeView(loadingSpinner);
                        image.upgrade(new BitmapDrawable(a.getResources(), preview));
                      }
                    });
              }
            }
            int[] dimensions = new int[2];
            Drawable d = null;
            boolean cameraPreview = false;
            if (!item.jxl()) {
              try {
                d =
                    ImageDecoder.decodeDrawable(
                        Images.source(a, item),
                        (dec, im, source) -> {
                          dimensions[0] = im.getSize().getWidth();
                          dimensions[1] = im.getSize().getHeight();
                          Images.scaleForViewer(dec, im.getSize(), viewportWidth, viewportHeight);
                        });
              } catch (IOException | IllegalArgumentException ignored) {
              }
            }
            if (d == null && item.cameraRaw()) {
              Bitmap preview = Images.rawPreview(a, item);
              if (preview != null) {
                d = new BitmapDrawable(a.getResources(), preview);
                cameraPreview = true;
              }
            }
            final boolean usingRawPreview = cameraPreview;
            if (d == null) {
              decoder = new Images.Session(a, item, edge, display);
              d = new BitmapDrawable(a.getResources(), decoder.render(0));
            }
            if (token != generation) {
              if (decoder != null) decoder.close();
              return;
            }
            if (d instanceof BitmapDrawable still) still.getBitmap().prepareToDraw();
            Images.Session ready = decoder;
            Drawable result = d;
            main.post(
                () -> {
                  if (token != generation) {
                    closeSessionAsync(ready);
                    return;
                  }
                  session = ready;
                  if (closing) return;
                  info = ready == null ? null : ready.info;
                  drawable = result;
                  sourceWidth = info != null ? info.optInt("width") : dimensions[0];
                  sourceHeight = info != null ? info.optInt("height") : dimensions[1];
                  image.sourceSize(sourceWidth, sourceHeight);
                  boolean hasGainmap =
                      Build.VERSION.SDK_INT >= 34
                          && result instanceof BitmapDrawable b
                          && b.getBitmap().hasGainmap();
                  CachedEntry storedEntry = null;
                  if (result instanceof BitmapDrawable still
                      && still.getBitmap().getAllocationByteCount() <= nearby.maxSize() / 2) {
                    boolean cacheFullRes = !item.jxl() && ready == null && !usingRawPreview;
                    storedEntry =
                        new CachedEntry(
                            still.getBitmap(), cacheFullRes, sourceWidth, sourceHeight, hasGainmap);
                    nearby.put(item, storedEntry);
                  }
                  if (usingRawPreview && !a.inTrash()) caption.setText("Embedded RAW preview");
                  boolean needsHdr =
                      (info != null && info.optString("space").startsWith("BT2020")) || hasGainmap;
                  updateColorMode(
                      needsHdr
                          ? ActivityInfo.COLOR_MODE_HDR
                          : ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT);
                  if (loadingSpinner != null) stage.removeView(loadingSpinner);
                  if (!opening || image.getDrawable() == null) image.upgrade(result);
                  if (!opening) startImageAnimation();
                  probeMotionPhoto(item, token, storedEntry);
                });
          } catch (Exception | OutOfMemoryError e) {
            if (decoder != null) decoder.close();
            main.post(
                () -> {
                  if (token == generation && !closing) error(e.getMessage());
                });
          }
        });
  }

  private void cancelPendingFrame() {
    if (pendingFrameCallback != null) {
      choreographer.removeFrameCallback(pendingFrameCallback);
      pendingFrameCallback = null;
    }
  }

  private void scheduleVsyncPresent(Runnable present) {
    cancelPendingFrame();
    pendingFrameCallback =
        frameTimeNanos -> {
          pendingFrameCallback = null;
          present.run();
        };
    choreographer.postFrameCallback(pendingFrameCallback);
  }

  private void presentFrame(int index, long delay, int slot, Bitmap bitmap) {
    if (index == 0) loops++;
    frame = index;
    frameDelay = delay;
    animSlot = slot;
    BitmapDrawable slotDrawable = animDrawables[slot];
    if (animBitmaps[slot] != bitmap || slotDrawable == null) {
      animBitmaps[slot] = bitmap;
      slotDrawable = new BitmapDrawable(a.getResources(), bitmap);
      animDrawables[slot] = slotDrawable;
    }
    image.display(slotDrawable, false);
    scheduleFrame();
  }

  private void scheduleFrame() {
    if (paused
        || closing
        || session == null
        || session.channel >= 0
        || animationFinished
        || info.optInt("frames") < 2) return;
    int next = frame + 1;
    if (next >= info.optInt("frames")) {
      int limit = info.optInt("loops", 1);
      if (limit > 0 && loops + 1 >= limit) {
        animationFinished = true;
        return;
      }
      next = 0;
    }
    final int index = next, token = generation, epoch = animationEpoch;
    final Images.Session active = session;
    long now = SystemClock.uptimeMillis();
    long delayMs = Math.max(1L, frameDelay);
    if (nextFrameDeadline == 0L) {
      nextFrameDeadline = now + delayMs;
    } else {
      nextFrameDeadline += delayMs;
      // Avoid burst catch-up after long background stalls or slow frames.
      if (now - nextFrameDeadline > 200L) nextFrameDeadline = now;
    }
    final long targetDeadline = nextFrameDeadline;
    // Strict 3-slot ring buffer: slot (animSlot + 1) % 3 was last drawn >= 2 frames ago,
    // so neither ImageView nor RenderThread is reading it while worker renders into it.
    final int nextSlot = (animSlot + 1) % ANIM_BUFFERS;
    final Bitmap reuse = animBitmaps[nextSlot];
    if (closed || worker.isShutdown()) return;
    worker.execute(
        () -> {
          try {
            if (token != generation || epoch != animationEpoch || paused || closing) return;
            Bitmap bitmap = active.render(index, reuse);
            long delay = active.delay;
            if (token != generation || epoch != animationEpoch || paused || closing) return;
            bitmap.prepareToDraw();
            Runnable present =
                () -> {
                  if (token != generation || epoch != animationEpoch || paused || closing) return;
                  presentFrame(index, delay, nextSlot, bitmap);
                };
            long remaining = targetDeadline - SystemClock.uptimeMillis();
            if (remaining <= 4L) {
              main.post(
                  () -> {
                    if (token == generation && epoch == animationEpoch && !paused && !closing)
                      scheduleVsyncPresent(present);
                  });
            } else {
              main.postAtTime(
                  () -> {
                    if (token == generation && epoch == animationEpoch && !paused && !closing)
                      scheduleVsyncPresent(present);
                  },
                  this,
                  targetDeadline - 4L);
            }
          } catch (Exception | OutOfMemoryError e) {
            main.post(
                () -> {
                  if (token == generation && epoch == animationEpoch) error(e.getMessage());
                });
          }
        });
  }

  private boolean canStep(int delta) {
    int next = member + delta;
    return (next >= 0 && next < stack.members().size()) || a.neighbor(stack, delta) != null;
  }

  private void step(int delta) {
    if (closing) return;
    int next = member + delta;
    if (next < 0 || next >= stack.members().size()) {
      var adjacent = a.neighbor(stack, delta);
      if (adjacent == null) {
        swipe.reset();
        return;
      }
      stack = adjacent;
      next = delta > 0 ? 0 : stack.members().size() - 1;
    }
    member = next;
    show();
  }

  private void controls() {
    boolean trash = a.inTrash();
    restoreButton.setVisibility(trash ? View.VISIBLE : View.GONE);
    trashDeleteButton.setVisibility(trash ? View.VISIBLE : View.GONE);
    favoriteButton.setVisibility(trash ? View.GONE : View.VISIBLE);
    shareButton.setVisibility(trash ? View.GONE : View.VISIBLE);
    deleteButton.setVisibility(trash ? View.GONE : View.VISIBLE);
    if (trash) {
      motionButton.setVisibility(View.GONE);
      return;
    }
    boolean fav = a.isFavorite(item());
    favoriteButton.setImageResource(fav ? R.drawable.ic_heart : R.drawable.ic_heart_outline);
    String favDescription = fav ? "Remove from favorites" : "Add to favorites";
    favoriteButton.setContentDescription(favDescription);
    favoriteButton.setTooltipText(favDescription);
    favoriteButton.setImageTintList(fav ? primaryTint : inkTint);
    boolean hasMotion = embedded || stack.motion() != null;
    motionButton.setVisibility(hasMotion ? View.VISIBLE : View.GONE);
    if (hasMotion) motionButton.setText(motionPlaying ? "Show photo" : "Play live");
    String deleteDescription = a.canMoveToTrash(item()) ? "Move to Trash" : "Delete permanently";
    deleteButton.setContentDescription(deleteDescription);
    deleteButton.setTooltipText(deleteDescription);
  }

  private void play(Library.Item media, boolean embeddedFile) {
    detachVideo();
    animationEpoch++;
    cancelPendingFrame();
    if (drawable instanceof Animatable anim) anim.stop();
    Bitmap preview =
        item().video()
            ? previewFor(media)
            : image.getDrawable() instanceof BitmapDrawable still ? still.getBitmap() : null;
    clearStage(false);
    motionPlaying = !item().video();
    updateColorMode(ActivityInfo.COLOR_MODE_HDR);
    video = (PlayerView) a.getLayoutInflater().inflate(R.layout.video_player, stage, false);
    video.setShutterBackgroundColor(a.color(R.color.surface));
    video.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
    videoZoom = new ZoomVideo(a, video, this::toggleChrome);
    stage.addView(video, -1, -1);
    if (preview != null) showVideoPoster(preview);
    if (player == null) {
      player =
          new ExoPlayer.Builder(a)
              .setSeekBackIncrementMs(10_000)
              .setSeekForwardIncrementMs(10_000)
              .build();
      player.setAudioAttributes(AudioAttributes.DEFAULT, true);
      player.addListener(playerListener);
    } else {
      player.setPlaybackSpeed(1f);
    }
    video.setPlayer(player);
    bindPlayback();
    MediaItem source = MediaItem.fromUri(media.uri());
    if (embeddedFile)
      player.setMediaSource(
          new ProgressiveMediaSource.Factory(
                  new DefaultDataSource.Factory(a), () -> new JpegExtractor[] {new JpegExtractor()})
              .createMediaSource(source));
    else player.setMediaItem(source);
    player.prepare();
    player.setPlayWhenReady(!paused);
    controls();
  }

  private void showVideoPoster(Bitmap bitmap) {
    if (poster == null) {
      poster = new ImageView(a);
      poster.setScaleType(ImageView.ScaleType.FIT_CENTER);
      poster.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
      stage.addView(poster, -1, -1);
    }
    poster.setImageBitmap(bitmap);
  }

  private void revealVideoFrame() {
    if (opening || poster == null) return;
    ImageView placeholder = poster;
    poster = null;
    int duration = a.settings.duration(130);
    if (duration == 0) stage.removeView(placeholder);
    else
      placeholder
          .animate()
          .withLayer()
          .alpha(0f)
          .setDuration(duration)
          .setInterpolator(Motion.DECELERATE)
          .withEndAction(() -> stage.removeView(placeholder))
          .start();
  }

  private void detachVideo() {
    poster = null;
    firstVideoFrame = false;
    if (playback != null) {
      playback.setPlayer(null);
      playback.hide();
    }
    if (video != null) {
      video.setPlayer(null);
      video = null;
    }
    videoZoom = null;
    if (player != null) {
      player.stop();
      player.clearMediaItems();
    }
  }

  private void releasePlayer() {
    detachVideo();
    if (player != null) {
      player.removeListener(playerListener);
      player.release();
      player = null;
    }
  }

  private void error(String message) {
    if (closing) return;
    detachVideo();
    clearStage(false);
    TextView t =
        Ui.label(
            a,
            "Couldn’t display this file" + (message == null ? "" : "\n" + message),
            16,
            a.color(R.color.ink));
    Ui.pad(t, 24, 0, 24, 0);
    t.setGravity(Gravity.CENTER);
    t.setOnClickListener(v -> toggleChrome());
    stage.addView(t, -1, -1);
  }

  private void clearStage(boolean keepImage) {
    for (int i = stage.getChildCount() - 1; i >= 0; i--) {
      View child = stage.getChildAt(i);
      if (keepImage && child == image) continue;
      stage.removeViewAt(i);
    }
  }

  private void reset(
      boolean keepImage, Library.Item nextCurrent, Library.Item nextLeft, Library.Item nextRight) {
    swipe.reset();
    image.stopMotion();
    detailRequest++;
    detailScheduled = false;
    main.removeCallbacks(loadDetail);
    image.clearDetail();
    sourceWidth = 0;
    sourceHeight = 0;
    image.sourceSize(0, 0);
    currentItem = nextCurrent;
    leftItem = nextLeft;
    rightItem = nextRight;
    var it = pendingPreloads.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      if (entry.getValue().isDone() || !isNearbyOrCurrent(entry.getKey())) {
        entry.getValue().cancel(false);
        it.remove();
      }
    }
    generation++;
    animationEpoch++;
    cancelPendingFrame();
    main.removeCallbacksAndMessages(this);
    Arrays.fill(animBitmaps, null);
    Arrays.fill(animDrawables, null);
    animSlot = 0;
    nextFrameDeadline = 0L;
    detachVideo();
    if (session != null) {
      Images.Session old = session;
      session = null;
      closeSessionAsync(old);
    }
    if (drawable instanceof Animatable anim) anim.stop();
    drawable = null;
    image.setImageDrawable(null);
    info = null;
    embedded = false;
    motionPlaying = false;
    animationFinished = false;
    frame = 0;
    loops = 0;
    clearStage(keepImage);
  }

  private void updatePaused() {
    boolean shouldPause = lifecyclePaused || dialogPaused || closing || closed;
    if (shouldPause == paused) return;
    paused = shouldPause;
    if (paused) {
      animationEpoch++;
      cancelPendingFrame();
      nextFrameDeadline = 0L;
      if (drawable instanceof Animatable anim) anim.stop();
      if (player != null && video != null) {
        resumePlayer = player.getPlayWhenReady();
        player.pause();
      }
    } else {
      if (player != null && video != null && resumePlayer) player.play();
      if (!opening) {
        if (drawable instanceof Animatable anim) anim.start();
        nextFrameDeadline = 0L;
        scheduleFrame();
      }
    }
  }

  void pause() {
    lifecyclePaused = true;
    updatePaused();
  }

  void resume() {
    lifecyclePaused = false;
    updatePaused();
  }

  void setDialogPaused(boolean dialogOpen) {
    dialogPaused = dialogOpen;
    updatePaused();
  }

  void close() {
    closed = true;
    if (exit != null) {
      exit.removeAllListeners();
      exit.cancel();
      exit = null;
    }
    if (transition != null) transition.cancel();
    favoriteButton.animate().cancel();
    headerLabels.animate().cancel();
    setChromeHardwareLayer(false);
    setSwipeHardwareLayer(false);
    reset(false, null, null, null);
    releasePlayer();
    preloader.shutdownNow();
    nearby.evictAll();
    metadata.shutdown();
    worker.shutdown();
  }

  private void details() {
    Library.Item selected = item();
    JSONObject nativeInfo = info;
    BottomSheetDialog dialog = new BottomSheetDialog(a);
    ScrollView scroll = new ScrollView(a);
    LinearLayout list = Ui.column(a);
    Ui.pad(list, 24, 20, 24, 28);
    scroll.addView(list);
    dialog.setContentView(scroll);
    TextView title = Ui.label(a, "File details", 26, a.color(R.color.ink));
    list.addView(title);
    boolean inTrash = a.inTrash();
    field(list, "Name", selected.name());
    if (inTrash) {
      field(list, "Status", "In Trash");
      String album = Library.album(selected);
      if (!album.isEmpty()) field(list, "Original album", album);
      long trashedAt = a.trashSeenAt(selected);
      if (trashedAt > 0)
        field(list, "Trashed", DateFormat.getDateTimeInstance().format(new Date(trashedAt)));
      long expiresAt = a.trashExpiresAt(selected);
      String expiryLabel = a.trashExpiryLabel(selected);
      if (expiresAt > 0) {
        String dateText = DateFormat.getDateTimeInstance().format(new Date(expiresAt));
        field(
            list,
            "Expires",
            expiryLabel != null && !expiryLabel.isEmpty()
                ? expiryLabel + " (" + dateText + ")"
                : dateText);
      } else if (expiryLabel != null && !expiryLabel.isEmpty()) {
        field(list, "Expires", expiryLabel);
      }
    } else {
      field(list, "Album", Library.album(selected));
    }
    if (selected.size() > 0) field(list, "File size", Formatter.formatFileSize(a, selected.size()));
    if (selected.time() > 0)
      field(list, "Date", DateFormat.getDateTimeInstance().format(new Date(selected.time())));
    if (!selected.mime().isEmpty()) field(list, "Media type", selected.mime());
    if (nativeInfo != null) {
      field(list, "Dimensions", nativeInfo.optInt("width") + " × " + nativeInfo.optInt("height"));
      JSONArray rows = nativeInfo.optJSONArray("details");
      if (rows != null)
        for (int i = 0; i < rows.length(); i++) {
          JSONArray row = rows.optJSONArray(i);
          if (row != null) field(list, row.optString(0), row.optString(1));
        }
      JSONArray channels = nativeInfo.optJSONArray("channels");
      if (channels != null && channels.length() > 0)
        list.addView(
            Ui.button(
                a,
                "View channels",
                () -> {
                  String[] names = new String[channels.length() + 1];
                  names[0] = "Composite";
                  for (int i = 1; i < names.length; i++) names[i] = channels.optString(i - 1);
                  dialog.dismiss();
                  new com.google.android.material.dialog.MaterialAlertDialogBuilder(a)
                      .setTitle("Image channels")
                      .setItems(names, (d, which) -> selectChannel(which - 1))
                      .show();
                }));
      if (nativeInfo.optBoolean("reconstruct"))
        list.addView(
            Ui.button(
                a,
                "Save original JPEG",
                () -> {
                  dialog.dismiss();
                  a.exportJpeg(selected);
                }));
    } else if (!closed && !metadata.isShutdown()) {
      metadata.execute(
          () -> {
            Map<String, String> fields = new LinkedHashMap<>();
            try {
              if (selected.video()) {
                try (MediaMetadataRetriever r = new MediaMetadataRetriever()) {
                  r.setDataSource(a, selected.uri());
                  fields.put("Dimensions", r.extractMetadata(18) + " × " + r.extractMetadata(19));
                  String ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                  if (ms != null)
                    fields.put(
                        "Duration",
                        android.text.format.DateUtils.formatElapsedTime(Long.parseLong(ms) / 1000));
                  fields.put(
                      "Frame rate",
                      r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE));
                }
              } else
                try (InputStream in = a.getContentResolver().openInputStream(selected.uri())) {
                  ExifInterface ex = new ExifInterface(Objects.requireNonNull(in));
                  for (String tag :
                      new String[] {
                        "ImageWidth",
                        "ImageLength",
                        "Make",
                        "Model",
                        "LensModel",
                        "DateTimeOriginal",
                        "FNumber",
                        "ExposureTime",
                        "PhotographicSensitivity",
                        "FocalLength",
                        "Orientation",
                        "ColorSpace",
                        "ImageDescription",
                        "Copyright"
                      }) fields.put(tag, ex.getAttribute(tag));
                }
            } catch (Exception ignored) {
            }
            main.post(
                () -> {
                  if (dialog.isShowing())
                    fields.forEach(
                        (k, v) -> {
                          if (v != null && !v.isEmpty()) field(list, k, v);
                        });
                });
          });
    }
    dialog.show();
  }

  private void selectChannel(int channel) {
    int token = generation, epoch = ++animationEpoch, index = frame;
    cancelPendingFrame();
    nextFrameDeadline = 0L;
    Images.Session active = session;
    if (active == null || closed || worker.isShutdown()) return;
    worker.execute(
        () -> {
          try {
            if (token != generation || epoch != animationEpoch) return;
            active.channel = channel;
            Bitmap bitmap = active.render(index);
            long delay = active.delay;
            if (token != generation || epoch != animationEpoch) return;
            bitmap.prepareToDraw();
            main.post(
                () -> {
                  if (token == generation && epoch == animationEpoch) {
                    image.display(new BitmapDrawable(a.getResources(), bitmap), false);
                    frameDelay = delay;
                    scheduleFrame();
                  }
                });
          } catch (Exception | OutOfMemoryError e) {
            main.post(
                () -> {
                  if (token == generation) a.toast(e.getMessage());
                });
          }
        });
  }

  private void field(LinearLayout list, String key, String value) {
    TextView k = Ui.label(a, key, 12, a.color(R.color.muted));
    Ui.pad(k, 0, 14, 0, 3);
    list.addView(k);
    TextView v = Ui.label(a, value, 16, a.color(R.color.ink));
    v.setTextIsSelectable(true);
    list.addView(v);
  }
}
