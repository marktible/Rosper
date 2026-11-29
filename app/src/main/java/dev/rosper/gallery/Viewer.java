package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.pm.ActivityInfo;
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
  final FrameLayout view;
  private final MainActivity a;
  private Library.Stack stack;
  private final BurstStrip burst;
  private final ExecutorService preloader = Executors.newSingleThreadExecutor();
  private final java.util.ArrayList<Future<?>> pendingPreloads = new java.util.ArrayList<>();
  private final android.util.LruCache<Library.Item, Bitmap> nearby =
      new android.util.LruCache<>(
          (int) Math.min(32L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 10)) {
        @Override
        protected int sizeOf(Library.Item key, Bitmap b) {
          return Math.max(1, b.getAllocationByteCount());
        }
      };
  private int sourceWidth, sourceHeight;
  private volatile int detailRequest;
  private final Runnable loadDetail = this::loadDetail;
  private Library.Item leftItem, rightItem;

  private final FrameLayout stage;
  private final SwipeStage swipe;
  private final LinearLayout bar, bottom, actions;
  private final ColorDrawable backdrop;
  private PlayerControlView playback;
  private ImageView poster;
  private boolean dismissing, firstVideoFrame;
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
  private boolean closing;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private int member;
  private volatile int generation;
  private volatile boolean closed;
  private int animationEpoch, frame, loops;
  private long frameDelay;
  private boolean paused, embedded, motionPlaying, resumePlayer, animationFinished;
  private ExoPlayer player;
  private Images.Session session;
  private JSONObject info;
  private Drawable drawable;

  Viewer(MainActivity activity, Library.Stack stack, int member, boolean opening) {
    a = activity;
    this.stack = stack;
    this.member = member;
    this.opening = opening;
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
    LinearLayout labels = Ui.column(a);
    Ui.pad(labels, 6, 0, 0, 0);
    name = Ui.label(a, "", 17, a.color(R.color.ink));
    name.setSingleLine();
    name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
    caption = Ui.label(a, "", 12, a.color(R.color.muted));
    labels.addView(name);
    labels.addView(caption);
    bar.addView(labels, Ui.weight());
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
          main.removeCallbacks(loadDetail);
          if (image.isZoomed()) main.postDelayed(loadDetail, 90);
          else image.clearDetail();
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
    bottom.addView(actions, -1, a.dp(54));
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
    bar.setPadding(insets.left + a.dp(4), insets.top + a.dp(4), insets.right + a.dp(6), a.dp(10));
    bottom.setPadding(insets.left, a.dp(4), insets.right, insets.bottom);
  }

  private void toggleChrome() {
    if (opening || closing || closed) return;
    showChrome = !showChrome;
    a.viewerChrome(showChrome);
    if (showChrome && playback != null && player != null) playback.show();
    animateChrome(bar, -1);
    animateChrome(bottom, 1);
  }

  private void animateChrome(View controls, int direction) {
    controls.animate().cancel();
    if (showChrome) controls.setVisibility(View.VISIBLE);
    float alpha = showChrome ? 1f : 0f;
    float translation = showChrome ? 0 : direction * a.dp(10);
    int duration = a.settings.duration(190);
    if (duration == 0) {
      controls.setAlpha(alpha);
      controls.setTranslationY(translation);
      if (!showChrome) hideChrome(controls);
      return;
    }
    controls
        .animate()
        .alpha(alpha)
        .translationY(translation)
        .setInterpolator(new androidx.interpolator.view.animation.FastOutSlowInInterpolator())
        .setDuration(duration)
        .withEndAction(
            () -> {
              if (!showChrome) hideChrome(controls);
            })
        .start();
  }

  private void hideChrome(View controls) {
    controls.setVisibility(View.INVISIBLE);
    if (controls == bottom && playback != null && player != null) playback.hide();
  }

  private void transitionChrome(float alpha) {
    if (!showChrome && !closing) return;
    bar.setAlpha(alpha);
    bottom.setAlpha(alpha);
    bar.setTranslationY(-(1f - alpha) * a.dp(8));
    bottom.setTranslationY((1f - alpha) * a.dp(8));
  }

  private void dismissProgress(float progress) {
    if (dismissing != (progress > 0)) {
      dismissing = progress > 0;
      a.showLibraryBehindViewer(dismissing);
      if (dismissing && showChrome) {
        bar.animate().cancel();
        bottom.animate().cancel();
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
    warmNeighbors(generation);
  }

  private void startImageAnimation() {
    if (!paused && drawable instanceof Animatable anim) anim.start();
    if (session != null) {
      frameDelay = session.delay;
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
    if (active == null) return;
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
              if (player == active) active.setPlaybackSpeed(VIDEO_SPEEDS[position]);
              dialog.dismiss();
            })
        .show();
  }

  Library.Item item() {
    return stack.members().get(member);
  }

  boolean containsAny(Set<Uri> removed) {
    return stack.members().stream().anyMatch(item -> removed.contains(item.uri()));
  }

  private Bitmap previewFor(Library.Item item) {
    if (item == null) return null;
    Bitmap b = nearby.get(item);
    return b != null ? b : a.images.cached(item, a.tileEdge());
  }

  private Library.Item adjacentItem(int delta) {
    int n = member + delta;
    if (n >= 0 && n < stack.members().size()) return stack.members().get(n);
    var next = a.neighbor(stack, delta);
    return next == null ? null : next.members().get(delta > 0 ? 0 : next.members().size() - 1);
  }

  private void warmNeighbors(int token) {
    warm(rightItem, token);
    warm(leftItem, token);
  }

  private void warm(Library.Item candidate, int token) {
    if (candidate == null || nearby.get(candidate) != null) return;
    if (candidate.video()) {
      var job = a.images.thumbnail(candidate, a.tileEdge(), b -> {});
      if (job != null) pendingPreloads.add(job);
      return;
    }
    pendingPreloads.add(
        preloader.submit(
            () -> {
              if (token != generation) return;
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
                if (!closed && b.getAllocationByteCount() <= nearby.maxSize() / 2) {
                  nearby.put(candidate, b);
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
              if (arrived) finished.run();
              else if (interruptedClose != null) interruptedClose.run();
              else canceled.run();
            });
    transition.start();
  }

  void closeTo(ImageView tile, float velocity, Runnable finished) {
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
      finished.run();
      return;
    }
    swipe.stopMotion();
    image.stopMotion();
    if (videoZoom != null) videoZoom.stopMotion();
    detailRequest++;
    main.removeCallbacks(loadDetail);
    bar.animate().cancel();
    bottom.animate().cancel();
    float background = backdrop.getAlpha() / 255f;
    float chrome = bar.getVisibility() == View.VISIBLE ? bar.getAlpha() : 0f;
    if (video != null && video.getVideoSurfaceView() instanceof SurfaceView surface) {
      closeVideo(surface, tile, duration, background, chrome, velocity, finished);
    } else if (image.getParent() == stage && image.getDrawable() != null) {
      RectF bounds = new RectF();
      image.imageBounds(bounds);
      closeMedia(tile, image, bounds, null, duration, background, chrome, velocity, finished);
    } else {
      fadeOut(background, chrome, velocity, finished);
    }
  }

  private void closeVideo(
      SurfaceView surface,
      ImageView tile,
      int duration,
      float background,
      float chrome,
      float velocity,
      Runnable finished) {
    Runnable fallback = () -> fadeOut(background, chrome, velocity, finished);
    if (!firstVideoFrame || !surface.getHolder().getSurface().isValid()) {
      if (poster != null && poster.getDrawable() != null) {
        RectF bounds = new RectF(poster.getDrawable().getBounds());
        poster.getImageMatrix().mapRect(bounds);
        closeVideoFrame(tile, poster, bounds, duration, background, chrome, velocity, finished);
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
            closeVideoFrame(tile, still, bounds, duration, background, chrome, velocity, finished);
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
      float velocity,
      Runnable finished) {
    // Use the visible crop as the starting rectangle, including any zoom and pan.
    if (!bounds.intersect(0, 0, stage.getWidth(), stage.getHeight())) bounds.setEmpty();
    Bitmap thumbnail =
        tile != null && tile.getDrawable() instanceof BitmapDrawable b ? b.getBitmap() : null;
    video.setVisibility(View.INVISIBLE);
    closeMedia(tile, still, bounds, thumbnail, duration, background, chrome, velocity, finished);
  }

  private void closeMedia(
      ImageView tile,
      View media,
      RectF bounds,
      Bitmap thumbnail,
      int duration,
      float background,
      float chrome,
      float velocity,
      Runnable finished) {
    if (tile != null
        && tile.isAttachedToWindow()
        && tile.getLocalVisibleRect(new Rect())
        && stage.getTranslationX() == 0f
        && !bounds.isEmpty()) {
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
                finished.run();
              });
      transition.startFrom(media, bounds, background, chrome, velocity);
    } else {
      fadeOut(background, chrome, velocity, finished);
    }
  }

  private void fadeOut(float background, float chrome, float velocity, Runnable finished) {
    int duration = a.settings.duration(230);
    boolean videoSurface =
        video != null
            && video.getVisibility() == View.VISIBLE
            && video.getVideoSurfaceView() instanceof SurfaceView;
    float travel =
        swipe.dismissFraction() > 0 ? a.dp(54) + Math.min(a.dp(46), velocity * .024f) : a.dp(18);
    float dragX = stage.getTranslationX(), dragY = stage.getTranslationY();
    exit = ValueAnimator.ofFloat(0f, 1f);
    exit.setDuration(duration);
    exit.setInterpolator(new android.view.animation.PathInterpolator(.18f, .35f, .25f, 1f));
    exit.addUpdateListener(
        animation -> {
          float t = (float) animation.getAnimatedValue(), remaining = 1f - t;
          // Keep an uncopied video surface opaque on Android versions without surface alpha.
          float scale = videoSurface ? Math.max(.001f, remaining) : 1f - .13f * t;
          swipe.setScaleX(scale);
          swipe.setScaleY(scale);
          // Preserve the drag offset in screen coordinates as the outer viewport shrinks.
          swipe.setTranslationX(dragX * (1f - scale));
          swipe.setTranslationY(dragY * (1f - scale) + travel * t);
          if (!videoSurface) swipe.setAlpha(remaining);
          backdrop.setAlpha(Math.round(255 * background * remaining));
          transitionChrome(chrome * remaining);
        });
    exit.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationEnd(Animator animation) {
            exit = null;
            finished.run();
          }
        });
    exit.start();
  }

  private void loadDetail() {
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
            RectF drawn =
                new RectF(
                    (float) area.left / sw,
                    (float) area.top / sh,
                    (float) area.right / sw,
                    (float) area.bottom / sh);
            main.post(
                () -> {
                  if (task == detailRequest && token == generation) image.detail(b, drawn);
                });
          } catch (Exception | OutOfMemoryError ignored) {
          }
        });
  }

  void show() {
    show(null);
  }

  private void show(Bitmap stripPreview) {
    reset();
    int token = generation;
    var item = item();
    leftItem = adjacentItem(-1);
    rightItem = adjacentItem(1);
    if (!opening) warmNeighbors(token);
    burst.show(stack.members(), member);
    name.setText(item.name());
    caption.setText(
        stack.members().size() > 1
            ? "Burst · " + (member + 1) + " of " + stack.members().size()
            : Library.album(item));
    controls();
    if (item.video()) {
      play(item, false);
      return;
    }
    stage.addView(image, -1, -1);
    Bitmap preferred = previewFor(item);
    Bitmap cached = preferred == null ? stripPreview : preferred;
    if (cached != null) image.display(new BitmapDrawable(a.getResources(), cached), true);
    ProgressBar spinner = new ProgressBar(a);
    if (cached == null)
      stage.addView(spinner, new FrameLayout.LayoutParams(a.dp(38), a.dp(38), Gravity.CENTER));
    var metrics = a.getResources().getDisplayMetrics();
    int viewportWidth = swipe.getWidth() > 0 ? swipe.getWidth() : metrics.widthPixels;
    int viewportHeight = swipe.getHeight() > 0 ? swipe.getHeight() : metrics.heightPixels;
    int edge = Math.min(4096, Math.round(1.35f * Math.max(viewportWidth, viewportHeight)));
    boolean wide = a.getResources().getConfiguration().isScreenWideColorGamut();
    boolean hdr = a.getWindowManager().getDefaultDisplay().isHdr() && Build.VERSION.SDK_INT >= 34;
    int display = hdr ? 2 : wide ? 1 : 3;
    worker.execute(
        () -> {
          if (token != generation) return;
          Images.Session decoder = null;
          try {
            if (cached == null && item.jxl() && item.size() > 2 * 1024 * 1024) {
              Bitmap preview = Images.preview(a, item, 384);
              if (preview != null)
                main.post(
                    () -> {
                      if (token == generation
                          && !closing
                          && (!opening || image.getDrawable() == null)) {
                        stage.removeView(spinner);
                        image.upgrade(new BitmapDrawable(a.getResources(), preview));
                      }
                    });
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
                    if (ready != null) ready.close();
                    return;
                  }
                  session = ready;
                  if (closing) return;
                  info = ready == null ? null : ready.info;
                  drawable = result;
                  sourceWidth = info != null ? info.optInt("width") : dimensions[0];
                  sourceHeight = info != null ? info.optInt("height") : dimensions[1];
                  image.sourceSize(sourceWidth, sourceHeight);
                  if (result instanceof BitmapDrawable still
                      && still.getBitmap().getAllocationByteCount() <= nearby.maxSize() / 2)
                    nearby.put(item, still.getBitmap());
                  if (usingRawPreview) caption.setText("Embedded RAW preview");
                  boolean needsHdr =
                      info != null && info.optString("space").startsWith("BT2020")
                          || Build.VERSION.SDK_INT >= 34
                              && result instanceof BitmapDrawable b
                              && b.getBitmap().hasGainmap();
                  updateColorMode(
                      needsHdr
                          ? ActivityInfo.COLOR_MODE_HDR
                          : ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT);
                  stage.removeView(spinner);
                  if (!opening || image.getDrawable() == null) image.upgrade(result);
                  if (!opening) startImageAnimation();
                });
            if (token == generation
                && !item.jxl()
                && (item.mime().equals("image/jpeg")
                    || item.name().toLowerCase(Locale.ROOT).matches(".*\\.jpe?g"))) {
              try (InputStream stream = a.getContentResolver().openInputStream(item.uri())) {
                if (stream != null) {
                  byte[] xml = new ExifInterface(stream).getAttributeBytes(ExifInterface.TAG_XMP);
                  if (xml != null) {
                    String xmp = new String(xml, StandardCharsets.UTF_8);
                    boolean live =
                        xmp.matches("(?s).*(?:MotionPhoto|MicroVideo)=[\"']1[\"'].*")
                            || xmp.contains(">MotionPhoto<")
                            || xmp.contains(":MotionPhoto>1<")
                            || xmp.contains(":MicroVideo>1<");
                    main.post(
                        () -> {
                          if (token == generation) {
                            embedded = live;
                            controls();
                          }
                        });
                  }
                }
              } catch (Exception ignored) {
              }
            }
          } catch (Exception | OutOfMemoryError e) {
            if (decoder != null) decoder.close();
            main.post(
                () -> {
                  if (token == generation && !closing) error(e.getMessage());
                });
          }
        });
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
    Images.Session active = session;
    long deadline = SystemClock.uptimeMillis() + Math.max(1, frameDelay);
    worker.execute(
        () -> {
          try {
            if (token != generation) return;
            Bitmap bitmap = active.render(index);
            long delay = active.delay;
            main.postAtTime(
                () -> {
                  if (token != generation || epoch != animationEpoch || paused || closing) return;
                  if (index == 0) loops++;
                  frame = index;
                  frameDelay = delay;
                  image.display(new BitmapDrawable(a.getResources(), bitmap), false);
                  scheduleFrame();
                },
                this,
                deadline);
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
    actions.removeAllViews();
    if (a.inTrash()) {
      actions.addView(Ui.button(a, "Restore", () -> a.restore(item())));
      actions.addView(Ui.button(a, "Delete permanently", () -> a.delete(stack, item())));
      return;
    }
    boolean fav = a.isFavorite(item());
    actions.addView(
        Ui.icon(
            a,
            fav ? R.drawable.ic_heart : R.drawable.ic_heart_outline,
            fav ? "Remove from favorites" : "Add to favorites",
            fav ? a.color(R.color.primary) : a.color(R.color.ink),
            () -> {
              a.toggleFavorite(item());
              controls();
            }),
        a.dp(58),
        a.dp(48));
    if (embedded || stack.motion() != null) {
      actions.addView(
          Ui.button(
              a,
              motionPlaying ? "Show photo" : "Play live",
              () -> {
                if (motionPlaying) show();
                else
                  play(
                      stack.motion() == null ? item() : stack.motion(),
                      embedded && stack.motion() == null);
              }));
    }
    actions.addView(
        Ui.icon(a, R.drawable.ic_share, "Share", a.color(R.color.ink), () -> a.share(item())),
        a.dp(48),
        a.dp(48));
    actions.addView(
        Ui.icon(
            a,
            R.drawable.ic_delete,
            a.canMoveToTrash(item()) ? "Move to Trash" : "Delete permanently",
            a.color(R.color.ink),
            () -> a.delete(stack, item())),
        a.dp(48),
        a.dp(48));
  }

  private void play(Library.Item media, boolean embeddedFile) {
    releasePlayer();
    animationEpoch++;
    if (drawable instanceof Animatable anim) anim.stop();
    Bitmap preview =
        item().video()
            ? previewFor(media)
            : image.getDrawable() instanceof BitmapDrawable still ? still.getBitmap() : null;
    stage.removeAllViews();
    motionPlaying = !item().video();
    updateColorMode(ActivityInfo.COLOR_MODE_HDR);
    video = (PlayerView) a.getLayoutInflater().inflate(R.layout.video_player, stage, false);
    video.setShutterBackgroundColor(a.color(R.color.surface));
    video.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
    videoZoom = new ZoomVideo(a, video, this::toggleChrome);
    stage.addView(video, -1, -1);
    if (preview != null) showVideoPoster(preview);
    player =
        new ExoPlayer.Builder(a)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build();
    video.setPlayer(player);
    bindPlayback();
    player.setAudioAttributes(AudioAttributes.DEFAULT, true);
    player.addListener(
        new Player.Listener() {
          @Override
          public void onPlayerError(PlaybackException e) {
            error(e.getErrorCodeName());
          }

          @Override
          public void onRenderedFirstFrame() {
            firstVideoFrame = true;
            revealVideoFrame();
          }

          @Override
          public void onPlaybackParametersChanged(PlaybackParameters parameters) {
            updateSpeedLabel(parameters.speed);
          }

          @Override
          public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_ENDED && motionPlaying && !closing) show();
          }
        });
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
          .alpha(0f)
          .setDuration(duration)
          .withEndAction(() -> stage.removeView(placeholder))
          .start();
  }

  private void releasePlayer() {
    poster = null;
    firstVideoFrame = false;
    if (playback != null) {
      playback.setPlayer(null);
      playback.hide();
    }
    if (video != null) video.setPlayer(null);
    video = null;
    videoZoom = null;
    if (player != null) {
      player.release();
      player = null;
    }
  }

  private void error(String message) {
    if (closing) return;
    releasePlayer();
    stage.removeAllViews();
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

  private void reset() {
    swipe.reset();
    detailRequest++;
    main.removeCallbacks(loadDetail);
    image.clearDetail();
    sourceWidth = 0;
    sourceHeight = 0;
    image.sourceSize(0, 0);
    for (var future : pendingPreloads) future.cancel(false);
    pendingPreloads.clear();
    generation++;
    animationEpoch++;
    main.removeCallbacksAndMessages(this);
    releasePlayer();
    if (session != null) {
      Images.Session old = session;
      worker.execute(old::close);
      session = null;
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
    stage.removeAllViews();
  }

  void pause() {
    paused = true;
    animationEpoch++;
    if (drawable instanceof Animatable anim) anim.stop();
    if (player != null) {
      resumePlayer = player.getPlayWhenReady();
      player.pause();
    }
  }

  void resume() {
    if (!paused) return;
    paused = false;
    if (player != null && resumePlayer) player.play();
    if (!opening) {
      if (drawable instanceof Animatable anim) anim.start();
      scheduleFrame();
    }
  }

  void close() {
    closed = true;
    if (exit != null) {
      exit.removeAllListeners();
      exit.cancel();
      exit = null;
    }
    if (transition != null) transition.cancel();
    reset();
    preloader.shutdownNow();
    nearby.evictAll();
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
    field(list, "Name", selected.name());
    field(list, "Album", Library.album(selected));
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
    } else {
      worker.execute(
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
    Images.Session active = session;
    if (active == null) return;
    worker.execute(
        () -> {
          try {
            active.channel = channel;
            Bitmap bitmap = active.render(index);
            long delay = active.delay;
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
