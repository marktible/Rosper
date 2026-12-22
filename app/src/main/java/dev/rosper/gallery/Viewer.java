package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import androidx.exifinterface.media.ExifInterface;
import androidx.media3.common.*;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import androidx.media3.extractor.jpeg.JpegExtractor;
import androidx.media3.ui.PlayerControlView;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.TimeBar;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class Viewer {
  private static final float[] VIDEO_SPEEDS = {.25f, .5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f};
  private static final int VIDEO_FRAME_TIMEOUT_MS = 150;
  private static final int VIDEO_FRAME_MAX_EDGE = 1440;
  private static final int ANIM_BUFFERS = 3;
  private static final int MAX_DETAIL_EDGE = 4096;
  private static final int PREFERRED_DETAIL_EDGE = 3584;
  private static final long MAX_DETAIL_PIXELS = 4_500_000L;
  private static final long MAX_DETAIL_PIXELS_NORMAL = 3_600_000L;
  private static final long MAX_DETAIL_PIXELS_PINCH = 2_400_000L;
  private static final long DETAIL_THROTTLE_MS = 45L;
  private static final long DETAIL_THROTTLE_PINCH_MS = 90L;
  private static final long WARM_DETAIL_MIN_PIXELS = 8_000_000L;

  private static final class CachedEntry {
    final Bitmap bitmap;
    final boolean fullRes;
    final int sourceWidth, sourceHeight;
    final boolean hasGainmap;
    final JSONObject jxlInfo;
    volatile Boolean motionPhoto;

    CachedEntry(
        Bitmap bitmap,
        boolean fullRes,
        int sourceWidth,
        int sourceHeight,
        boolean hasGainmap,
        JSONObject jxlInfo) {
      this.bitmap = bitmap;
      this.fullRes = fullRes;
      this.sourceWidth = sourceWidth;
      this.sourceHeight = sourceHeight;
      this.hasGainmap = hasGainmap;
      this.jxlInfo = jxlInfo;
    }
  }

  final FrameLayout view;
  private final MainActivity a;
  private Library.Stack stack;
  private BurstStrip burst;
  private final ExecutorService preloader;
  private final ExecutorService detailExecutor;
  private final ExecutorService warmExecutor;
  private final ThreadPoolExecutor metadata;
  private final Map<Library.Item, Future<?>> pendingPreloads = new HashMap<>();
  private final Map<Library.Item, Boolean> motionPhotoCache =
      Collections.synchronizedMap(
          new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Library.Item, Boolean> eldest) {
              return size() > 64;
            }
          });
  private final Set<Library.Item> pendingMotionProbes =
      Collections.synchronizedSet(new HashSet<>());
  private final android.util.LruCache<Library.Item, CachedEntry> nearby =
      new android.util.LruCache<>(
          (int) Math.min(48L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8)) {
        @Override
        protected int sizeOf(Library.Item key, CachedEntry entry) {
          return Math.max(1, entry.bitmap.getAllocationByteCount());
        }
      };
  private final Object regionLock = new Object();
  private BitmapRegionDecoder regionDecoder;
  private Uri regionDecoderUri;
  private int regionDecoderOrientation = ExifInterface.ORIENTATION_NORMAL;
  private boolean regionDecoderUnsupported;
  private volatile boolean currentHasGainmap;
  private int sourceWidth, sourceHeight;
  private volatile int detailRequest;
  private long lastDetailDispatchMs;
  private boolean detailScheduled, detailScheduledUrgent, detailInFlight, detailDirty, detailUrgent;
  private float lastViewportCenterX = 0.5f, lastViewportCenterY = 0.5f;
  private float viewportScrollDirX, viewportScrollDirY;
  private Bitmap warmedDetailBitmap;
  private RectF warmedDetailBounds;
  private boolean warmedDetailOpaque;
  private float warmedDetailScale;
  private int warmedDetailToken, warmedDecoderToken;
  private volatile boolean viewerZoomed;
  private final Runnable loadDetail = this::loadDetail;
  private final Runnable warmNeighborsTask = this::warmNeighbors;
  private volatile Library.Item currentItem, leftItem, rightItem, left2Item, right2Item;

  private final FrameLayout stage;
  private final SwipeStage swipe;
  private final LinearLayout bar, headerLabels, bottom, actions;
  private final FrameLayout headerContainer;
  private final HeaderGhostView headerGhost;
  private MaterialButton restoreButton, trashDeleteButton, motionButton;
  private final ImageButton favoriteButton, editButton, shareButton, deleteButton, moreButton;
  private ImageButton animToggleButton;
  private final ColorStateList primaryTint, inkTint;
  private final int viewerSurfaceColor, viewerInkColor, viewerMutedColor;
  private final boolean pureBlackBackdrop;
  private final int dp4, dp8, dp10, dp12, dp14, dp16, dp18, dp46, dp54;
  private final ColorDrawable backdrop;
  private PlayerControlView playback;
  private View videoTimelineRow, videoButtonsRow, exoPositionView, exoDurationView;
  private TextView liveBadge;
  private ImageButton muteButton, loopButton, livePlayPauseButton, liveMuteButton;
  private ImageView poster;
  private boolean dismissing,
      firstVideoFrame,
      hasShownItem,
      videoMuted,
      videoLooping,
      userPausedAnimation,
      backPreviewing,
      playerHdrDisabled,
      videoSurfaceBoosted,
      videoHighFpsHeld,
      videoMetadataProbed,
      scrubbingVideo,
      closingVideoPixelCopy,
      playbackAnimatingOut,
      motionPillPlayingVisual,
      motionProbePending;
  private float motionPillActiveFraction;
  private int motionIdleBgColor,
      motionIdleTextColor,
      motionIdleStrokeColor,
      motionActiveBgColor,
      motionActiveTextColor;
  private float videoNativeFps;
  private final Object videoCloseToken = new Object();
  private final Object videoScrubToken = new Object();
  private final Object videoHighFpsToken = new Object();
  private final Object exitAnimToken = new Object();
  private final Object backCancelToken = new Object();
  private final Object openFinishToken = new Object();
  private final Object chromeAnimToken = new Object();
  private final Object actionChromeAnimToken = new Object();
  private final Object chromeToggleToken = new Object();
  private final Object playbackAnimToken = new Object();
  private final Object motionPillAnimToken = new Object();
  private final Runnable reapplyVideoSurfaceBoost = this::reapplyVideoSurfaceBoost;
  private int renderedHdrMode;
  private SurfaceHolder.Callback surfaceHdrCallback;
  private long pendingSeekMs = -1L;
  private Boolean pendingPlayWhenReady;
  private float pendingPlaybackSpeed = 1f;
  private android.app.Dialog activeDialog;
  private ProgressBar activeSpinner;
  private ValueAnimator backCancelAnim;
  private ValueAnimator chromeAnim, actionChromeAnim, chromeToggleAnim, playbackAnim, motionPillAnim;
  private ViewTreeObserver.OnPreDrawListener actionFlipListener;
  private int pendingStepDirection;
  private int pagingDir;
  private float lastPagingProgress;
  private Library.Item pagingTargetItem;
  private boolean pagingNameChanged,
      pagingCaptionChanged,
      pagingCurFav,
      pagingNextFav,
      pagingFavPreviewed,
      pagingLeavingVideo,
      pagingSwitchingVideo,
      pagingLeavingBurst,
      pagingHidingEdit,
      pagingHidingMotion,
      pagingHidingAnim;
  private final View[] actionFlipViews = new View[8];
  private final float[] actionFlipDx = new float[8];
  private int actionFlipCount;
  private final View[] actionInViews = new View[4];
  private final float[] actionInStartAlpha = new float[4];
  private final float[] actionInStartScale = new float[4];
  private int actionInCount;
  private final View[] chromeInViews = new View[4];
  private final float[] chromeInScale = new float[4];
  private final float[] chromeInTy = new float[4];
  private int chromeInCount;
  private boolean chromeAnimHeaderLive, chromeAnimHeaderCross, chromeAnimFavPulse;
  private boolean chromeAnimNameChanged, chromeAnimCaptionChanged;
  private float chromeAnimHeaderStartAlpha, chromeAnimHeaderStartTx;
  private float chromeAnimCrossStartAlpha = 1f, chromeAnimCrossStartTx;
  private int chromeAnimHeaderDir = 1;
  private Animatable2.AnimationCallback animatedCallback;
  private androidx.core.graphics.Insets safeArea = androidx.core.graphics.Insets.NONE;
  private ZoomVideo videoZoom;
  private PlayerView video;
  private boolean showChrome = true, opening, passThroughTouches, closeStarted;
  private int colorMode = ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT;
  private final TextView name, caption;
  private final ZoomImage image;
  private ImageView transitionTile, pendingRestoreTile;
  private Drawable pendingRestoreDrawable;
  private TileTransition transition;
  private ValueAnimator exit, openFinishAnim;
  private Runnable interruptedClose;
  private volatile boolean closing;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService worker;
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
  private boolean pendingMotionProbe, pendingRawCaption, pendingVideoPlay;
  private CachedEntry pendingMotionEntry;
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
          updateVideoFrameRate();
          updateVideoHdrColorMode();
          if (videoSurfaceBoosted) {
            DisplayRefresh.setVideoSurfaceFrameRate(video.getVideoSurfaceView(), view, true, 0f);
          }
          revealVideoFrame();
        }

        @Override
        public void onTracksChanged(Tracks tracks) {
          if (video == null) return;
          updateVideoFrameRate();
          updateVideoHdrColorMode();
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
          if (video != null && !closed) {
            view.setKeepScreenOn(isPlaying);
            updateLivePlayPauseVisual();
            updateVideoSurfaceBoost();
          }
        }

        @Override
        public void onPlaybackParametersChanged(PlaybackParameters parameters) {
          if (video != null && playback != null) updateSpeedLabel(parameters.speed);
          if (video != null) updateVideoSurfaceBoost();
        }

        @Override
        public void onPlaybackStateChanged(int state) {
          if (video == null || closing) return;
          updateLivePlayPauseVisual();
          updateVideoSurfaceBoost();
          if (state != Player.STATE_ENDED) return;
          if (motionPlaying) {
            stopMotionPlayback();
          } else if (!videoLooping && !showChrome) {
            toggleChrome();
          }
        }
      };
  private final Object jxlSessionLock = new Object();
  private volatile Images.Session session;
  private volatile int sessionToken;
  private JSONObject info;
  private Drawable drawable;
  private Drawable pendingProgressiveDrawable;

  Viewer(MainActivity activity, Library.Stack stack, int member, boolean opening) {
    a = activity;
    this.stack = stack;
    this.member = member;
    this.opening = opening;
    worker = a.viewerWorker;
    preloader = a.viewerPreloader;
    detailExecutor = a.viewerDetail;
    warmExecutor = a.viewerWarm;
    metadata = a.viewerMeta;
    pureBlackBackdrop = a.settings.blackViewer();
    viewerSurfaceColor = pureBlackBackdrop ? 0xFF000000 : a.color(R.color.surface);
    viewerInkColor = pureBlackBackdrop ? 0xFFF2ECE6 : a.color(R.color.ink);
    viewerMutedColor = pureBlackBackdrop ? 0xFFB8AEA6 : a.color(R.color.muted);
    primaryTint = ColorStateList.valueOf(a.color(R.color.primary));
    inkTint = ColorStateList.valueOf(viewerInkColor);
    videoMuted = a.settings.startVideosMuted();
    videoLooping = a.settings.loopVideos();
    dp4 = a.dp(4);
    dp8 = a.dp(8);
    dp10 = a.dp(10);
    dp12 = a.dp(12);
    dp14 = a.dp(14);
    dp16 = a.dp(16);
    dp18 = a.dp(18);
    dp46 = a.dp(46);
    dp54 = a.dp(54);
    view =
        new FrameLayout(a) {
          @Override
          public boolean dispatchTouchEvent(MotionEvent event) {
            if (passThroughTouches) return false;
            if (transition != null) return transition.touch(event);
            return closing || super.dispatchTouchEvent(event);
          }
        };
    DisplayRefresh.requestHighFrameRate(view);
    backdrop = new ColorDrawable(viewerSurfaceColor);
    view.setBackground(backdrop);
    bar =
        new LinearLayout(a) {
          @Override
          public boolean hasOverlappingRendering() {
            return false;
          }
        };
    bar.setGravity(Gravity.CENTER_VERTICAL);
    bar.setBackground(shade(GradientDrawable.Orientation.TOP_BOTTOM));
    DisplayRefresh.requestHighFrameRate(bar);
    bar.addView(
        Ui.icon(a, R.drawable.ic_back, "Back to library", viewerInkColor, a::returnToLibrary),
        a.dp(48),
        a.dp(48));
    headerLabels = Ui.column(a);
    Ui.pad(headerLabels, 6, 0, 0, 0);
    name = Ui.label(a, "", 17, viewerInkColor);
    name.setSingleLine();
    name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
    caption = Ui.label(a, "", 12, viewerMutedColor);
    headerLabels.addView(name);
    headerLabels.addView(caption);
    headerContainer = new FrameLayout(a);
    headerContainer.setClipChildren(true);
    headerContainer.setClipToPadding(true);
    headerContainer.addView(headerLabels, new FrameLayout.LayoutParams(-1, -2));
    headerGhost = new HeaderGhostView(a);
    headerGhost.setVisibility(View.INVISIBLE);
    headerContainer.addView(headerGhost, new FrameLayout.LayoutParams(-1, -2));
    bar.addView(headerContainer, Ui.weight());
    bar.addView(
        Ui.icon(a, R.drawable.ic_info, "File details", viewerInkColor, this::details),
        a.dp(48),
        a.dp(48));
    moreButton = Ui.icon(a, R.drawable.ic_more, "More options", viewerInkColor, this::showMoreMenu);
    bar.addView(moreButton, a.dp(48), a.dp(48));
    image = new ZoomImage(a);
    image.setOnClickListener(v -> toggleChrome());
    swipe =
        new SwipeStage(
            a,
            () ->
                videoZoom != null
                    ? videoZoom.isZoomed()
                    : image.getParent() != null && image.isZoomed(),
            () ->
                videoZoom != null
                    ? videoZoom.isZoomingOutToBase()
                    : image.getParent() != null && image.isZoomingOutToBase(),
            this::canStep,
            this::step,
            a::returnToLibrary);
    stage = swipe.content;
    swipe.dismissProgress = this::dismissProgress;
    swipe.pageProgress = this::pageProgress;
    swipe.onMotionChanged = moving -> updateVideoSurfaceBoost();
    swipe.onSwipeUp = this::details;
    swipe.neighborPreview = d -> previewFor(d < 0 ? leftItem : rightItem);
    image.onViewportChanged =
        () -> {
          swipe.refreshDismissOutline();
          viewerZoomed = image.isZoomed();
          if (image.isZoomed() && !image.isZoomingOutToBase()) {
            if (warmedDetailBitmap != null
                && !warmedDetailBitmap.isRecycled()
                && warmedDetailBounds != null
                && warmedDetailToken == generation) {
              image.detail(
                  warmedDetailBitmap,
                  warmedDetailBounds,
                  warmedDetailOpaque,
                  warmedDetailScale,
                  false);
              warmedDetailBitmap = null;
              warmedDetailBounds = null;
            }
            RectF vis = image.viewport();
            if (vis != null) {
              float cx = vis.centerX(), cy = vis.centerY();
              float dcx = cx - lastViewportCenterX;
              float dcy = cy - lastViewportCenterY;
              if (Math.abs(dcx) > 1e-4f || Math.abs(dcy) > 1e-4f) {
                viewportScrollDirX = dcx;
                viewportScrollDirY = dcy;
                lastViewportCenterX = cx;
                lastViewportCenterY = cy;
              }
              RectF checkVis = new RectF();
              float[] checkScaleArr = new float[1];
              boolean targetZoom = resolveDetailViewport(checkVis, checkScaleArr);
              float checkScale = checkScaleArr[0];
              if (!checkVis.isEmpty()) {
                boolean visCovered = image.detailCovers(checkVis, checkScale);
                if (!visCovered) {
                  detailUrgent = true;
                  detailDirty = true;
                  scheduleDetailLoad();
                } else if (targetZoom) {
                  detailDirty = false;
                } else if (sourceWidth > 0 && sourceHeight > 0) {
                  RectF ahead =
                      computeLookaheadRect(
                          checkVis,
                          viewportScrollDirX,
                          viewportScrollDirY,
                          sourceWidth,
                          sourceHeight);
                  if (!image.detailCovers(ahead, checkScale)) {
                    detailUrgent = false;
                    detailDirty = true;
                    scheduleDetailLoad();
                  } else {
                    detailDirty = false;
                  }
                } else {
                  detailDirty = false;
                }
              }
            }
          } else if (!image.isZoomed()) {
            detailRequest++;
            detailDirty = false;
            viewportScrollDirX = 0f;
            viewportScrollDirY = 0f;
            if (detailScheduled) {
              detailScheduled = false;
              detailScheduledUrgent = false;
              main.removeCallbacks(loadDetail);
            }
            image.clearDetail();
          }
        };
    view.addView(swipe, -1, -1);
    view.addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

    bottom =
        new LinearLayout(a) {
          @Override
          public boolean hasOverlappingRendering() {
            return false;
          }
        };
    bottom.setOrientation(LinearLayout.VERTICAL);
    bottom.setBackground(shade(GradientDrawable.Orientation.BOTTOM_TOP));
    DisplayRefresh.requestHighFrameRate(bottom);
    actions = Ui.row(a);
    actions.setGravity(Gravity.CENTER);
    int ink = viewerInkColor;
    favoriteButton =
        Ui.icon(
            a,
            R.drawable.ic_heart_outline,
            "Add to favorites",
            ink,
            () -> {
              a.toggleFavorite(item());
              boolean nowFav = a.isFavorite(item());
              if (nowFav) a.hapticConfirm(actions);
              else a.haptic(actions, HapticFeedbackConstants.CLOCK_TICK);
              controls();
              animateFavoritePulse(nowFav);
            });
    editButton =
        Ui.icon(
            a,
            R.drawable.ic_edit,
            "Edit photo",
            ink,
            () -> {
              Library.Item selected = item();
              if (selected.video()) {
                a.openVideoEditor(selected);
                return;
              }
              Bitmap editable = currentEditableBitmap();
              if (motionPlaying) stopMotionPlayback();
              a.openPhotoEditor(selected, editable);
            });
    shareButton = Ui.icon(a, R.drawable.ic_share, "Share", ink, () -> a.share(item()));
    deleteButton =
        Ui.icon(a, R.drawable.ic_delete, "Move to Trash", ink, () -> a.delete(stack, item()));
    actions.addView(favoriteButton, a.dp(58), a.dp(48));
    actions.addView(editButton, a.dp(48), a.dp(48));
    actions.addView(shareButton, a.dp(48), a.dp(48));
    actions.addView(deleteButton, a.dp(48), a.dp(48));
    bottom.addView(actions, -1, dp54);
    view.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
    applyViewerBrightness(true);
  }

  private BurstStrip ensureBurst() {
    if (burst != null) return burst;
    burst =
        new BurstStrip(
            a,
            (index, preview) -> {
              if (!closing && index != this.member) {
                pendingStepDirection = index > this.member ? 1 : -1;
                this.member = index;
                show(preview);
              }
            });
    burst.onThumbLoaded =
        (loadedItem, bmp) -> {
          if (closed || closing || bmp == null || bmp.isRecycled()) return;
          if (loadedItem.equals(currentItem)
              && !motionPlaying
              && drawable == null
              && image.getParent() == stage
              && image.getDrawable() == null) {
            if (activeSpinner != null) {
              stage.removeView(activeSpinner);
              activeSpinner = null;
            }
            image.display(new BitmapDrawable(a.getResources(), bmp), true);
          }
          if (loadedItem.equals(leftItem) || loadedItem.equals(rightItem)) {
            swipe.refreshPreview();
          }
        };
    int actionsIndex = bottom.indexOfChild(actions);
    bottom.addView(
        burst.view,
        Math.max(0, actionsIndex),
        new LinearLayout.LayoutParams(-1, a.dp(58)));
    return burst;
  }

  private void ensureTrashButtons() {
    if (restoreButton != null) return;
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
    actions.addView(restoreButton, 0);
    actions.addView(trashDeleteButton, 1, trashDeleteParams);
  }

  private ImageButton ensureAnimToggleButton() {
    if (animToggleButton != null) return animToggleButton;
    animToggleButton =
        Ui.icon(
            a,
            R.drawable.ic_video_pause,
            "Pause animation",
            viewerInkColor,
            this::toggleImageAnimation);
    int insertIndex = actions.indexOfChild(editButton) + 1;
    actions.addView(
        animToggleButton,
        Math.max(0, insertIndex),
        new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
    return animToggleButton;
  }

  static boolean isJpegCandidateForMotion(
      boolean isVideo, boolean isJxl, String mime, String name) {
    if (isVideo || isJxl) return false;
    if ("image/jpeg".equalsIgnoreCase(mime)) return true;
    return name != null && name.toLowerCase(Locale.ROOT).matches(".*\\.jpe?g");
  }

  static boolean hasMotionPhotoXmp(byte[] xml) {
    if (xml == null || xml.length == 0) return false;
    String xmp = new String(xml, StandardCharsets.UTF_8);
    return xmp.matches("(?s).*(?:MotionPhoto|MicroVideo)=[\"']1[\"'].*")
        || xmp.contains(">MotionPhoto<")
        || xmp.contains(":MotionPhoto>1<")
        || xmp.contains(":MicroVideo>1<");
  }

  static boolean shouldHoldMotionButtonDuringProbe(
      boolean prevMotionVisible,
      boolean isTrash,
      boolean isOpening,
      boolean isJpegCandidate,
      Boolean knownMotion,
      boolean hasPairedMotion) {
    return !isTrash
        && !isOpening
        && prevMotionVisible
        && !hasPairedMotion
        && isJpegCandidate
        && knownMotion == null;
  }

  static boolean shouldFadeMotionOnPage(
      boolean motionVisible,
      boolean isTrash,
      boolean nextIsVideo,
      boolean nextHasPairedMotion,
      boolean nextIsJpegCandidate,
      Boolean nextKnownMotion) {
    return motionVisible
        && !isTrash
        && (nextIsVideo
            || (!nextHasPairedMotion
                && (!nextIsJpegCandidate || Boolean.FALSE.equals(nextKnownMotion))));
  }

  static int motionPillTransitionDuration(
      int baseDurationMs,
      boolean animate,
      boolean stateChanged,
      float fromFraction,
      float toFraction) {
    if (!animate || baseDurationMs <= 0) return 0;
    float delta = Math.abs(toFraction - fromFraction);
    if (!stateChanged && delta <= 0.01f) return 0;
    return Math.max(Math.min(baseDurationMs, 90), Math.round(baseDurationMs * Math.max(0.35f, delta)));
  }

  static float motionPillScalePulse(float progress) {
    float t = Math.max(0f, Math.min(1f, progress));
    return 1f - 0.05f * (float) Math.sin(t * Math.PI);
  }

  private boolean canHaveEmbeddedMotion(Library.Item item) {
    return item != null
        && isJpegCandidateForMotion(item.video(), item.jxl(), item.mime(), item.name());
  }

  private Boolean knownMotionFor(Library.Item item, Library.Stack itemStack) {
    if (item == null || item.video() || a.inTrash()) return Boolean.FALSE;
    if (itemStack != null && itemStack.motion() != null) return Boolean.TRUE;
    if (!canHaveEmbeddedMotion(item)) return Boolean.FALSE;
    CachedEntry ce = nearby.get(item);
    if (ce != null && ce.motionPhoto != null) return ce.motionPhoto;
    return motionPhotoCache.get(item);
  }

  private MaterialButton ensureMotionButton() {
    if (motionButton != null) return motionButton;
    motionActiveBgColor = a.color(R.color.primary);
    motionActiveTextColor =
        MaterialColors.getColor(
            a, com.google.android.material.R.attr.colorOnPrimary, 0xFF32170C);
    motionIdleBgColor =
        pureBlackBackdrop
            ? 0xFF26211E
            : MaterialColors.getColor(
                a, com.google.android.material.R.attr.colorSurfaceContainerHigh, a.color(R.color.tile));
    motionIdleTextColor = viewerInkColor;
    motionIdleStrokeColor = (viewerInkColor & 0x00FFFFFF) | 0x33000000;
    motionButton =
        Ui.button(
            a,
            "Play live",
            () -> {
              if (motionProbePending) return;
              if (motionPlaying) stopMotionPlayback();
              else
                play(
                    stack.motion() == null ? item() : stack.motion(),
                    embedded && stack.motion() == null,
                    true);
            });
    motionButton.setMaxLines(1);
    motionButton.setEllipsize(TextUtils.TruncateAt.END);
    motionButton.setCornerRadius(a.dp(20));
    motionButton.setInsetTop(0);
    motionButton.setInsetBottom(0);
    motionButton.setMinHeight(a.dp(40));
    motionButton.setMinimumHeight(a.dp(40));
    motionButton.setPadding(dp14, 0, dp14, 0);
    motionButton.setIconResource(R.drawable.ic_video_play);
    motionButton.setIconSize(a.dp(18));
    motionButton.setIconPadding(a.dp(6));
    motionButton.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
    motionButton.setStrokeWidth(Math.max(1, a.dp(1)));
    float maxTextW =
        Math.max(
            motionButton.getPaint().measureText("Play live"),
            motionButton.getPaint().measureText("Stop live"));
    int fixedWidth = Math.max(a.dp(118), Math.round(maxTextW) + a.dp(18 + 6 + 32));
    motionButton.setMinWidth(fixedWidth);
    motionButton.setMinimumWidth(fixedWidth);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(fixedWidth, a.dp(40));
    lp.setMarginStart(dp4);
    lp.setMarginEnd(dp4);
    motionPillPlayingVisual = false;
    motionPillActiveFraction = 0f;
    applyMotionPillColors(0f);
    int insertIndex = actions.indexOfChild(shareButton);
    actions.addView(motionButton, Math.max(0, insertIndex), lp);
    return motionButton;
  }

  private static int lerpColor(int from, int to, float f) {
    float t = Math.max(0f, Math.min(1f, f));
    int a0 = Color.alpha(from), a1 = Color.alpha(to);
    int r0 = Color.red(from), r1 = Color.red(to);
    int g0 = Color.green(from), g1 = Color.green(to);
    int b0 = Color.blue(from), b1 = Color.blue(to);
    return Color.argb(
        Math.round(a0 + (a1 - a0) * t),
        Math.round(r0 + (r1 - r0) * t),
        Math.round(g0 + (g1 - g0) * t),
        Math.round(b0 + (b1 - b0) * t));
  }

  private void applyMotionPillColors(float activeFraction) {
    float clamped = Math.max(0f, Math.min(1f, activeFraction));
    motionPillActiveFraction = clamped;
    if (motionButton == null) return;
    int bg = lerpColor(motionIdleBgColor, motionActiveBgColor, clamped);
    int fg = lerpColor(motionIdleTextColor, motionActiveTextColor, clamped);
    int strokeAlpha = Math.round(Color.alpha(motionIdleStrokeColor) * (1f - clamped));
    int stroke = (motionIdleStrokeColor & 0x00FFFFFF) | (strokeAlpha << 24);
    motionButton.setBackgroundTintList(ColorStateList.valueOf(bg));
    motionButton.setTextColor(fg);
    motionButton.setIconTint(ColorStateList.valueOf(fg));
    motionButton.setStrokeColor(ColorStateList.valueOf(stroke));
  }

  private void resetMotionPillVisualIdle() {
    cancelMotionPillAnim();
    motionPillPlayingVisual = false;
    if (motionButton != null) {
      if (!"Play live".contentEquals(motionButton.getText())) {
        motionButton.setText("Play live");
      }
      motionButton.setContentDescription("Play live");
      motionButton.setTooltipText("Play live");
      motionButton.setIconResource(R.drawable.ic_video_play);
    }
    applyMotionPillColors(0f);
  }

  private void cancelMotionPillAnim() {
    if (motionPillAnim != null) {
      ValueAnimator anim = motionPillAnim;
      motionPillAnim = null;
      anim.removeAllListeners();
      anim.cancel();
    }
    a.motionRefreshLock.release(motionPillAnimToken);
    if (motionButton != null) {
      motionButton.setScaleX(1f);
      motionButton.setScaleY(1f);
    }
  }

  private void applyMotionPillState(boolean playing, boolean animate) {
    if (motionButton == null) return;
    String label = playing ? "Stop live" : "Play live";
    boolean changed = motionPillPlayingVisual != playing;
    if (!label.contentEquals(motionButton.getText())) {
      motionButton.setText(label);
    }
    motionButton.setContentDescription(label);
    motionButton.setTooltipText(label);
    if (changed || motionButton.getIcon() == null) {
      motionButton.setIconResource(playing ? R.drawable.ic_video_pause : R.drawable.ic_video_play);
    }
    if (!animate && !changed && motionPillAnim != null) {
      return;
    }
    motionPillPlayingVisual = playing;
    float from = motionPillActiveFraction;
    float to = playing ? 1f : 0f;
    cancelMotionPillAnim();
    int dur =
        motionPillTransitionDuration(a.settings.duration(190), animate, changed, from, to);
    if (dur == 0) {
      applyMotionPillColors(to);
      return;
    }
    detachFromActionInViews(motionButton);
    a.motionRefreshLock.acquire(motionPillAnimToken, view);
    ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
    anim.setDuration(dur);
    anim.setInterpolator(Motion.EMPHASIZED_DECELERATE);
    anim.addUpdateListener(
        v -> {
          if (motionPillAnim != anim || motionButton == null) return;
          float f = (float) v.getAnimatedValue();
          applyMotionPillColors(from + (to - from) * f);
          float pulse = motionPillScalePulse(f);
          motionButton.setScaleX(pulse);
          motionButton.setScaleY(pulse);
          a.motionRefreshLock.pulse(motionPillAnimToken, view);
        });
    anim.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationCancel(Animator animation) {
            if (motionPillAnim == anim) motionPillAnim = null;
            a.motionRefreshLock.release(motionPillAnimToken);
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            if (motionPillAnim != anim) return;
            motionPillAnim = null;
            a.motionRefreshLock.release(motionPillAnimToken);
            if (motionButton != null) {
              applyMotionPillColors(to);
              motionButton.setScaleX(1f);
              motionButton.setScaleY(1f);
            }
          }
        });
    motionPillAnim = anim;
    anim.start();
  }

  boolean usesDarkBars() {
    return pureBlackBackdrop;
  }

  private void applyViewerBrightness(boolean boost) {
    if (!a.settings.maxViewerBrightness() && boost) return;
    WindowManager.LayoutParams lp = a.getWindow().getAttributes();
    float target = boost ? 1.0f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
    if (lp.screenBrightness != target) {
      lp.screenBrightness = target;
      a.getWindow().setAttributes(lp);
    }
  }

  private GradientDrawable shade(GradientDrawable.Orientation direction) {
    int surface = viewerSurfaceColor;
    return new GradientDrawable(direction, new int[] {surface, surface & 0x00ffffff});
  }

  void insets(androidx.core.graphics.Insets insets) {
    safeArea = insets;
    bar.setPadding(insets.left + a.dp(4), insets.top + a.dp(4), insets.right + a.dp(6), dp10);
    bottom.setPadding(insets.left, a.dp(4), insets.right, insets.bottom);
  }

  private boolean playbackActive() {
    return playback != null && video != null && player != null && !playbackAnimatingOut;
  }

  private boolean playbackVisible() {
    return playback != null && playback.getVisibility() == View.VISIBLE && !playbackAnimatingOut;
  }

  private void resetPlaybackTransforms() {
    if (playback == null) return;
    playback.setAlpha(1f);
    playback.setTranslationY(0f);
    playback.setScaleX(1f);
    playback.setScaleY(1f);
  }

  private void cancelChromeToggleAnim() {
    if (chromeToggleAnim != null) {
      ValueAnimator anim = chromeToggleAnim;
      chromeToggleAnim = null;
      anim.removeAllListeners();
      anim.cancel();
    }
    a.motionRefreshLock.release(chromeToggleToken);
    if (playbackActive()) resetPlaybackTransforms();
  }

  private void cancelPlaybackAnim(boolean settleVisibility) {
    boolean wasAnimatingOut = playbackAnimatingOut;
    playbackAnimatingOut = false;
    if (playbackAnim != null) {
      ValueAnimator anim = playbackAnim;
      playbackAnim = null;
      anim.removeAllListeners();
      anim.cancel();
    }
    a.motionRefreshLock.release(playbackAnimToken);
    if (playback != null) {
      resetPlaybackTransforms();
      if (settleVisibility && wasAnimatingOut) {
        playback.hide();
      }
    }
  }

  private void animatePlayback(boolean show, Runnable onHidden) {
    cancelPlaybackAnim(false);
    if (playback == null) {
      if (!show && onHidden != null) onHidden.run();
      return;
    }
    if (show) {
      playbackAnimatingOut = false;
      if (!showChrome) {
        playback.hide();
        resetPlaybackTransforms();
        return;
      }
      playback.show();
      int dur = a.settings.duration(motionPlaying ? 210 : 230);
      if (dur == 0) {
        resetPlaybackTransforms();
        return;
      }
      float startTy = motionPlaying ? dp12 : dp16;
      float startScale = motionPlaying ? 0.95f : 0.94f;
      playback.setAlpha(0f);
      playback.setTranslationY(startTy);
      playback.setScaleX(startScale);
      playback.setScaleY(startScale);
      a.motionRefreshLock.acquire(playbackAnimToken, view);
      ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
      anim.setDuration(dur);
      anim.setInterpolator(Motion.EMPHASIZED_DECELERATE);
      anim.addUpdateListener(
          v -> {
            if (playbackAnim != anim || playback == null) return;
            float f = (float) v.getAnimatedValue();
            if (playback.getWidth() > 0 && playback.getHeight() > 0) {
              playback.setPivotX(playback.getWidth() * 0.5f);
              playback.setPivotY(playback.getHeight());
            }
            playback.setAlpha(f);
            playback.setTranslationY(startTy * (1f - f));
            float s = startScale + (1f - startScale) * f;
            playback.setScaleX(s);
            playback.setScaleY(s);
            a.motionRefreshLock.pulse(playbackAnimToken, view);
          });
      anim.addListener(
          new AnimatorListenerAdapter() {
            @Override
            public void onAnimationCancel(Animator animation) {
              if (playbackAnim == anim) playbackAnim = null;
              a.motionRefreshLock.release(playbackAnimToken);
            }

            @Override
            public void onAnimationEnd(Animator animation) {
              if (playbackAnim != anim) return;
              playbackAnim = null;
              a.motionRefreshLock.release(playbackAnimToken);
              resetPlaybackTransforms();
            }
          });
      playbackAnim = anim;
      anim.start();
    } else {
      if (playback.getVisibility() != View.VISIBLE) {
        playback.hide();
        resetPlaybackTransforms();
        if (onHidden != null) onHidden.run();
        return;
      }
      int dur = a.settings.duration(160);
      if (dur == 0 || !showChrome || closing || closed) {
        playback.hide();
        resetPlaybackTransforms();
        if (onHidden != null) onHidden.run();
        return;
      }
      playbackAnimatingOut = true;
      float startAlpha = playback.getAlpha();
      float startTy = playback.getTranslationY();
      float startScale = playback.getScaleX();
      float endTy = dp10;
      float endScale = 0.95f;
      a.motionRefreshLock.acquire(playbackAnimToken, view);
      ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
      anim.setDuration(dur);
      anim.setInterpolator(Motion.EMPHASIZED_ACCELERATE);
      anim.addUpdateListener(
          v -> {
            if (playbackAnim != anim || playback == null) return;
            float f = (float) v.getAnimatedValue();
            if (playback.getWidth() > 0 && playback.getHeight() > 0) {
              playback.setPivotX(playback.getWidth() * 0.5f);
              playback.setPivotY(playback.getHeight());
            }
            playback.setAlpha(startAlpha * (1f - f));
            playback.setTranslationY(startTy + (endTy - startTy) * f);
            float s = startScale + (endScale - startScale) * f;
            playback.setScaleX(s);
            playback.setScaleY(s);
            a.motionRefreshLock.pulse(playbackAnimToken, view);
          });
      anim.addListener(
          new AnimatorListenerAdapter() {
            private boolean canceled;

            @Override
            public void onAnimationCancel(Animator animation) {
              canceled = true;
              if (playbackAnim == anim) playbackAnim = null;
              playbackAnimatingOut = false;
              a.motionRefreshLock.release(playbackAnimToken);
            }

            @Override
            public void onAnimationEnd(Animator animation) {
              if (playbackAnim != anim) return;
              playbackAnim = null;
              playbackAnimatingOut = false;
              a.motionRefreshLock.release(playbackAnimToken);
              if (playback != null) {
                playback.hide();
                resetPlaybackTransforms();
              }
              if (!canceled && onHidden != null) onHidden.run();
            }
          });
      playbackAnim = anim;
      anim.start();
    }
  }

  private void toggleChrome() {
    if (opening || closing || closed) return;
    cancelChromeAnim(true);
    cancelActionChromeAnim(true);
    clearLivePagingChrome();
    cancelChromeToggleAnim();
    cancelPlaybackAnim(true);
    bar.animate().cancel();
    bottom.animate().cancel();
    showChrome = !showChrome;
    a.viewerChrome(showChrome);
    boolean hasPlayback = playbackActive();
    boolean showing = showChrome;
    if (showing) {
      bar.setVisibility(View.VISIBLE);
      bottom.setVisibility(View.VISIBLE);
      if (hasPlayback) playback.show();
    }
    int duration = a.settings.duration(showing ? 220 : 175);
    if (duration == 0) {
      bar.setAlpha(showing ? 1f : 0f);
      bar.setTranslationY(showing ? 0f : -dp14);
      bottom.setAlpha(showing ? 1f : 0f);
      bottom.setTranslationY(showing ? 0f : dp18);
      if (hasPlayback) resetPlaybackTransforms();
      if (!showing) {
        hideChrome(bar);
        hideChrome(bottom);
      }
      return;
    }
    float startBarAlpha = bar.getVisibility() == View.VISIBLE ? bar.getAlpha() : 0f;
    float startBarTy = bar.getVisibility() == View.VISIBLE ? bar.getTranslationY() : -dp14;
    float startBotAlpha = bottom.getVisibility() == View.VISIBLE ? bottom.getAlpha() : 0f;
    float startBotTy = bottom.getVisibility() == View.VISIBLE ? bottom.getTranslationY() : dp18;
    float targetAlpha = showing ? 1f : 0f;
    float targetBarTy = showing ? 0f : -dp14;
    float targetBotTy = showing ? 0f : dp18;

    float startPbAlpha = 1f, startPbTy = 0f, startPbScale = 1f;
    float targetPbAlpha = 1f, targetPbTy = 0f, targetPbScale = 1f;
    if (hasPlayback) {
      boolean pbWasVisible = !showing || startBotAlpha > 0.01f;
      startPbAlpha = pbWasVisible ? playback.getAlpha() : 0f;
      startPbTy = pbWasVisible ? playback.getTranslationY() : dp12;
      startPbScale = pbWasVisible ? playback.getScaleX() : 0.94f;
      targetPbAlpha = showing ? 1f : 0f;
      targetPbTy = showing ? 0f : dp12;
      targetPbScale = showing ? 1f : 0.94f;
      playback.setAlpha(startPbAlpha);
      playback.setTranslationY(startPbTy);
      playback.setScaleX(startPbScale);
      playback.setScaleY(startPbScale);
    }

    a.motionRefreshLock.acquire(chromeToggleToken, view);
    ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
    anim.setDuration(duration);
    anim.setInterpolator(showing ? Motion.EMPHASIZED_DECELERATE : Motion.EMPHASIZED_ACCELERATE);
    float sPbA = startPbAlpha, sPbTy = startPbTy, sPbS = startPbScale;
    float tPbA = targetPbAlpha, tPbTy = targetPbTy, tPbS = targetPbScale;
    anim.addUpdateListener(
        v -> {
          if (chromeToggleAnim != anim) return;
          float f = (float) v.getAnimatedValue();
          bar.setAlpha(startBarAlpha + (targetAlpha - startBarAlpha) * f);
          bar.setTranslationY(startBarTy + (targetBarTy - startBarTy) * f);
          bottom.setAlpha(startBotAlpha + (targetAlpha - startBotAlpha) * f);
          bottom.setTranslationY(startBotTy + (targetBotTy - startBotTy) * f);
          if (hasPlayback && playback != null) {
            if (playback.getWidth() > 0 && playback.getHeight() > 0) {
              playback.setPivotX(playback.getWidth() * 0.5f);
              playback.setPivotY(playback.getHeight());
            }
            playback.setAlpha(sPbA + (tPbA - sPbA) * f);
            playback.setTranslationY(sPbTy + (tPbTy - sPbTy) * f);
            float s = sPbS + (tPbS - sPbS) * f;
            playback.setScaleX(s);
            playback.setScaleY(s);
          }
          a.motionRefreshLock.pulse(chromeToggleToken, view);
        });
    anim.addListener(
        new AnimatorListenerAdapter() {
          private boolean canceled;

          @Override
          public void onAnimationCancel(Animator animation) {
            canceled = true;
            if (chromeToggleAnim == anim) chromeToggleAnim = null;
            a.motionRefreshLock.release(chromeToggleToken);
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            if (chromeToggleAnim != anim) return;
            chromeToggleAnim = null;
            a.motionRefreshLock.release(chromeToggleToken);
            if (!canceled) {
              if (hasPlayback) resetPlaybackTransforms();
              if (!showing) {
                hideChrome(bar);
                hideChrome(bottom);
              }
            }
          }
        });
    chromeToggleAnim = anim;
    anim.start();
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

  static float headerOutgoingAlpha(float progress) {
    return 1f - Motion.smoothstep(progress / 0.42f);
  }

  static float headerIncomingAlpha(float progress) {
    return Motion.smoothstep((progress - 0.48f) / 0.42f);
  }

  static float chromeHeaderCrossOutAlpha(float progress) {
    return 1f - Motion.smoothstep(progress / 0.40f);
  }

  static float chromeHeaderCrossInAlpha(float progress) {
    return Motion.smoothstep((progress - 0.46f) / 0.54f);
  }

  static float chromeExitAlpha(float progress) {
    return 1f - Motion.smoothstep(progress / 0.58f);
  }

  static float favoriteMorphFactor(float progress) {
    return Motion.smoothstep(Math.abs(Math.max(0f, Math.min(1f, progress)) - 0.5f) * 2f);
  }

  private void applyFavoriteVisual(boolean fav) {
    favoriteButton.setImageResource(fav ? R.drawable.ic_heart : R.drawable.ic_heart_outline);
    String favDescription = fav ? "Remove from favorites" : "Add to favorites";
    favoriteButton.setContentDescription(favDescription);
    favoriteButton.setTooltipText(favDescription);
    favoriteButton.setImageTintList(fav ? primaryTint : inkTint);
  }

  private String adjacentCaptionFor(int delta, Library.Item neighbor) {
    if (neighbor == null) return "";
    if (a.inTrash()) {
      String expiry = a.trashExpiryLabel(neighbor);
      String album = Library.album(neighbor);
      StringBuilder text = new StringBuilder("In Trash");
      if (expiry != null && !expiry.isEmpty()) text.append(" · ").append(expiry);
      if (!album.isEmpty()) text.append(" · ").append(album);
      return text.toString();
    }
    int n = member + delta;
    if (n >= 0 && n < stack.members().size()) {
      return "Burst · " + (n + 1) + " of " + stack.members().size();
    }
    var nextStack = a.neighbor(stack, delta);
    if (nextStack != null && nextStack.members().size() > 1) {
      int nextIndex = delta > 0 ? 1 : nextStack.members().size();
      return "Burst · " + nextIndex + " of " + nextStack.members().size();
    }
    return Library.album(neighbor);
  }

  private void pageProgress(int direction, float progress) {
    if (!showChrome || opening || closing || dismissing || backPreviewing) {
      if (pagingDir != 0) clearLivePagingChrome();
      return;
    }
    if (direction == 0 || progress <= 0f) {
      clearLivePagingChrome();
      return;
    }
    cancelChromeAnim(false);
    cancelActionChromeAnim(false);
    cancelPlaybackAnim(true);
    if (direction != pagingDir) {
      Library.Item neighbor = adjacentItem(direction);
      if (neighbor == null) {
        clearLivePagingChrome();
        return;
      }
      boolean restorePrevFav =
          pagingDir != 0 && !a.inTrash() && currentItem != null && pagingFavPreviewed != pagingCurFav;
      resetPagingChromeViews();
      if (restorePrevFav) applyFavoriteVisual(pagingCurFav);
      pagingDir = direction;
      pagingTargetItem = neighbor;
      String nextName = neighbor.name();
      String nextCaption = adjacentCaptionFor(direction, neighbor);
      pagingNameChanged = !nextName.contentEquals(name.getText());
      pagingCaptionChanged = !nextCaption.contentEquals(caption.getText());
      pagingCurFav = !a.inTrash() && a.isFavorite(item());
      pagingNextFav = !a.inTrash() && a.isFavorite(neighbor);
      pagingFavPreviewed = pagingCurFav;
      boolean curHasPlayback = playbackVisible();
      boolean nextVideo = neighbor.video();
      pagingLeavingVideo = curHasPlayback && !nextVideo;
      pagingSwitchingVideo = curHasPlayback && nextVideo;
      int nextMemberIdx = member + direction;
      boolean nextInBurst =
          nextMemberIdx >= 0 && nextMemberIdx < stack.members().size() && stack.members().size() > 1;
      boolean nextIsBurst = nextInBurst;
      Library.Stack nextStack = nextInBurst ? stack : a.neighbor(stack, direction);
      if (!nextInBurst) {
        nextIsBurst = nextStack != null && nextStack.members().size() > 1;
      }
      pagingLeavingBurst =
          burst != null && burst.view.getVisibility() == View.VISIBLE && !nextIsBurst;
      // Edit button stays visible for both photos and videos (non-trash).
      pagingHidingEdit = false;
      pagingHidingMotion =
          shouldFadeMotionOnPage(
              motionButton != null && motionButton.getVisibility() == View.VISIBLE,
              a.inTrash(),
              nextVideo,
              nextStack != null && nextStack.motion() != null,
              canHaveEmbeddedMotion(neighbor),
              knownMotionFor(neighbor, nextStack));
      pagingHidingAnim =
          animToggleButton != null
              && animToggleButton.getVisibility() == View.VISIBLE
              && nextVideo;
      if (pagingNameChanged || pagingCaptionChanged) {
        headerGhost.setContent(nextName, nextCaption, pagingNameChanged, pagingCaptionChanged);
        headerGhost.setAlpha(0f);
        headerGhost.setVisibility(View.VISIBLE);
      } else {
        headerGhost.setVisibility(View.INVISIBLE);
      }
    }
    lastPagingProgress = progress;
    float outAlpha = headerOutgoingAlpha(progress);
    float inAlpha = headerIncomingAlpha(progress);
    float outTx = -direction * dp14 * (1f - outAlpha);
    float inTx = direction * dp14 * (1f - inAlpha);
    if (pagingNameChanged) {
      name.setAlpha(outAlpha);
      name.setTranslationX(outTx);
    }
    if (pagingCaptionChanged) {
      caption.setAlpha(outAlpha);
      caption.setTranslationX(outTx);
    }
    if (pagingNameChanged || pagingCaptionChanged) {
      headerGhost.setAlpha(inAlpha);
      headerGhost.setTranslationX(inTx);
    }
    if (!a.inTrash() && pagingCurFav != pagingNextFav) {
      float f = favoriteMorphFactor(progress);
      float favAlpha = 0.35f + 0.65f * f;
      float favScale = 0.84f + 0.16f * f;
      favoriteButton.setAlpha(favAlpha);
      favoriteButton.setScaleX(favScale);
      favoriteButton.setScaleY(favScale);
      boolean wantFav = progress >= 0.5f ? pagingNextFav : pagingCurFav;
      if (wantFav != pagingFavPreviewed) {
        pagingFavPreviewed = wantFav;
        applyFavoriteVisual(wantFav);
      }
    }
    float ea = chromeExitAlpha(progress);
    if (pagingLeavingVideo && playback != null) {
      playback.setAlpha(ea);
      playback.setTranslationY(dp10 * (1f - ea));
      float pbScale = 0.95f + 0.05f * ea;
      playback.setScaleX(pbScale);
      playback.setScaleY(pbScale);
    } else if (pagingSwitchingVideo && playback != null) {
      playback.setAlpha(1f - 0.25f * (float) Math.sin(progress * Math.PI));
    }
    if (pagingLeavingBurst && burst != null) {
      burst.view.setAlpha(ea);
      burst.view.setTranslationY(dp10 * (1f - ea));
    }
    float condScale = 0.84f + 0.16f * ea;
    if (pagingHidingEdit) {
      editButton.setAlpha(ea);
      editButton.setScaleX(condScale);
      editButton.setScaleY(condScale);
    }
    if (pagingHidingMotion && motionButton != null) {
      motionButton.setAlpha(ea);
      motionButton.setScaleX(condScale);
      motionButton.setScaleY(condScale);
    }
    if (pagingHidingAnim && animToggleButton != null) {
      animToggleButton.setAlpha(ea);
      animToggleButton.setScaleX(condScale);
      animToggleButton.setScaleY(condScale);
    }
  }

  private void resetPagingChromeViews() {
    headerGhost.setVisibility(View.INVISIBLE);
    headerGhost.setAlpha(1f);
    headerGhost.setTranslationX(0f);
    name.setAlpha(1f);
    name.setTranslationX(0f);
    name.setTranslationY(0f);
    caption.setAlpha(1f);
    caption.setTranslationX(0f);
    caption.setTranslationY(0f);
    favoriteButton.setAlpha(1f);
    favoriteButton.setScaleX(1f);
    favoriteButton.setScaleY(1f);
    editButton.setAlpha(1f);
    editButton.setScaleX(1f);
    editButton.setScaleY(1f);
    if (motionButton != null) {
      motionButton.setAlpha(1f);
      motionButton.setScaleX(1f);
      motionButton.setScaleY(1f);
    }
    if (animToggleButton != null) {
      animToggleButton.setAlpha(1f);
      animToggleButton.setScaleX(1f);
      animToggleButton.setScaleY(1f);
    }
    if (playback != null) {
      resetPlaybackTransforms();
    }
    if (burst != null) {
      burst.view.setAlpha(1f);
      burst.view.setTranslationY(0f);
    }
  }

  private void clearLivePagingChrome() {
    if (pagingDir == 0 && headerGhost.getVisibility() == View.INVISIBLE) return;
    boolean restoreFav =
        pagingDir != 0 && !a.inTrash() && currentItem != null && pagingFavPreviewed != a.isFavorite(currentItem);
    pagingDir = 0;
    lastPagingProgress = 0f;
    pagingTargetItem = null;
    pagingNameChanged = false;
    pagingCaptionChanged = false;
    pagingLeavingVideo = false;
    pagingSwitchingVideo = false;
    pagingLeavingBurst = false;
    pagingHidingEdit = false;
    pagingHidingMotion = false;
    pagingHidingAnim = false;
    resetPagingChromeViews();
    if (restoreFav) applyFavoriteVisual(a.isFavorite(currentItem));
  }

  private void cancelChromeAnim(boolean resetTargets) {
    if (chromeAnim != null) {
      ValueAnimator anim = chromeAnim;
      chromeAnim = null;
      anim.removeAllListeners();
      anim.cancel();
    }
    a.motionRefreshLock.release(chromeAnimToken);
    if (resetTargets) resetChromeAnimTargets();
  }

  private void cancelActionChromeAnim(boolean resetTargets) {
    if (actionFlipListener != null) {
      ViewTreeObserver vto = actions.getViewTreeObserver();
      if (vto.isAlive()) vto.removeOnPreDrawListener(actionFlipListener);
      actionFlipListener = null;
    }
    if (actionChromeAnim != null) {
      ValueAnimator anim = actionChromeAnim;
      actionChromeAnim = null;
      anim.removeAllListeners();
      anim.cancel();
    }
    a.motionRefreshLock.release(actionChromeAnimToken);
    if (resetTargets) resetActionChromeTargets();
  }

  private void resetActionChromeTargets() {
    for (int i = 0; i < actionFlipCount; i++) {
      View v = actionFlipViews[i];
      if (v != null) v.setTranslationX(0f);
      actionFlipViews[i] = null;
    }
    actionFlipCount = 0;
    for (int i = 0; i < actionInCount; i++) {
      View v = actionInViews[i];
      if (v != null) {
        v.setAlpha(1f);
        if (v != motionButton || motionPillAnim == null) {
          v.setScaleX(1f);
          v.setScaleY(1f);
        }
      }
      actionInViews[i] = null;
    }
    actionInCount = 0;
  }

  private void detachFromActionInViews(View target) {
    if (target == null) return;
    int kept = 0;
    for (int i = 0; i < actionInCount; i++) {
      View v = actionInViews[i];
      if (v == target) continue;
      actionInViews[kept] = v;
      actionInStartAlpha[kept] = actionInStartAlpha[i];
      actionInStartScale[kept] = actionInStartScale[i];
      kept++;
    }
    for (int i = kept; i < actionInCount; i++) actionInViews[i] = null;
    actionInCount = kept;
  }

  private void applyActionChromeFrame(float t) {
    float inv = 1f - t;
    for (int i = 0; i < actionFlipCount; i++) {
      View v = actionFlipViews[i];
      if (v != null) v.setTranslationX(actionFlipDx[i] * inv);
    }
    for (int i = 0; i < actionInCount; i++) {
      View v = actionInViews[i];
      if (v == null) continue;
      float a0 = actionInStartAlpha[i];
      v.setAlpha(a0 + (1f - a0) * t);
      if (v != motionButton || motionPillAnim == null) {
        float s0 = actionInStartScale[i];
        float s = s0 + (1f - s0) * t;
        v.setScaleX(s);
        v.setScaleY(s);
      }
    }
  }

  private void startActionChromeAnim() {
    int dur = a.settings.duration(200);
    if (dur == 0) {
      resetActionChromeTargets();
      return;
    }
    applyActionChromeFrame(0f);
    a.motionRefreshLock.acquire(actionChromeAnimToken, view);
    ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
    anim.setDuration(dur);
    anim.setInterpolator(Motion.EMPHASIZED_DECELERATE);
    anim.addUpdateListener(
        v -> {
          if (actionChromeAnim != anim) return;
          applyActionChromeFrame((float) v.getAnimatedValue());
          a.motionRefreshLock.pulse(actionChromeAnimToken, view);
        });
    anim.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationCancel(Animator animation) {
            if (actionChromeAnim == anim) actionChromeAnim = null;
            a.motionRefreshLock.release(actionChromeAnimToken);
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            if (actionChromeAnim != anim) return;
            actionChromeAnim = null;
            a.motionRefreshLock.release(actionChromeAnimToken);
            resetActionChromeTargets();
          }
        });
    actionChromeAnim = anim;
    anim.start();
  }

  private void startActionChromeAnimation(
      View[] prevChildren,
      boolean[] prevVisible,
      float[] prevLeft,
      float[] prevAlpha,
      float[] prevScale,
      int prevChildCount,
      boolean hasActionLayout) {
    if (a.settings.duration(1) == 0) return;
    actionFlipCount = 0;
    actionInCount = 0;
    boolean anyActionVisibilityChanged = false;
    for (int i = 0; i < prevChildCount; i++) {
      View prev = prevChildren[i];
      if (prev != null && prevVisible[i] && prev.getVisibility() != View.VISIBLE) {
        anyActionVisibilityChanged = true;
        break;
      }
    }
    if (!anyActionVisibilityChanged) {
      for (int i = 0; i < actions.getChildCount(); i++) {
        View child = actions.getChildAt(i);
        if (child.getVisibility() != View.VISIBLE) continue;
        int idx = -1;
        for (int j = 0; j < prevChildCount; j++) {
          if (prevChildren[j] == child) {
            idx = j;
            break;
          }
        }
        if (idx < 0 || !prevVisible[idx]) {
          anyActionVisibilityChanged = true;
          break;
        }
      }
    }
    boolean needFlipMeasure = false;
    for (int i = 0; i < actions.getChildCount(); i++) {
      View child = actions.getChildAt(i);
      if (child.getVisibility() != View.VISIBLE) continue;
      int idx = -1;
      for (int j = 0; j < prevChildCount; j++) {
        if (prevChildren[j] == child) {
          idx = j;
          break;
        }
      }
      boolean newlyVisible = idx < 0 || !prevVisible[idx];
      boolean partiallyRevealed = idx >= 0 && prevAlpha[idx] < 0.99f;
      if (newlyVisible || partiallyRevealed) {
        if (actionInCount < actionInViews.length) {
          float startA = newlyVisible ? 0f : prevAlpha[idx];
          float startS = newlyVisible ? 0.82f : prevScale[idx];
          actionInViews[actionInCount] = child;
          actionInStartAlpha[actionInCount] = startA;
          actionInStartScale[actionInCount] = startS;
          actionInCount++;
          child.setAlpha(startA);
          if (child != motionButton || motionPillAnim == null) {
            child.setScaleX(startS);
            child.setScaleY(startS);
          }
        }
      }
      if (!newlyVisible
          && hasActionLayout
          && anyActionVisibilityChanged
          && actionFlipCount < actionFlipViews.length) {
        actionFlipViews[actionFlipCount] = child;
        actionFlipDx[actionFlipCount] = prevLeft[idx];
        actionFlipCount++;
        needFlipMeasure = true;
      }
    }
    if (actionInCount == 0 && !needFlipMeasure) return;
    if (needFlipMeasure) {
      actionFlipListener =
          new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
              if (actionFlipListener == this) {
                ViewTreeObserver vto = actions.getViewTreeObserver();
                if (vto.isAlive()) vto.removeOnPreDrawListener(this);
                actionFlipListener = null;
              }
              if (closed || closing) {
                resetActionChromeTargets();
                return true;
              }
              int kept = 0;
              for (int i = 0; i < actionFlipCount; i++) {
                View v = actionFlipViews[i];
                if (v == null || v.getVisibility() != View.VISIBLE) continue;
                float dx = actionFlipDx[i] - v.getLeft();
                if (Math.abs(dx) >= 0.5f) {
                  actionFlipViews[kept] = v;
                  actionFlipDx[kept] = dx;
                  v.setTranslationX(dx);
                  kept++;
                }
              }
              for (int i = kept; i < actionFlipCount; i++) actionFlipViews[i] = null;
              actionFlipCount = kept;
              if (actionInCount > 0 || actionFlipCount > 0) {
                startActionChromeAnim();
              } else {
                resetActionChromeTargets();
              }
              return true;
            }
          };
      actions.getViewTreeObserver().addOnPreDrawListener(actionFlipListener);
      actions.invalidate();
    } else {
      startActionChromeAnim();
    }
  }

  private void resetChromeAnimTargets() {
    chromeAnimHeaderLive = false;
    chromeAnimHeaderCross = false;
    chromeAnimFavPulse = false;
    chromeAnimNameChanged = false;
    chromeAnimCaptionChanged = false;
    chromeAnimCrossStartAlpha = 1f;
    chromeAnimCrossStartTx = 0f;
    headerGhost.setVisibility(View.INVISIBLE);
    headerGhost.setAlpha(1f);
    headerGhost.setTranslationX(0f);
    name.setAlpha(1f);
    name.setTranslationX(0f);
    caption.setAlpha(1f);
    caption.setTranslationX(0f);
    for (int i = 0; i < chromeInCount; i++) {
      View v = chromeInViews[i];
      if (v != null) {
        v.setAlpha(1f);
        v.setScaleX(1f);
        v.setScaleY(1f);
        v.setTranslationY(0f);
      }
      chromeInViews[i] = null;
    }
    chromeInCount = 0;
    if (favoriteButton.getAlpha() != 1f
        || favoriteButton.getScaleX() != 1f
        || favoriteButton.getScaleY() != 1f) {
      favoriteButton.setAlpha(1f);
      favoriteButton.setScaleX(1f);
      favoriteButton.setScaleY(1f);
    }
  }

  private void addChromeIn(View v, float startScale, float startTy) {
    if (v == null || chromeInCount >= chromeInViews.length) return;
    chromeInViews[chromeInCount] = v;
    chromeInScale[chromeInCount] = startScale;
    chromeInTy[chromeInCount] = startTy;
    chromeInCount++;
    v.setAlpha(0f);
    if (startScale != 1f) {
      v.setScaleX(startScale);
      v.setScaleY(startScale);
    }
    if (startTy != 0f) v.setTranslationY(startTy);
  }

  private void applyChromeAnimFrame(float t) {
    float inv = 1f - t;
    if (chromeAnimHeaderLive) {
      float aVal = chromeAnimHeaderStartAlpha + (1f - chromeAnimHeaderStartAlpha) * t;
      float tx = chromeAnimHeaderStartTx * inv;
      if (chromeAnimNameChanged) {
        name.setAlpha(aVal);
        name.setTranslationX(tx);
      }
      if (chromeAnimCaptionChanged) {
        caption.setAlpha(aVal);
        caption.setTranslationX(tx);
      }
    } else if (chromeAnimHeaderCross) {
      float outAlpha = chromeAnimCrossStartAlpha * chromeHeaderCrossOutAlpha(t);
      float inAlpha = chromeHeaderCrossInAlpha(t);
      float outTx = chromeAnimCrossStartTx - chromeAnimHeaderDir * dp14 * (1f - chromeHeaderCrossOutAlpha(t));
      float inTx = chromeAnimHeaderDir * dp14 * (1f - inAlpha);
      if (chromeAnimNameChanged) {
        name.setAlpha(inAlpha);
        name.setTranslationX(inTx);
      }
      if (chromeAnimCaptionChanged) {
        caption.setAlpha(inAlpha);
        caption.setTranslationX(inTx);
      }
      headerGhost.setAlpha(outAlpha);
      headerGhost.setTranslationX(outTx);
    }
    if (chromeAnimFavPulse) {
      float fa = 0.5f + 0.5f * t;
      float fs = 0.86f + 0.14f * t;
      favoriteButton.setAlpha(fa);
      favoriteButton.setScaleX(fs);
      favoriteButton.setScaleY(fs);
    }
    for (int i = 0; i < chromeInCount; i++) {
      View v = chromeInViews[i];
      if (v == null) continue;
      if (v == playback && v.getWidth() > 0 && v.getHeight() > 0) {
        v.setPivotX(v.getWidth() * 0.5f);
        v.setPivotY(v.getHeight());
      }
      v.setAlpha(t);
      float s0 = chromeInScale[i];
      if (s0 != 1f) {
        float s = s0 + (1f - s0) * t;
        v.setScaleX(s);
        v.setScaleY(s);
      }
      float ty0 = chromeInTy[i];
      if (ty0 != 0f) v.setTranslationY(ty0 * inv);
    }
  }

  private void startCommitChromeAnimation(
      boolean eligible,
      int stepDir,
      boolean matchedLive,
      float liveProgress,
      int liveDir,
      boolean liveFavSwapped,
      String oldName,
      String oldCaption,
      boolean nameChanged,
      boolean captionChanged,
      boolean oldFav,
      boolean wasPlaybackVisible,
      boolean wasBurstVisible,
      View[] prevChildren,
      boolean[] prevVisible,
      float[] prevLeft,
      float[] prevAlpha,
      float[] prevScale,
      int prevChildCount,
      boolean hasActionLayout) {
    if (!eligible || a.settings.duration(1) == 0) return;
    chromeAnimHeaderLive = false;
    chromeAnimHeaderCross = false;
    chromeAnimFavPulse = false;
    chromeAnimNameChanged = nameChanged;
    chromeAnimCaptionChanged = captionChanged;
    chromeAnimCrossStartAlpha = 1f;
    chromeAnimCrossStartTx = 0f;
    chromeInCount = 0;
    if (nameChanged || captionChanged) {
      if (matchedLive) {
        if (liveProgress >= 0.45f) {
          if (liveProgress < 0.90f) {
            float inA = headerIncomingAlpha(liveProgress);
            chromeAnimHeaderLive = true;
            chromeAnimHeaderStartAlpha = inA;
            chromeAnimHeaderStartTx = liveDir * dp14 * (1f - inA);
          }
        } else {
          // Rapid flick committed before midpoint: cleanly finish fading old header out before
          // fading new header in, avoiding both snap and overlap.
          float outA = headerOutgoingAlpha(liveProgress);
          chromeAnimHeaderCross = true;
          chromeAnimHeaderDir = liveDir != 0 ? liveDir : (stepDir != 0 ? stepDir : 1);
          chromeAnimCrossStartAlpha = outA;
          chromeAnimCrossStartTx = -chromeAnimHeaderDir * dp14 * (1f - outA);
          headerGhost.setContent(oldName, oldCaption, nameChanged, captionChanged);
          headerGhost.setAlpha(outA);
          headerGhost.setTranslationX(chromeAnimCrossStartTx);
          headerGhost.setVisibility(View.VISIBLE);
        }
      } else {
        chromeAnimHeaderCross = true;
        chromeAnimHeaderDir = stepDir != 0 ? stepDir : 1;
        headerGhost.setContent(oldName, oldCaption, nameChanged, captionChanged);
        headerGhost.setAlpha(1f);
        headerGhost.setTranslationX(0f);
        headerGhost.setVisibility(View.VISIBLE);
      }
    }
    if (!wasPlaybackVisible && playbackVisible()) {
      addChromeIn(playback, 0.94f, dp14);
    }
    if (!wasBurstVisible && burst != null && burst.view.getVisibility() == View.VISIBLE) {
      addChromeIn(burst.view, 1f, dp10);
    }
    startActionChromeAnimation(
        prevChildren,
        prevVisible,
        prevLeft,
        prevAlpha,
        prevScale,
        prevChildCount,
        hasActionLayout);
    if (!a.inTrash() && !liveFavSwapped && oldFav != a.isFavorite(item())) {
      chromeAnimFavPulse = true;
    }
    if (!chromeAnimHeaderLive
        && !chromeAnimHeaderCross
        && !chromeAnimFavPulse
        && chromeInCount == 0) {
      return;
    }
    startChromeAnim();
  }

  private void startChromeAnim() {
    int dur = a.settings.duration(200);
    if (dur == 0) {
      resetChromeAnimTargets();
      return;
    }
    applyChromeAnimFrame(0f);
    a.motionRefreshLock.acquire(chromeAnimToken, view);
    ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
    anim.setDuration(dur);
    anim.setInterpolator(Motion.EMPHASIZED_DECELERATE);
    anim.addUpdateListener(
        v -> {
          if (chromeAnim != anim) return;
          applyChromeAnimFrame((float) v.getAnimatedValue());
          a.motionRefreshLock.pulse(chromeAnimToken, view);
        });
    anim.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationCancel(Animator animation) {
            if (chromeAnim == anim) chromeAnim = null;
            a.motionRefreshLock.release(chromeAnimToken);
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            if (chromeAnim != anim) return;
            chromeAnim = null;
            a.motionRefreshLock.release(chromeAnimToken);
            resetChromeAnimTargets();
          }
        });
    chromeAnim = anim;
    anim.start();
  }

  private void animateAsyncControlsUpdate() {
    if (opening || closing || closed || !showChrome || dismissing || backPreviewing || pagingDir != 0) {
      controls();
      return;
    }
    if (a.settings.duration(1) == 0 || actions.getWidth() <= 0) {
      controls();
      return;
    }
    int n = Math.min(actions.getChildCount(), 8);
    View[] prevChildren = new View[n];
    boolean[] prevVisible = new boolean[n];
    float[] prevLeft = new float[n];
    float[] prevAlpha = new float[n];
    float[] prevScale = new float[n];
    for (int i = 0; i < n; i++) {
      View c = actions.getChildAt(i);
      prevChildren[i] = c;
      prevVisible[i] = c.getVisibility() == View.VISIBLE;
      prevLeft[i] = c.getLeft() + c.getTranslationX();
      prevAlpha[i] = c.getAlpha();
      prevScale[i] = c.getScaleX();
    }
    cancelActionChromeAnim(false);
    controls();
    startActionChromeAnimation(prevChildren, prevVisible, prevLeft, prevAlpha, prevScale, n, true);
  }

  private final class HeaderGhostView extends View {
    private final android.text.TextPaint namePaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final android.text.TextPaint captionPaint =
        new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
    private CharSequence rawName = "";
    private CharSequence rawCaption = "";
    private CharSequence drawnName = "";
    private CharSequence drawnCaption = "";
    private boolean showName, showCaption;
    private int ellipsizedNameWidth = -1;
    private int ellipsizedCapWidth = -1;
    private final int nameBaseAlpha, captionBaseAlpha;

    HeaderGhostView(Context c) {
      super(c);
      setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
      namePaint.set(name.getPaint());
      namePaint.setColor(viewerInkColor);
      captionPaint.set(caption.getPaint());
      captionPaint.setColor(viewerMutedColor);
      nameBaseAlpha = Color.alpha(viewerInkColor);
      captionBaseAlpha = Color.alpha(viewerMutedColor);
      namePaint.setAlpha(nameBaseAlpha);
      captionPaint.setAlpha(captionBaseAlpha);
    }

    @Override
    public boolean hasOverlappingRendering() {
      return false;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
      int w =
          MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
              ? headerLabels.getMeasuredWidth()
              : MeasureSpec.getSize(widthMeasureSpec);
      setMeasuredDimension(w, headerLabels.getMeasuredHeight());
    }

    void setContent(
        CharSequence gName, CharSequence gCaption, boolean drawName, boolean drawCaption) {
      rawName = gName == null ? "" : gName;
      rawCaption = gCaption == null ? "" : gCaption;
      showName = drawName;
      showCaption = drawCaption;
      ellipsizedNameWidth = -1;
      ellipsizedCapWidth = -1;
      ensureEllipsized();
      invalidate();
    }

    private void ensureEllipsized() {
      int nameAvail = name.getWidth() - name.getCompoundPaddingLeft() - name.getCompoundPaddingRight();
      int capAvail =
          caption.getWidth() - caption.getCompoundPaddingLeft() - caption.getCompoundPaddingRight();
      if (nameAvail > 0 && nameAvail != ellipsizedNameWidth) {
        ellipsizedNameWidth = nameAvail;
        drawnName =
            showName
                ? TextUtils.ellipsize(rawName, namePaint, nameAvail, TextUtils.TruncateAt.MIDDLE)
                : "";
      }
      if (capAvail > 0 && capAvail != ellipsizedCapWidth) {
        ellipsizedCapWidth = capAvail;
        drawnCaption =
            showCaption
                ? TextUtils.ellipsize(rawCaption, captionPaint, capAvail, TextUtils.TruncateAt.END)
                : "";
      }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
      super.onSizeChanged(w, h, oldW, oldH);
      ellipsizedNameWidth = -1;
      ellipsizedCapWidth = -1;
      ensureEllipsized();
    }

    @Override
    protected void onDraw(Canvas canvas) {
      ensureEllipsized();
      if (showName && drawnName.length() > 0) {
        namePaint.setAlpha(nameBaseAlpha);
        canvas.drawText(
            drawnName,
            0,
            drawnName.length(),
            headerLabels.getLeft() + name.getLeft() + name.getCompoundPaddingLeft(),
            headerLabels.getTop() + name.getTop() + name.getBaseline(),
            namePaint);
      }
      if (showCaption && drawnCaption.length() > 0) {
        captionPaint.setAlpha(captionBaseAlpha);
        canvas.drawText(
            drawnCaption,
            0,
            drawnCaption.length(),
            headerLabels.getLeft() + caption.getLeft() + caption.getCompoundPaddingLeft(),
            headerLabels.getTop() + caption.getTop() + caption.getBaseline(),
            captionPaint);
      }
    }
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
      if (dismissing) {
        cancelChromeAnim(true);
        cancelActionChromeAnim(true);
        cancelChromeToggleAnim();
        cancelPlaybackAnim(true);
        clearLivePagingChrome();
        bar.animate().cancel();
        bottom.animate().cancel();
        if (!showChrome) {
          hideChrome(bar);
          hideChrome(bottom);
        }
      } else {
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
    if (!opening) return;
    opening = false;
    if (pendingVideoPlay) {
      pendingVideoPlay = false;
      int token = generation;
      main.post(
          () -> {
            if (!closed && !closing && token == generation && item().video()) {
              play(item(), false, true);
            }
          });
    } else if (firstVideoFrame) {
      revealVideoFrame();
    }
    if (drawable != null && image.getParent() == stage) {
      pendingProgressiveDrawable = null;
      image.upgrade(drawable);
      startImageAnimation();
    } else if (pendingProgressiveDrawable != null && image.getParent() == stage) {
      Drawable progressive = pendingProgressiveDrawable;
      pendingProgressiveDrawable = null;
      image.upgrade(progressive);
    }
    if (pendingRawCaption) {
      pendingRawCaption = false;
      if (!a.inTrash()) caption.setText(a.getString(R.string.embedded_raw_preview));
    }
    if (isAnimatedImage() || embedded) animateAsyncControlsUpdate();
    int token = generation;
    boolean probe = pendingMotionProbe;
    CachedEntry entry = pendingMotionEntry;
    pendingMotionProbe = false;
    pendingMotionEntry = null;
    main.post(
        () -> {
          if (closed || closing) return;
          applyWindowHdr();
          if (token == generation && probe) {
            probeMotionPhoto(item(), token, entry);
          }
          if (token == generation && !item().video() && sourceWidth > 0 && sourceHeight > 0) {
            warmDetailDecoder(item(), token, sourceWidth, sourceHeight);
          }
          warmNeighbors();
        });
  }

  void previewBack(float progress) {
    if (opening || closing || closed || transition != null || swipe.moving()) return;
    cancelOpenFinishAnim(true);
    boolean zoomed = videoZoom != null ? videoZoom.isZoomed() : image.isZoomed();
    if (zoomed) return;
    cancelBackRestoreAnim();
    float clamped = Math.max(0f, Math.min(1f, progress));
    if (!backPreviewing) {
      backPreviewing = true;
      cancelChromeAnim(true);
      cancelActionChromeAnim(true);
      cancelChromeToggleAnim();
      cancelPlaybackAnim(true);
      clearLivePagingChrome();
      bar.animate().cancel();
      bottom.animate().cancel();
      updateVideoSurfaceBoost();
    }
    float scale = 1f - .12f * clamped;
    stage.setScaleX(scale);
    stage.setScaleY(scale);
    backdrop.setAlpha(Math.round(255 * (1f - .45f * clamped)));
    transitionChrome((1f - clamped) * (1f - clamped));
  }

  private void cancelBackRestoreAnim() {
    if (backCancelAnim == null) {
      a.motionRefreshLock.release(backCancelToken);
      updateVideoSurfaceBoost();
      return;
    }
    backCancelAnim.removeAllListeners();
    backCancelAnim.cancel();
    backCancelAnim = null;
    a.motionRefreshLock.release(backCancelToken);
    updateVideoSurfaceBoost();
  }

  void cancelBackPreview() {
    if (!backPreviewing) return;
    cancelBackRestoreAnim();
    backPreviewing = false;
    int dur = a.settings.duration(180);
    float startScale = stage.getScaleX();
    float startBg = backdrop.getAlpha() / 255f;
    float startChrome = bar.getAlpha();
    float endChrome = showChrome ? 1f : 0f;
    if (dur == 0) {
      stage.setScaleX(1f);
      stage.setScaleY(1f);
      backdrop.setAlpha(255);
      transitionChrome(endChrome);
      updateVideoSurfaceBoost();
      return;
    }
    a.motionRefreshLock.acquire(backCancelToken, view);
    a.motionRefreshLock.startFling(backCancelToken, view);
    ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
    anim.setDuration(dur);
    anim.setInterpolator(Motion.EMPHASIZED_DECELERATE);
    anim.addUpdateListener(
        v -> {
          float f = (float) v.getAnimatedValue();
          float s = startScale + (1f - startScale) * f;
          stage.setScaleX(s);
          stage.setScaleY(s);
          backdrop.setAlpha(Math.round(255 * (startBg + (1f - startBg) * f)));
          transitionChrome(startChrome + (endChrome - startChrome) * f);
          a.motionRefreshLock.pulse(backCancelToken, view);
        });
    anim.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationEnd(Animator animation) {
            if (backCancelAnim != anim) return;
            backCancelAnim = null;
            a.motionRefreshLock.release(backCancelToken);
            updateVideoSurfaceBoost();
          }
        });
    backCancelAnim = anim;
    updateVideoSurfaceBoost();
    anim.start();
  }

  private boolean isAnimatedImage() {
    if (motionPlaying || item().video()) return false;
    return drawable instanceof Animatable || (info != null && info.optInt("frames", 1) >= 2);
  }

  private void toggleImageAnimation() {
    if (!isAnimatedImage()) return;
    if (animationFinished) {
      userPausedAnimation = false;
      animationFinished = false;
      if (session != null && info != null) {
        // Restart so the next frame presented is frame 0 and the loop count begins afresh.
        frame = Math.max(0, info.optInt("frames", 1) - 1);
        loops = -1;
        nextFrameDeadline = 0L;
        animationEpoch++;
        cancelPendingFrame();
      }
      startImageAnimation();
      controls();
      return;
    }
    userPausedAnimation = !userPausedAnimation;
    if (userPausedAnimation) {
      animationEpoch++;
      cancelPendingFrame();
      nextFrameDeadline = 0L;
      if (drawable instanceof Animatable anim) anim.stop();
    } else {
      animationFinished = false;
      startImageAnimation();
    }
    controls();
  }

  private void startImageAnimation() {
    if (userPausedAnimation) return;
    if (!paused && drawable instanceof Animatable anim) anim.start();
    if (session != null && info != null) {
      frameDelay = session.delay;
      nextFrameDeadline = 0L;
      scheduleFrame();
    }
  }

  private void updateColorMode(int requested) {
    colorMode = requested;
    if (!opening) applyWindowHdr();
  }

  private void applyWindowHdr() {
    int effective = a.settings.hdrDisabled() ? ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT : colorMode;
    a.applyWindowColorMode(effective, a.settings.hdrHeadroomCap());
  }

  private void applyVideoSurfaceHdr() {
    if (Build.VERSION.SDK_INT < 35 || video == null) return;
    View surfaceView = video.getVideoSurfaceView();
    if (surfaceView instanceof SurfaceView sv) {
      SurfaceControl sc = sv.getSurfaceControl();
      if (sc != null && sc.isValid()) {
        try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
          tx.setDesiredHdrHeadroom(sc, a.settings.hdrHeadroomCap()).apply();
        } catch (RuntimeException ignored) {
        }
      }
    }
  }

  private float extractPlayerVideoFrameRate() {
    if (player == null) return 0f;
    Format videoFormat = player.getVideoFormat();
    if (videoFormat != null
        && Float.isFinite(videoFormat.frameRate)
        && videoFormat.frameRate > 0f) {
      return videoFormat.frameRate;
    }
    Tracks tracks = player.getCurrentTracks();
    if (tracks != null) {
      for (Tracks.Group group : tracks.getGroups()) {
        if (group.getType() != C.TRACK_TYPE_VIDEO || !group.isSelected()) continue;
        for (int i = 0; i < group.length; i++) {
          if (!group.isTrackSelected(i)) continue;
          Format f = group.getTrackFormat(i);
          if (f != null && Float.isFinite(f.frameRate) && f.frameRate > 0f) {
            return f.frameRate;
          }
        }
      }
    }
    return 0f;
  }

  private void updateVideoFrameRate() {
    float fps = extractPlayerVideoFrameRate();
    if (fps > 0f) {
      videoNativeFps = fps;
      updateVideoSurfaceBoost();
    } else if (!videoMetadataProbed && !motionPlaying && item().video()) {
      videoMetadataProbed = true;
      probeVideoFrameRate(item(), generation);
    }
  }

  private void probeVideoFrameRate(Library.Item media, int token) {
    if (closed || media == null || !media.video() || metadata.isShutdown()) return;
    Context appCtx = a.getApplicationContext();
    try {
      metadata.execute(
          () -> {
            if (closed || token != generation) return;
            float probed = 0f;
            try (MediaMetadataRetriever r = new MediaMetadataRetriever()) {
              r.setDataSource(appCtx, media.uri());
              long frameCount =
                  parseLongSafe(
                      r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT));
              long durationMs =
                  parseLongSafe(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
              float captureFps =
                  parseFloatSafe(
                      r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE));
              probed =
                  DisplayRefresh.resolveVideoFrameRate(
                      Format.NO_VALUE, frameCount, durationMs, captureFps);
            } catch (RuntimeException | IOException ignored) {
            }
            if (probed > 0f && !closed && token == generation) {
              float detectedFps = probed;
              main.post(
                  () -> {
                    if (!closed && !closing && token == generation && video != null) {
                      if (videoNativeFps <= 0f) {
                        videoNativeFps = detectedFps;
                        updateVideoSurfaceBoost();
                      }
                    }
                  });
            }
          });
    } catch (RejectedExecutionException ignored) {
    }
  }

  private static long parseLongSafe(String raw) {
    if (raw == null || raw.isEmpty()) return 0L;
    try {
      return Long.parseLong(raw.trim());
    } catch (NumberFormatException ignored) {
      return 0L;
    }
  }

  private static float parseFloatSafe(String raw) {
    if (raw == null || raw.isEmpty()) return 0f;
    try {
      return Float.parseFloat(raw.trim());
    } catch (NumberFormatException ignored) {
      return 0f;
    }
  }

  private void reapplyVideoSurfaceBoost() {
    if (!closed && video != null && videoSurfaceBoosted) {
      DisplayRefresh.setVideoSurfaceFrameRate(video.getVideoSurfaceView(), view, true, 0f);
    }
  }

  private boolean isHighFpsVideoPlaying() {
    if (video == null || player == null || closing || closed || lifecyclePaused || dialogPaused) {
      return false;
    }
    if (!player.isPlaying()) return false;
    return DisplayRefresh.shouldKeepPeakRateForVideo(
        DisplayRefresh.currentPeakRefreshRate(view),
        videoNativeFps,
        player.getPlaybackParameters().speed);
  }

  private void updateVideoSurfaceBoost() {
    if (video == null) return;
    boolean highFpsPlaying = isHighFpsVideoPlaying();
    if (highFpsPlaying
        && (!videoHighFpsHeld || !a.motionRefreshLock.hasHolder(videoHighFpsToken))) {
      videoHighFpsHeld = true;
      a.motionRefreshLock.acquire(videoHighFpsToken, view);
    } else if (!highFpsPlaying && videoHighFpsHeld) {
      videoHighFpsHeld = false;
      a.motionRefreshLock.release(videoHighFpsToken);
    }
    boolean shouldBoost =
        highFpsPlaying
            || swipe.moving()
            || (videoZoom != null && videoZoom.isMoving())
            || scrubbingVideo
            || closingVideoPixelCopy
            || backPreviewing
            || backCancelAnim != null
            || closing;
    if (shouldBoost == videoSurfaceBoosted) return;
    videoSurfaceBoosted = shouldBoost;
    main.removeCallbacks(reapplyVideoSurfaceBoost);
    if (shouldBoost) {
      if (player != null) {
        player.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF);
      }
      DisplayRefresh.setVideoSurfaceFrameRate(video.getVideoSurfaceView(), view, true, 0f);
      // Re-apply after ExoPlayer's playback thread handles MSG_SET_CHANGE_FRAME_RATE_STRATEGY,
      // which calls clearSurfaceFrameRate() asynchronously when switching to OFF.
      main.postDelayed(reapplyVideoSurfaceBoost, 60L);
    } else {
      DisplayRefresh.setVideoSurfaceFrameRate(video.getVideoSurfaceView(), view, false, 0f);
      if (player != null) {
        player.setVideoChangeFrameRateStrategy(
            C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS);
      }
    }
  }

  void onHdrModeChanged() {
    if (closed) return;
    nearby.evictAll();
    if (!opening) applyWindowHdr();
    applyVideoSurfaceHdr();
    if (video != null && player != null) {
      if (playerHdrDisabled != a.settings.hdrDisabled()) {
        long pos = videoPositionMs();
        boolean wasPlaying = videoPlaying();
        float prevSpeed = player.getPlaybackParameters().speed;
        boolean wasMotion = motionPlaying;
        Library.Item media =
            wasMotion ? (stack.motion() == null ? item() : stack.motion()) : item();
        boolean embeddedFile = wasMotion && embedded && stack.motion() == null;
        releasePlayer();
        pendingPlaybackSpeed = prevSpeed;
        restoreVideoState(pos, wasPlaying);
        play(media, embeddedFile, false);
      }
    } else if (image.getParent() == stage) {
      boolean toggledDisable =
          (renderedHdrMode == GallerySettings.HDR_OFF) != a.settings.hdrDisabled();
      if (toggledDisable || Build.VERSION.SDK_INT == 34) {
        show();
      }
    }
  }

  private void bindPlayback(boolean animateIn) {
    if (playback == null) {
      playback =
          (PlayerControlView) a.getLayoutInflater().inflate(R.layout.video_controls, bottom, false);
      bottom.addView(playback, 0);
      videoTimelineRow = playback.findViewById(R.id.video_timeline_row);
      videoButtonsRow = playback.findViewById(R.id.video_buttons_row);
      exoPositionView = playback.findViewById(androidx.media3.ui.R.id.exo_position);
      exoDurationView = playback.findViewById(androidx.media3.ui.R.id.exo_duration);
      liveBadge = playback.findViewById(R.id.live_badge);
      if (liveBadge != null) {
        liveBadge.setBackground(Ui.shape(a.color(R.color.primary), a.dp(999)));
        liveBadge.setTextColor(
            MaterialColors.getColor(
                a, com.google.android.material.R.attr.colorOnPrimary, 0xFF32170C));
      }
      livePlayPauseButton = playback.findViewById(R.id.live_play_pause);
      if (livePlayPauseButton != null) {
        livePlayPauseButton.setOnClickListener(
            v -> {
              if (player == null) return;
              if (player.isPlaying()) player.pause();
              else player.play();
              a.haptic(livePlayPauseButton, HapticFeedbackConstants.CLOCK_TICK);
              updateLivePlayPauseVisual();
            });
      }
      liveMuteButton = playback.findViewById(R.id.live_mute);
      if (liveMuteButton != null) liveMuteButton.setOnClickListener(v -> toggleMute());
      playback.findViewById(R.id.video_speed).setOnClickListener(v -> chooseSpeed());
      muteButton = playback.findViewById(R.id.video_mute);
      if (muteButton != null) muteButton.setOnClickListener(v -> toggleMute());
      loopButton = playback.findViewById(R.id.video_loop);
      if (loopButton != null) loopButton.setOnClickListener(v -> toggleLoop());
      View progressView = playback.findViewById(androidx.media3.ui.R.id.exo_progress);
      if (progressView instanceof TimeBar timeBar) {
        timeBar.addListener(
            new TimeBar.OnScrubListener() {
              @Override
              public void onScrubStart(TimeBar bar, long position) {
                if (player != null) player.setSeekParameters(SeekParameters.CLOSEST_SYNC);
                scrubbingVideo = true;
                a.motionRefreshLock.acquire(videoScrubToken, view);
                updateVideoSurfaceBoost();
              }

              @Override
              public void onScrubMove(TimeBar bar, long position) {
                a.motionRefreshLock.pulse(videoScrubToken, view);
              }

              @Override
              public void onScrubStop(TimeBar bar, long position, boolean canceled) {
                if (player != null) player.setSeekParameters(SeekParameters.EXACT);
                scrubbingVideo = false;
                a.motionRefreshLock.release(videoScrubToken);
                updateVideoSurfaceBoost();
              }
            });
      }
    }
    configurePlaybackMode(motionPlaying);
    playback.setPlayer(player);
    if (animateIn) {
      animatePlayback(true, null);
    } else {
      cancelPlaybackAnim(false);
      if (showChrome) playback.show();
      else playback.hide();
    }
    updateSpeedLabel(player.getPlaybackParameters().speed);
    updateAudioControls();
    updateLivePlayPauseVisual();
  }

  private void configurePlaybackMode(boolean liveMode) {
    if (playback == null) return;
    int liveVis = liveMode ? View.VISIBLE : View.GONE;
    int fullVis = liveMode ? View.GONE : View.VISIBLE;
    if (livePlayPauseButton != null) livePlayPauseButton.setVisibility(liveVis);
    if (liveBadge != null) liveBadge.setVisibility(liveVis);
    if (liveMuteButton != null) liveMuteButton.setVisibility(liveVis);
    if (exoPositionView != null) exoPositionView.setVisibility(fullVis);
    if (exoDurationView != null) exoDurationView.setVisibility(fullVis);
    if (videoButtonsRow != null) videoButtonsRow.setVisibility(fullVis);
    int hPad = a.dp(12);
    playback.setPadding(hPad, liveMode ? dp4 : 0, hPad, liveMode ? dp4 : dp8);
    if (videoTimelineRow != null) {
      ViewGroup.LayoutParams lp = videoTimelineRow.getLayoutParams();
      int targetH = a.dp(liveMode ? 44 : 48);
      if (lp != null && lp.height != targetH) {
        lp.height = targetH;
        videoTimelineRow.setLayoutParams(lp);
      }
    }
  }

  private void updateLivePlayPauseVisual() {
    if (livePlayPauseButton == null || !motionPlaying) return;
    boolean playing = player != null && player.isPlaying();
    livePlayPauseButton.setImageResource(
        playing ? R.drawable.ic_video_pause : R.drawable.ic_video_play);
    String desc = playing ? "Pause live photo" : "Play live photo";
    livePlayPauseButton.setContentDescription(desc);
    livePlayPauseButton.setTooltipText(desc);
  }

  private void toggleMute() {
    videoMuted = !videoMuted;
    if (player != null) {
      player.setVolume(videoMuted ? 0f : 1f);
      player.setAudioAttributes(AudioAttributes.DEFAULT, !videoMuted);
    }
    View hapticAnchor = motionPlaying && liveMuteButton != null ? liveMuteButton : muteButton;
    if (hapticAnchor != null) a.haptic(hapticAnchor, HapticFeedbackConstants.CLOCK_TICK);
    updateAudioControls();
  }

  private void toggleLoop() {
    videoLooping = !videoLooping;
    if (player != null) {
      player.setRepeatMode(videoLooping ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
    }
    a.haptic(loopButton, HapticFeedbackConstants.CLOCK_TICK);
    updateAudioControls();
  }

  private void updateAudioControls() {
    int muteIcon = videoMuted ? R.drawable.ic_volume_off : R.drawable.ic_volume_on;
    String muteDesc = a.getString(videoMuted ? R.string.video_unmute : R.string.video_mute);
    if (muteButton != null) {
      muteButton.setImageResource(muteIcon);
      muteButton.setContentDescription(muteDesc);
      muteButton.setTooltipText(muteDesc);
    }
    if (liveMuteButton != null) {
      liveMuteButton.setImageResource(muteIcon);
      liveMuteButton.setContentDescription(muteDesc);
      liveMuteButton.setTooltipText(muteDesc);
    }
    if (loopButton != null) {
      loopButton.setAlpha(videoLooping ? 1f : .48f);
      String desc = a.getString(videoLooping ? R.string.video_loop_on : R.string.video_loop_off);
      loopButton.setContentDescription(desc);
      loopButton.setTooltipText(desc);
    }
  }

  long videoPositionMs() {
    return player != null && video != null ? Math.max(0L, player.getCurrentPosition()) : -1L;
  }

  boolean videoPlaying() {
    return player != null && video != null && player.getPlayWhenReady();
  }

  void restoreVideoState(long positionMs, boolean playWhenReady) {
    pendingSeekMs = positionMs;
    pendingPlayWhenReady = playWhenReady;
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

  private void trackDialog(android.app.Dialog dialog) {
    dismissActiveDialog();
    activeDialog = dialog;
    setDialogPaused(true);
    dialog.setOnDismissListener(
        d -> {
          if (activeDialog == dialog) activeDialog = null;
          setDialogPaused(false);
        });
  }

  private void dismissActiveDialog() {
    if (activeDialog == null) return;
    android.app.Dialog d = activeDialog;
    activeDialog = null;
    if (d.isShowing()) d.dismiss();
  }

  private void chooseSpeed() {
    ExoPlayer active = player;
    if (active == null || video == null) return;
    String[] labels = new String[VIDEO_SPEEDS.length];
    int selected = -1;
    float currentSpeed = active.getPlaybackParameters().speed;
    for (int i = 0; i < VIDEO_SPEEDS.length; i++) {
      labels[i] = formatSpeed(VIDEO_SPEEDS[i]);
      if (Math.abs(currentSpeed - VIDEO_SPEEDS[i]) < 0.01f) selected = i;
    }
    var dialog =
        new MaterialAlertDialogBuilder(a)
            .setTitle(R.string.video_speed)
            .setSingleChoiceItems(
                labels,
                selected,
                (d, position) -> {
                  if (player == active && video != null)
                    active.setPlaybackSpeed(VIDEO_SPEEDS[position]);
                  d.dismiss();
                })
            .create();
    trackDialog(dialog);
    dialog.show();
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
      left2Item = burstMemberOffset(-2);
      right2Item = burstMemberOffset(2);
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
        left2Item = burstMemberOffset(-2);
        right2Item = burstMemberOffset(2);
        if (stack.members().size() > 1) ensureBurst().show(stack.members(), member);
        else if (burst != null) burst.show(stack.members(), member);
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
    }
    cancelOpenFinishAnim(true);
    if (exit != null) {
      exit.removeAllListeners();
      exit.cancel();
      exit = null;
      a.motionRefreshLock.release(exitAnimToken);
    }
    swipe.stopMotion();
    image.stopMotion();
    if (videoZoom != null) videoZoom.stopMotion();
    cancelBackRestoreAnim();
    stage.animate().cancel();
    detailRequest++;
    detailScheduled = false;
    detailScheduledUrgent = false;
    detailDirty = false;
    main.removeCallbacks(loadDetail);
    main.removeCallbacks(warmNeighborsTask);
    cancelPendingFrame();
    cancelChromeAnim(true);
    cancelActionChromeAnim(true);
    cancelChromeToggleAnim();
    cancelPlaybackAnim(true);
    cancelMotionPillAnim();
    clearLivePagingChrome();
    bar.animate().cancel();
    bottom.animate().cancel();
    int duration = a.settings.duration(160);
    if (duration == 0) {
      onClosed.run();
      return;
    }
    boolean videoSurface =
        video != null
            && video.getVisibility() == View.VISIBLE
            && video.getVideoSurfaceView() instanceof SurfaceView;
    float background = backdrop.getAlpha() / 255f;
    float chrome = bar.getVisibility() == View.VISIBLE ? bar.getAlpha() : 0f;
    updateVideoSurfaceBoost();
    a.motionRefreshLock.acquire(exitAnimToken, view);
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
          a.motionRefreshLock.pulse(exitAnimToken, view);
        });
    exit.addListener(
        new AnimatorListenerAdapter() {
          private boolean canceled;

          @Override
          public void onAnimationCancel(Animator animation) {
            canceled = true;
            a.motionRefreshLock.release(exitAnimToken);
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            exit = null;
            a.motionRefreshLock.release(exitAnimToken);
            if (!canceled) onClosed.run();
          }
        });
    exit.start();
  }

  private Bitmap previewFor(Library.Item item) {
    if (item == null) return null;
    CachedEntry entry = nearby.get(item);
    if (entry != null && entry.bitmap != null && !entry.bitmap.isRecycled()) return entry.bitmap;
    if (!item.video()) {
      Bitmap overview = a.images.cachedOverviewMemory(item);
      if (overview != null && !overview.isRecycled()) return overview;
    }
    Bitmap tile = a.images.cached(item, a.tileEdge());
    if (tile != null
        && !tile.isRecycled()
        && (item.video() || !a.images.isCroppedExtremeTileMemory(item, tile))) {
      return tile;
    }
    if (burst != null) {
      Bitmap strip = burst.previewFor(item);
      if (strip != null
          && !strip.isRecycled()
          && (item.video() || !a.images.isCroppedExtremeTileMemory(item, strip))) {
        return strip;
      }
      Bitmap small = a.images.cached(item, burst.thumbEdge());
      if (small != null
          && !small.isRecycled()
          && (item.video() || !a.images.isCroppedExtremeTileMemory(item, small))) {
        return small;
      }
    }
    return null;
  }

  private Library.Item adjacentItem(int delta) {
    if (delta == 0) return item();
    int step = delta > 0 ? 1 : -1;
    int remaining = Math.abs(delta);
    Library.Stack s = stack;
    int idx = member;
    while (remaining > 0) {
      int nextIdx = idx + step;
      if (nextIdx >= 0 && nextIdx < s.members().size()) {
        idx = nextIdx;
      } else {
        Library.Stack next = a.neighbor(s, step);
        if (next == null || next.members().isEmpty()) return null;
        s = next;
        idx = step > 0 ? 0 : s.members().size() - 1;
      }
      remaining--;
    }
    return s.members().get(idx);
  }

  private Library.Item burstMemberOffset(int delta) {
    if (stack.members().size() <= 1) return null;
    int n = member + delta;
    return n >= 0 && n < stack.members().size() ? stack.members().get(n) : null;
  }

  private Library.Stack adjacentStack(int delta) {
    int n = member + delta;
    if (n >= 0 && n < stack.members().size()) return stack;
    return a.neighbor(stack, delta);
  }

  private void scheduleWarmNeighbors() {
    main.removeCallbacks(warmNeighborsTask);
    if (closed || closing) return;
    main.postDelayed(warmNeighborsTask, 180L);
  }

  private void warmNeighbors() {
    if (closed || closing) return;
    warm(rightItem);
    warm(leftItem);
    probeNeighborMotion(rightItem, adjacentStack(1));
    probeNeighborMotion(leftItem, adjacentStack(-1));
    if (right2Item != null) {
      warm(right2Item);
      probeNeighborMotion(right2Item, stack);
    }
    if (left2Item != null) {
      warm(left2Item);
      probeNeighborMotion(left2Item, stack);
    }
  }

  private boolean isNearbyOrCurrent(Library.Item candidate) {
    return candidate != null
        && (candidate.equals(currentItem)
            || candidate.equals(leftItem)
            || candidate.equals(rightItem)
            || candidate.equals(left2Item)
            || candidate.equals(right2Item));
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

  private int currentDisplayMode(int hdrMode) {
    boolean wide = a.getResources().getConfiguration().isScreenWideColorGamut();
    boolean hdr =
        hdrMode != GallerySettings.HDR_OFF
            && a.getWindowManager().getDefaultDisplay().isHdr()
            && Build.VERSION.SDK_INT >= 34;
    return hdr ? 2 : wide ? 1 : 3;
  }

  private int maxNearbyEntryBytes() {
    return (int) (nearby.maxSize() * 0.50f);
  }

  static boolean canReuseCachedJxl(int frames, int extraChannelCount) {
    return frames <= 1;
  }

  private static boolean canReuseCachedJxl(JSONObject jxlInfo) {
    if (jxlInfo == null) return false;
    JSONArray channels = jxlInfo.optJSONArray("channels");
    return canReuseCachedJxl(jxlInfo.optInt("frames", 1), channels == null ? 0 : channels.length());
  }

  static boolean shouldRequestJxlFastPreview(int cachedMaxEdge, int sourceMaxEdge, int targetEdge) {
    if (sourceMaxEdge <= 0) return false;
    int expectedOutput = Math.min(sourceMaxEdge, Math.max(1, targetEdge));
    int lfEdge = Math.max(1, sourceMaxEdge / 8);
    return cachedMaxEdge == 0
        || (lfEdge > cachedMaxEdge * 1.15f && expectedOutput > cachedMaxEdge * 1.5f);
  }

  private Images.Session obtainJxlSession(Library.Item target, int token, int edge, int display)
      throws Exception {
    Images.Session existing = session;
    if (existing != null && sessionToken == token) return existing;
    synchronized (jxlSessionLock) {
      if (closed || closing || token != generation) return null;
      existing = session;
      if (existing != null && sessionToken == token) return existing;
      Images.Session opened = new Images.Session(a, target, edge, display);
      if (closed || closing || token != generation) {
        opened.close();
        return null;
      }
      session = opened;
      sessionToken = token;
      return opened;
    }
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
    var metrics = a.getResources().getDisplayMetrics();
    int viewportWidth = swipe.getWidth() > 0 ? swipe.getWidth() : metrics.widthPixels;
    int viewportHeight = swipe.getHeight() > 0 ? swipe.getHeight() : metrics.heightPixels;
    int hdrModeSnapshot = a.settings.hdrMode();
    float hdrCapSnapshot = a.settings.hdrHeadroomCap();
    int display = currentDisplayMode(hdrModeSnapshot);
    pendingPreloads.put(
        candidate,
        preloader.submit(
            () -> {
              if (closed || !isNearbyOrCurrent(candidate) || nearby.get(candidate) != null) return;
              try {
                int[] knownDims = a.images.trueDimensions(candidate);
                int edge =
                    Images.viewerEdge(
                        viewportWidth,
                        viewportHeight,
                        knownDims != null ? knownDims[0] : 0,
                        knownDims != null ? knownDims[1] : 0);
                Images.ViewerBitmapEntry vCached = a.images.viewerCacheGet(candidate, hdrModeSnapshot);
                if (vCached != null) {
                  CachedEntry entry =
                      new CachedEntry(
                          vCached.bitmap,
                          true,
                          vCached.sourceWidth,
                          vCached.sourceHeight,
                          vCached.hasGainmap,
                          vCached.jxlInfo);
                  synchronized (nearby) {
                    if (nearby.get(candidate) == null) nearby.put(candidate, entry);
                  }
                  main.post(
                      () -> {
                        if (closed || closing) return;
                        if (candidate.equals(leftItem) || candidate.equals(rightItem)) {
                          swipe.refreshPreview();
                        }
                      });
                  return;
                }
                Bitmap cachedOv = a.images.cachedOverview(candidate);
                int[] ovTrueDims = knownDims != null ? knownDims : a.images.trueDimensions(candidate);
                if (cachedOv != null
                    && !cachedOv.isRecycled()
                    && ovTrueDims != null
                    && Images.isExtremeAspect(ovTrueDims[0], ovTrueDims[1])
                    && !"image/gif".equalsIgnoreCase(candidate.mime())) {
                  boolean hasGainmap = Build.VERSION.SDK_INT >= 34 && cachedOv.hasGainmap();
                  CachedEntry entry =
                      new CachedEntry(
                          cachedOv,
                          !candidate.jxl(),
                          ovTrueDims[0],
                          ovTrueDims[1],
                          hasGainmap,
                          null);
                  synchronized (nearby) {
                    CachedEntry prev = nearby.get(candidate);
                    if (prev == null || (!prev.fullRes && entry.fullRes)) {
                      nearby.put(candidate, entry);
                    }
                  }
                  main.post(
                      () -> {
                        if (closed || closing) return;
                        if (candidate.equals(leftItem) || candidate.equals(rightItem)) {
                          swipe.refreshPreview();
                        }
                      });
                  return;
                }
                Bitmap b = null;
                boolean fullRes = false;
                boolean fromViewerDisk = false;
                int srcW = 0, srcH = 0;
                JSONObject jxlInfo = null;
                if (Images.shouldDiskCacheViewer(candidate)) {
                  int[] vdDims = new int[2];
                  Bitmap vd = a.images.readViewerDiskCache(candidate, hdrModeSnapshot, vdDims);
                  if (vd != null) {
                    b = vd;
                    srcW = vdDims[0];
                    srcH = vdDims[1];
                    fullRes = true;
                    fromViewerDisk = true;
                  }
                }
                if (b == null && candidate.jxl()) {
                  try (Images.Session preview =
                      new Images.Session(a, candidate, edge, display + 16)) {
                    b = preview.render(0);
                    srcW = preview.info.optInt("width");
                    srcH = preview.info.optInt("height");
                    jxlInfo = preview.info;
                    fullRes = canReuseCachedJxl(jxlInfo);
                  }
                } else if (b == null) {
                  int[] dims = new int[2];
                  Drawable decoded = null;
                  boolean usedRawPreview = false;
                  try {
                    decoded =
                        ImageDecoder.decodeDrawable(
                            Images.source(a, candidate),
                            (dec, im, src) -> {
                              dims[0] = im.getSize().getWidth();
                              dims[1] = im.getSize().getHeight();
                              if (Images.isExtremeAspect(dims[0], dims[1])) {
                                dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                              }
                              Images.scaleForViewer(dec, im.getSize(), viewportWidth, viewportHeight);
                            });
                  } catch (IOException | RuntimeException ignored) {
                  }
                  if (decoded instanceof BitmapDrawable bd) {
                    b = bd.getBitmap();
                    srcW = dims[0];
                    srcH = dims[1];
                    fullRes = true;
                  } else if (decoded == null && candidate.cameraRaw()) {
                    b = Images.rawPreview(a, candidate, edge);
                    if (b != null) {
                      srcW = b.getWidth();
                      srcH = b.getHeight();
                      usedRawPreview = true;
                    }
                  }
                  if (b == null
                      && decoded == null
                      && !usedRawPreview
                      && AvifDecoder.isHeifFamily(candidate.mime(), candidate.name())) {
                    b =
                        AvifDecoder.decodeForViewer(
                            a,
                            candidate,
                            viewportWidth,
                            viewportHeight,
                            hdrModeSnapshot == GallerySettings.HDR_OFF,
                            dims);
                    if (b != null) {
                      srcW = dims[0];
                      srcH = dims[1];
                      fullRes = true;
                    }
                  }
                  if (b == null && decoded == null && !usedRawPreview) {
                    try (Images.Session fallback =
                        new Images.Session(a, candidate, edge, display + 16)) {
                      b = fallback.render(0);
                      srcW = fallback.info.optInt("width");
                      srcH = fallback.info.optInt("height");
                      fullRes = canReuseCachedJxl(fallback.info);
                    }
                  }
                  if (b != null) {
                    if (Images.isExtremeAspect(srcW, srcH)) {
                      a.images.cacheOverview(candidate, b, srcW, srcH);
                    }
                  }
                }
                if (!closed && b != null && b.getAllocationByteCount() <= maxNearbyEntryBytes()) {
                  Images.applyHdrCap(b, hdrModeSnapshot, hdrCapSnapshot);
                  boolean hasGainmap = Build.VERSION.SDK_INT >= 34 && b.hasGainmap();
                  b.prepareToDraw();
                  CachedEntry entry = new CachedEntry(b, fullRes, srcW, srcH, hasGainmap, jxlInfo);
                  synchronized (nearby) {
                    CachedEntry prev = nearby.get(candidate);
                    if (prev == null || (!prev.fullRes && fullRes)) {
                      nearby.put(candidate, entry);
                    }
                  }
                  Bitmap readyBitmap = b;
                  main.post(
                      () -> {
                        if (closed || closing) return;
                        if (candidate.equals(item())
                            && drawable == null
                            && !motionPlaying
                            && image.getParent() == stage) {
                          if (activeSpinner != null) {
                            stage.removeView(activeSpinner);
                            activeSpinner = null;
                          }
                          image.display(new BitmapDrawable(a.getResources(), readyBitmap), true);
                        }
                        if (candidate.equals(leftItem) || candidate.equals(rightItem)) {
                          swipe.refreshPreview();
                        }
                      });
                }
              } catch (Exception | OutOfMemoryError ignored) {
              }
            }));
  }

  boolean isOpening() {
    return opening;
  }

  boolean isDismissing() {
    return dismissing || backPreviewing;
  }

  ImageView transitionTile() {
    return transition != null ? transition.tile() : transitionTile;
  }

  TileTransition activeTransition() {
    return transition;
  }

  void beginPassThrough() {
    if (passThroughTouches) return;
    passThroughTouches = true;
    closing = true;
    view.setClickable(false);
    view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    updateVideoSurfaceBoost();
    updatePaused();
  }

  void openFrom(ImageView tile, Runnable finished, Runnable canceled) {
    openFrom(tile, null, 0f, 0f, finished, canceled, null);
  }

  void openFrom(
      ImageView tile,
      RectF catchBounds,
      float catchCorner,
      float catchBackdrop,
      Runnable finished,
      Runnable canceled,
      Runnable onStartClosing) {
    int duration = a.settings.duration(300);
    if (duration == 0 || !tile.isAttachedToWindow() || tile.getWidth() == 0) {
      tile.setVisibility(View.VISIBLE);
      finished.run();
      return;
    }
    transitionTile = tile;
    Bitmap overview = null;
    if (!item().video()) {
      CachedEntry memEntry = nearby.get(item());
      if (memEntry != null && memEntry.bitmap != null && !memEntry.bitmap.isRecycled()) {
        overview = memEntry.bitmap;
      } else {
        Images.ViewerBitmapEntry vCached =
            a.images.viewerCacheGet(item(), a.settings.hdrMode());
        if (vCached != null && vCached.bitmap != null && !vCached.bitmap.isRecycled()) {
          overview = vCached.bitmap;
        } else {
          overview = a.images.cachedOverviewMemory(item());
        }
      }
    }
    Drawable tileDrawable = tile.getDrawable();
    Bitmap bitmap = tileDrawable instanceof BitmapDrawable source ? source.getBitmap() : overview;
    int[] trueDims = item().video() ? null : a.images.trueDimensionsMemory(item());
    boolean croppedSquare =
        !item().video()
            && overview == null
            && bitmap != null
            && a.images.isCroppedExtremeTileMemory(item(), bitmap);
    boolean diskOverviewPending =
        !item().video()
            && overview == null
            && (croppedSquare
                || (bitmap == null
                    && trueDims != null
                    && Images.isExtremeAspect(trueDims[0], trueDims[1])))
            && a.images.hasDiskOverview(item());
    if (!item().video() || pendingVideoPlay) {
      if (image.getParent() != stage) stage.addView(image, -1, -1);
      if (trueDims != null) {
        image.sourceSize(trueDims[0], trueDims[1]);
      }
      if (overview != null) {
        image.display(new BitmapDrawable(a.getResources(), overview), true);
      } else if (!croppedSquare && bitmap != null) {
        image.display(new BitmapDrawable(a.getResources(), bitmap), true);
      }
    } else if (video != null && bitmap != null) {
      showVideoPoster(bitmap);
    }
    TileTransition active =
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
              long tapTime = transition != null ? transition.lastTapUpTime() : 0L;
              float tapX = transition != null ? transition.lastTapX() : 0f;
              float tapY = transition != null ? transition.lastTapY() : 0f;
              transition = null;
              if (arrived) {
                finished.run();
                if (tapTime > 0L) {
                  if (!item().video() && image.getParent() == stage) {
                    image.seedFirstTap(tapTime, tapX, tapY);
                  } else if (videoZoom != null) {
                    videoZoom.seedFirstTap(tapTime, tapX, tapY);
                  }
                }
              } else if (interruptedClose != null) {
                interruptedClose.run();
              } else {
                canceled.run();
              }
            });
    transition = active;
    if (overview != null) {
      active.setTargetBitmap(overview);
    } else if (diskOverviewPending && trueDims != null) {
      active.setTargetAspect(trueDims[0], trueDims[1]);
    } else if (croppedSquare) {
      active.setFadeOutCroppedTile(true);
    }
    active.onStartClosing =
        () -> {
          beginPassThrough();
          if (onStartClosing != null) onStartClosing.run();
        };
    active.onDoubleTapZoom =
        (currentBounds, currentCorner, currentBg, currentChrome, tapX, tapY) -> {
          if (transition != active || closed || closing) return;
          transition = null;
          pendingRestoreTile = tile;
          pendingRestoreDrawable = tileDrawable;
          finishOpening();
          if (!item().video() && image.getParent() == stage && image.getDrawable() != null) {
            image.zoomFromVisualBounds(currentBounds, tapX, tapY);
          } else if (videoZoom != null) {
            videoZoom.triggerDoubleTap(tapX, tapY);
          }
          finishOpenAfterDoubleTap(currentBg, currentChrome, finished);
        };
    if (catchBounds != null && !catchBounds.isEmpty()) {
      active.startFromMidFlight(catchBounds, catchCorner, catchBackdrop);
    } else {
      active.start();
    }
  }

  private void finishOpenAfterDoubleTap(float fromBg, float fromChrome, Runnable finished) {
    cancelOpenFinishAnim(false);
    float targetChrome = showChrome ? 1f : 0f;
    int dur = a.settings.duration(160);
    if (dur == 0) {
      backdrop.setAlpha(255);
      transitionChrome(targetChrome);
      restorePendingTile();
      finished.run();
      return;
    }
    a.motionRefreshLock.acquire(openFinishToken, view);
    ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
    anim.setDuration(dur);
    anim.setInterpolator(Motion.EMPHASIZED_DECELERATE);
    anim.addUpdateListener(
        v -> {
          float f = (float) v.getAnimatedValue();
          backdrop.setAlpha(Math.round(255f * (fromBg + (1f - fromBg) * f)));
          transitionChrome(fromChrome + (targetChrome - fromChrome) * f);
          a.motionRefreshLock.pulse(openFinishToken, view);
        });
    anim.addListener(
        new AnimatorListenerAdapter() {
          private boolean canceled;

          @Override
          public void onAnimationCancel(Animator animation) {
            canceled = true;
            a.motionRefreshLock.release(openFinishToken);
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            if (openFinishAnim != anim) return;
            openFinishAnim = null;
            a.motionRefreshLock.release(openFinishToken);
            restorePendingTile();
            if (!canceled && !closed && !closing) finished.run();
          }
        });
    openFinishAnim = anim;
    anim.start();
  }

  private void restorePendingTile() {
    if (pendingRestoreTile != null) {
      if (pendingRestoreTile.getDrawable() == pendingRestoreDrawable) {
        pendingRestoreTile.setVisibility(View.VISIBLE);
      }
      pendingRestoreTile = null;
      pendingRestoreDrawable = null;
    }
  }

  private void cancelOpenFinishAnim(boolean restoreTile) {
    if (openFinishAnim != null) {
      ValueAnimator anim = openFinishAnim;
      openFinishAnim = null;
      anim.removeAllListeners();
      anim.cancel();
    }
    a.motionRefreshLock.release(openFinishToken);
    if (restoreTile) restorePendingTile();
    else {
      pendingRestoreTile = null;
      pendingRestoreDrawable = null;
    }
  }

  void closeTo(ImageView tile, float velocityX, float velocityY, Runnable finished) {
    if (closeStarted) return;
    closeStarted = true;
    closing = true;
    transitionTile = tile;
    beginPassThrough();
    if (transition != null) {
      interruptedClose = finished;
      transition.returnToTile();
      return;
    }
    cancelOpenFinishAnim(true);
    boolean zoomed = videoZoom != null ? videoZoom.isZoomed() : image.isZoomed();
    int duration = a.settings.duration(zoomed ? 310 : 265);
    if (duration == 0) {
      finished.run();
      return;
    }
    swipe.stopMotion();
    image.stopMotion();
    if (videoZoom != null) videoZoom.stopMotion();
    cancelBackRestoreAnim();
    stage.animate().cancel();
    if (exit != null) {
      exit.removeAllListeners();
      exit.cancel();
      exit = null;
      a.motionRefreshLock.release(exitAnimToken);
    }
    detailRequest++;
    detailScheduled = false;
    detailScheduledUrgent = false;
    detailDirty = false;
    main.removeCallbacks(loadDetail);
    main.removeCallbacks(warmNeighborsTask);
    cancelChromeAnim(true);
    cancelActionChromeAnim(true);
    cancelChromeToggleAnim();
    cancelPlaybackAnim(true);
    cancelMotionPillAnim();
    clearLivePagingChrome();
    bar.animate().cancel();
    bottom.animate().cancel();
    float background = backdrop.getAlpha() / 255f;
    float chrome = bar.getVisibility() == View.VISIBLE ? bar.getAlpha() : 0f;
    if (video != null && video.getVideoSurfaceView() instanceof SurfaceView surface) {
      closeVideo(surface, tile, duration, background, chrome, velocityX, velocityY, finished);
    } else if (image.getParent() == stage) {
      if (image.getDrawable() == null) {
        Bitmap fallback = previewFor(item());
        if (fallback == null
            && tile != null
            && tile.getDrawable() instanceof BitmapDrawable tb
            && tb.getBitmap() != null
            && !tb.getBitmap().isRecycled()) {
          fallback = tb.getBitmap();
        }
        if (fallback != null) {
          image.display(new BitmapDrawable(a.getResources(), fallback), true);
        }
      }
      if (image.getDrawable() != null) {
        RectF bounds = new RectF();
        image.imageBounds(bounds);
        boolean matchesTileCover = item().uri().equals(stack.cover().uri());
        Bitmap fastBitmap =
            matchesTileCover
                    && !image.isZoomed()
                    && !image.hasDetail()
                    && !image.hasFadingPreview()
                    && image.viewRotation() == 0
                    && image.getDrawable() instanceof BitmapDrawable bd
                    && bd.getBitmap() != null
                    && !bd.getBitmap().isRecycled()
                ? bd.getBitmap()
                : null;
        Bitmap tileThumb =
            tile != null
                    && tile.getDrawable() instanceof BitmapDrawable tb
                    && tb.getBitmap() != null
                    && !tb.getBitmap().isRecycled()
                ? tb.getBitmap()
                : null;
        boolean crossFadeCroppedClose =
            fastBitmap != null
                && tileThumb != null
                && a.images.isCroppedExtremeTileMemory(item(), tileThumb);
        closeMedia(
            tile,
            image,
            bounds,
            crossFadeCroppedClose ? tileThumb : (fastBitmap != null ? fastBitmap : tileThumb),
            crossFadeCroppedClose ? fastBitmap : null,
            fastBitmap != null,
            duration,
            background,
            chrome,
            velocityX,
            velocityY,
            finished);
      } else {
        fadeOut(background, chrome, velocityX, velocityY, finished);
      }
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
    Runnable fallback =
        () -> {
          if (!closed) fadeOut(background, chrome, velocityX, velocityY, finished);
        };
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
    Format format = player != null ? player.getVideoFormat() : null;
    boolean hdr =
        !a.settings.hdrDisabled() && format != null && ColorInfo.isTransferHdr(format.colorInfo);
    Runnable timeoutFallback = null;
    try {
      Bitmap frame =
          Bitmap.createBitmap(
              width,
              height,
              hdr ? Bitmap.Config.RGBA_F16 : Bitmap.Config.ARGB_8888,
              false,
              ColorSpace.get(hdr ? ColorSpace.Named.EXTENDED_SRGB : ColorSpace.Named.SRGB));
      // Keep the playback surface visible until its replacement is ready to draw, holding
      // MotionLock across the async PixelCopy window so OriginOS does not step down before
      // TileTransition or fadeOut begins.
      closingVideoPixelCopy = true;
      a.motionRefreshLock.acquire(videoCloseToken, view);
      if (background < .999f || velocityX != 0f || velocityY != 0f) {
        a.motionRefreshLock.startFling(videoCloseToken, view);
      }
      updateVideoSurfaceBoost();
      Runnable postedFallback =
          () -> {
            try {
              fallback.run();
            } finally {
              closingVideoPixelCopy = false;
              a.motionRefreshLock.release(videoCloseToken);
            }
          };
      timeoutFallback = postedFallback;
      main.postDelayed(postedFallback, VIDEO_FRAME_TIMEOUT_MS);
      PixelCopy.request(
          surface,
          frame,
          result -> {
            if (closed || !main.hasCallbacks(postedFallback)) {
              frame.recycle();
              closingVideoPixelCopy = false;
              a.motionRefreshLock.release(videoCloseToken);
              return;
            }
            main.removeCallbacks(postedFallback);
            try {
              if (result != PixelCopy.SUCCESS) {
                frame.recycle();
                fallback.run();
                return;
              }
              ImageView still = new ImageView(a);
              Matrix transform = new Matrix();
              transform.setRectToRect(
                  new RectF(0, 0, width, height), bounds, Matrix.ScaleToFit.FILL);
              still.setScaleType(ImageView.ScaleType.MATRIX);
              still.setImageBitmap(frame);
              still.setImageMatrix(transform);
              still.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
              stage.addView(still, -1, -1);
              closeVideoFrame(
                  tile, still, bounds, duration, background, chrome, velocityX, velocityY, finished);
            } finally {
              closingVideoPixelCopy = false;
              a.motionRefreshLock.release(videoCloseToken);
            }
          },
          main);
    } catch (IllegalArgumentException | OutOfMemoryError ignored) {
      if (timeoutFallback != null) main.removeCallbacks(timeoutFallback);
      try {
        fallback.run();
      } finally {
        closingVideoPixelCopy = false;
        a.motionRefreshLock.release(videoCloseToken);
      }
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
        null,
        false,
        duration,
        background,
        chrome,
        velocityX,
        velocityY,
        finished);
  }

  float prepareExitFromPaging() {
    if (closing || closed) return 0f;
    return swipe.prepareExitFromPaging();
  }

  private void closeMedia(
      ImageView tile,
      View media,
      RectF bounds,
      Bitmap thumbnail,
      Bitmap targetBitmap,
      boolean bitmapOnly,
      int duration,
      float background,
      float chrome,
      float velocityX,
      float velocityY,
      Runnable finished) {
    if (tile != null
        && tile.isAttachedToWindow()
        && tile.getLocalVisibleRect(new Rect())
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
      if (targetBitmap != null) transition.setTargetBitmap(targetBitmap);
      if (bitmapOnly) {
        transition.startFromBitmap(media, bounds, background, chrome, velocityX, velocityY);
      } else {
        transition.startFrom(media, bounds, background, chrome, velocityX, velocityY);
      }
    } else {
      fadeOut(background, chrome, velocityX, velocityY, finished);
    }
  }

  private void fadeOut(
      float background, float chrome, float velocityX, float velocityY, Runnable finished) {
    if (closed) return;
    int duration = a.settings.duration(230);
    if (duration == 0) {
      finished.run();
      return;
    }
    boolean videoSurface =
        video != null
            && video.getVisibility() == View.VISIBLE
            && video.getVideoSurfaceView() instanceof SurfaceView;
    boolean fromDismiss = swipe.dismissFraction() > 0f;
    boolean postTouch = fromDismiss || background < .999f || velocityX != 0f || velocityY != 0f;
    float travelX = fromDismiss ? Math.max(-dp46, Math.min(dp46, velocityX * .020f)) : 0f;
    float travelY = fromDismiss ? dp54 + Math.min(dp46, Math.max(0f, velocityY) * .024f) : dp18;
    float dragX = stage.getTranslationX(), dragY = stage.getTranslationY();
    updateVideoSurfaceBoost();
    a.motionRefreshLock.acquire(exitAnimToken, view);
    if (postTouch) a.motionRefreshLock.startFling(exitAnimToken, view);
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
          a.motionRefreshLock.pulse(exitAnimToken, view);
        });
    exit.addListener(
        new AnimatorListenerAdapter() {
          private boolean canceled;

          @Override
          public void onAnimationCancel(Animator animation) {
            canceled = true;
            a.motionRefreshLock.release(exitAnimToken);
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            exit = null;
            a.motionRefreshLock.release(exitAnimToken);
            if (!canceled) finished.run();
          }
        });
    exit.start();
  }

  static float[] computeLookaheadViewport(
      float visLeft,
      float visTop,
      float visRight,
      float visBottom,
      float scrollDirX,
      float scrollDirY,
      int sw,
      int sh) {
    float vw = Math.max(1e-4f, visRight - visLeft);
    float vh = Math.max(1e-4f, visBottom - visTop);
    boolean extremeTall = sh > 0 && sw > 0 && sh >= sw * 3;
    boolean extremeWide = sw > 0 && sh > 0 && sw >= sh * 3;
    float l = visLeft, t = visTop, r = visRight, b = visBottom;
    if (Math.abs(scrollDirY) > 1e-4f) {
      float aheadY = extremeTall ? vh * 3.5f : vh;
      if (scrollDirY > 0f) b = Math.min(1f, visBottom + aheadY);
      else t = Math.max(0f, visTop - aheadY);
    } else if (extremeTall) {
      t = Math.max(0f, visTop - vh * 0.45f);
      b = Math.min(1f, visBottom + vh * 0.45f);
    }
    if (Math.abs(scrollDirX) > 1e-4f) {
      float aheadX = extremeWide ? vw * 3.5f : vw;
      if (scrollDirX > 0f) r = Math.min(1f, visRight + aheadX);
      else l = Math.max(0f, visLeft - aheadX);
    } else if (extremeWide) {
      l = Math.max(0f, visLeft - vw * 0.45f);
      r = Math.min(1f, visRight + vw * 0.45f);
    }
    return new float[] {l, t, r, b};
  }

  private static RectF computeLookaheadRect(
      RectF vis, float scrollDirX, float scrollDirY, int sw, int sh) {
    float[] r =
        computeLookaheadViewport(
            vis.left, vis.top, vis.right, vis.bottom, scrollDirX, scrollDirY, sw, sh);
    return new RectF(r[0], r[1], r[2], r[3]);
  }

  private void scheduleDetailLoad() {
    if (closed || closing || !image.isZoomed() || image.isZoomingOutToBase()) return;
    if (detailInFlight) return;
    boolean urgent = detailUrgent || image.isZoomingIn();
    if (detailScheduled) {
      if (urgent && !detailScheduledUrgent) {
        main.removeCallbacks(loadDetail);
        detailScheduled = false;
        detailScheduledUrgent = false;
      } else {
        return;
      }
    }
    if (urgent) {
      detailScheduled = true;
      detailScheduledUrgent = true;
      main.post(loadDetail);
      return;
    }
    if (!image.isPinching()) {
      detailScheduled = true;
      detailScheduledUrgent = false;
      main.post(loadDetail);
      return;
    }
    long elapsed = SystemClock.uptimeMillis() - lastDetailDispatchMs;
    long delay = lastDetailDispatchMs == 0L || elapsed >= DETAIL_THROTTLE_PINCH_MS
        ? 16L
        : Math.max(16L, DETAIL_THROTTLE_PINCH_MS - elapsed);
    detailScheduled = true;
    detailScheduledUrgent = false;
    main.postDelayed(loadDetail, delay);
  }

  static int detailSampleSize(int regionW, int regionH, float scale, int maxEdge) {
    int safeEdge = Math.max(1, maxEdge);
    float safeScale = Math.max(1e-4f, Math.min(1f, scale));
    int sample = Math.max(1, Integer.highestOneBit(Math.max(1, (int) (1f / safeScale))));
    while (((regionW + sample - 1) / sample > safeEdge
            || (regionH + sample - 1) / sample > safeEdge)
        && sample < 1024) {
      sample <<= 1;
    }
    return sample;
  }

  static int[] computeDetailRegionBounds(
      float visLeft,
      float visTop,
      float visRight,
      float visBottom,
      int sw,
      int sh,
      float scale,
      float scrollDirX,
      float scrollDirY) {
    return computeDetailRegionBounds(
        visLeft, visTop, visRight, visBottom, sw, sh, scale, scrollDirX, scrollDirY, false);
  }

  static int[] computeDetailRegionBounds(
      float visLeft,
      float visTop,
      float visRight,
      float visBottom,
      int sw,
      int sh,
      float scale,
      float scrollDirX,
      float scrollDirY,
      boolean interactivePinch) {
    if (sw <= 0 || sh <= 0) return new int[] {0, 0, 0, 0};
    int visL = Math.max(0, (int) Math.floor(visLeft * sw));
    int visT = Math.max(0, (int) Math.floor(visTop * sh));
    int visR = Math.min(sw, (int) Math.ceil(visRight * sw));
    int visB = Math.min(sh, (int) Math.ceil(visBottom * sh));
    if (visR <= visL || visB <= visT) return new int[] {0, 0, 0, 0};
    int visW = visR - visL;
    int visH = visB - visT;
    int sample = detailSampleSize(visW, visH, scale, MAX_DETAIL_EDGE);
    long maxSrcEdge = (long) MAX_DETAIL_EDGE * sample;

    boolean extremeTall = sh >= sw * 3;
    boolean extremeWide = sw >= sh * 3;
    long pixelCap =
        interactivePinch
            ? MAX_DETAIL_PIXELS_PINCH
            : (extremeTall || extremeWide) ? MAX_DETAIL_PIXELS : MAX_DETAIL_PIXELS_NORMAL;
    long maxSrcPixels = pixelCap * sample * sample;
    float extraFracX = interactivePinch ? 0.10f : (extremeWide ? 0.85f : 0.22f);
    float extraFracY = interactivePinch ? 0.10f : (extremeTall ? 0.85f : 0.22f);

    int targetW = (int) Math.min(sw, Math.min(maxSrcEdge, Math.round(visW * (1f + extraFracX))));
    int targetH = (int) Math.min(sh, Math.min(maxSrcEdge, Math.round(visH * (1f + extraFracY))));
    targetW = Math.max(visW, targetW);
    targetH = Math.max(visH, targetH);

    // Enforce pixel budget by trimming added margin (never shrinking below the visible area).
    if ((long) targetW * targetH > maxSrcPixels) {
      if (extremeTall && targetW == visW) {
        targetH = Math.max(visH, (int) Math.min(targetH, maxSrcPixels / Math.max(1, targetW)));
      } else if (extremeWide && targetH == visH) {
        targetW = Math.max(visW, (int) Math.min(targetW, maxSrcPixels / Math.max(1, targetH)));
      } else {
        double k = Math.sqrt((double) maxSrcPixels / ((double) targetW * targetH));
        targetW = Math.max(visW, (int) Math.floor(targetW * k));
        targetH = Math.max(visH, (int) Math.floor(targetH * k));
      }
    }

    int addW = Math.max(0, targetW - visW);
    int addH = Math.max(0, targetH - visH);
    float leadFrac = (extremeTall || extremeWide) ? 0.84f : 0.72f;
    float trailFrac = 1f - leadFrac;
    float biasRight = Math.abs(scrollDirX) > 1e-4f ? (scrollDirX > 0f ? leadFrac : trailFrac) : 0.5f;
    float biasDown = Math.abs(scrollDirY) > 1e-4f ? (scrollDirY > 0f ? leadFrac : trailFrac) : 0.5f;
    int padR = Math.round(addW * biasRight);
    int padL = addW - padR;
    int padB = Math.round(addH * biasDown);
    int padT = addH - padB;

    int l = Math.max(0, visL - padL);
    int r = Math.min(sw, visR + padR);
    int remW = targetW - (r - l);
    if (remW > 0) {
      if (l == 0) r = Math.min(sw, r + remW);
      else if (r == sw) l = Math.max(0, l - remW);
    }

    int t = Math.max(0, visT - padT);
    int b = Math.min(sh, visB + padB);
    int remH = targetH - (b - t);
    if (remH > 0) {
      if (t == 0) b = Math.min(sh, b + remH);
      else if (b == sh) t = Math.max(0, t - remH);
    }
    return new int[] {l, t, r, b};
  }

  static Rect computeDetailRegion(
      RectF visibleNormalized,
      int sw,
      int sh,
      float scale,
      float scrollDirX,
      float scrollDirY,
      boolean interactivePinch) {
    if (visibleNormalized == null) return new Rect();
    int[] r =
        computeDetailRegionBounds(
            visibleNormalized.left,
            visibleNormalized.top,
            visibleNormalized.right,
            visibleNormalized.bottom,
            sw,
            sh,
            scale,
            scrollDirX,
            scrollDirY,
            interactivePinch);
    return new Rect(r[0], r[1], r[2], r[3]);
  }

  static boolean isExifTransposed(int orientation) {
    return orientation == ExifInterface.ORIENTATION_TRANSPOSE
        || orientation == ExifInterface.ORIENTATION_ROTATE_90
        || orientation == ExifInterface.ORIENTATION_TRANSVERSE
        || orientation == ExifInterface.ORIENTATION_ROTATE_270;
  }

  static int[] mapOrientedBoundsToRaw(
      int left, int top, int right, int bottom, int sw, int sh, int orientation) {
    int l = Math.max(0, Math.min(sw, left));
    int t = Math.max(0, Math.min(sh, top));
    int r = Math.max(l, Math.min(sw, right));
    int b = Math.max(t, Math.min(sh, bottom));
    return switch (orientation) {
      case ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> new int[] {sw - r, t, sw - l, b};
      case ExifInterface.ORIENTATION_ROTATE_180 -> new int[] {sw - r, sh - b, sw - l, sh - t};
      case ExifInterface.ORIENTATION_FLIP_VERTICAL -> new int[] {l, sh - b, r, sh - t};
      case ExifInterface.ORIENTATION_TRANSPOSE -> new int[] {t, l, b, r};
      case ExifInterface.ORIENTATION_ROTATE_90 -> new int[] {t, sw - r, b, sw - l};
      case ExifInterface.ORIENTATION_TRANSVERSE -> new int[] {sh - b, sw - r, sh - t, sw - l};
      case ExifInterface.ORIENTATION_ROTATE_270 -> new int[] {sh - b, l, sh - t, r};
      default -> new int[] {l, t, r, b};
    };
  }

  static Rect mapOrientedRectToRaw(Rect area, int sw, int sh, int orientation) {
    int[] r = mapOrientedBoundsToRaw(area.left, area.top, area.right, area.bottom, sw, sh, orientation);
    return new Rect(r[0], r[1], r[2], r[3]);
  }

  private static Bitmap applyExifOrientation(Bitmap raw, int orientation) {
    if (raw == null
        || orientation == ExifInterface.ORIENTATION_NORMAL
        || orientation == ExifInterface.ORIENTATION_UNDEFINED) {
      return raw;
    }
    Matrix m = new Matrix();
    switch (orientation) {
      case ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f);
      case ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f);
      case ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f);
      case ExifInterface.ORIENTATION_TRANSPOSE -> {
        m.setRotate(90f);
        m.postScale(-1f, 1f);
      }
      case ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f);
      case ExifInterface.ORIENTATION_TRANSVERSE -> {
        m.setRotate(270f);
        m.postScale(-1f, 1f);
      }
      case ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(270f);
      default -> {
        return raw;
      }
    }
    Bitmap oriented = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, false);
    if (oriented != raw) raw.recycle();
    return oriented;
  }

  private boolean resolveDetailViewport(RectF outVis, float[] outScale) {
    if (image.isZoomingIn() && image.targetDetailViewport(outVis, outScale)) {
      outScale[0] = Math.min(1f, outScale[0]);
      return true;
    }
    RectF vis = image.viewport();
    if (vis == null || vis.isEmpty()) {
      outVis.setEmpty();
      outScale[0] = 0f;
      return false;
    }
    outVis.set(vis);
    outScale[0] = Math.min(1f, image.sourceScale());
    return false;
  }

  static int[] pickAlignedStripBounds(
      float visTop,
      float visBottom,
      int sw,
      int sh,
      int stripHeight,
      java.util.function.IntPredicate isStripCovered) {
    if (visBottom <= visTop || sw <= 0 || sh <= 0 || stripHeight <= 0) return null;
    int s0 = Math.max(0, (int) Math.floor(visTop * sh) / stripHeight);
    int s1 =
        Math.min((sh - 1) / stripHeight, Math.max(0, (int) Math.ceil(visBottom * sh) - 1) / stripHeight);
    for (int s = s0; s <= s1; s++) {
      int top = s * stripHeight;
      int bottom = Math.min(sh, top + stripHeight);
      if (bottom <= top) continue;
      if (isStripCovered == null || !isStripCovered.test(s)) {
        return new int[] {0, top, sw, bottom};
      }
    }
    return null;
  }

  static Rect pickAlignedStripRegion(
      RectF vis, int sw, int sh, int stripHeight, java.util.function.Predicate<RectF> isCovered) {
    if (vis == null || vis.isEmpty()) return null;
    int[] b =
        pickAlignedStripBounds(
            vis.top,
            vis.bottom,
            sw,
            sh,
            stripHeight,
            s -> {
              if (isCovered == null) return false;
              int top = s * stripHeight;
              int bottom = Math.min(sh, top + stripHeight);
              return isCovered.test(new RectF(0f, top / (float) sh, 1f, bottom / (float) sh));
            });
    return b == null ? null : new Rect(b[0], b[1], b[2], b[3]);
  }

  private void loadDetail() {
    detailScheduled = false;
    detailScheduledUrgent = false;
    if (closed || closing || detailInFlight || !image.isZoomed() || image.isZoomingOutToBase()) {
      return;
    }
    RectF normalized = image.viewport();
    if (normalized == null || drawable == null || drawable instanceof Animatable || motionPlaying) {
      detailDirty = false;
      return;
    }
    var selected = item();
    var active = session;
    if (selected.jxl()) {
      if (active != null && active.channel >= 0) {
        detailDirty = false;
        return;
      }
      if (info != null && (info.optInt("frames", 1) != 1 || !info.isNull("gainmap"))) {
        detailDirty = false;
        return;
      }
    } else if (active != null) {
      detailDirty = false;
      return;
    }
    int sw = sourceWidth, sh = sourceHeight;
    if (sw <= 0 || sh <= 0) {
      detailDirty = false;
      return;
    }
    boolean forTargetZoom = false;
    boolean pinching = image.isPinching();
    float scale = Math.min(1f, image.sourceScale());
    if (image.isZoomingIn()) {
      RectF targetVis = new RectF();
      float[] targetScaleArr = new float[1];
      if (image.targetDetailViewport(targetVis, targetScaleArr)) {
        normalized = targetVis;
        scale = Math.min(1f, targetScaleArr[0]);
        forTargetZoom = true;
      }
    }
    if (scale <= (float) drawable.getIntrinsicWidth() / sw * 1.04f) {
      detailDirty = false;
      return;
    }
    boolean visibleFirst = !image.detailCovers(normalized, scale);
    if (forTargetZoom && !visibleFirst) {
      detailDirty = false;
      return;
    }
    if (!visibleFirst) {
      // Visible screen is already sharp — proactively fetch up to 4 uncovered strips ahead.
      float vw = Math.max(1e-4f, normalized.width());
      float vh = Math.max(1e-4f, normalized.height());
      RectF probe = null;
      if (sh >= sw * 3) {
        float dirY = Math.abs(viewportScrollDirY) > 1e-4f ? Math.signum(viewportScrollDirY) : 1f;
        for (float step :
            new float[] {0.85f * dirY, 1.70f * dirY, 2.55f * dirY, 3.40f * dirY, -0.85f * dirY}) {
          float nt = Math.max(0f, Math.min(1f - vh, normalized.top + step * vh));
          RectF cand = new RectF(normalized.left, nt, normalized.right, nt + vh);
          if (!cand.equals(normalized) && !image.detailCovers(cand, scale)) {
            probe = cand;
            break;
          }
        }
      } else if (sw >= sh * 3) {
        float dirX = Math.abs(viewportScrollDirX) > 1e-4f ? Math.signum(viewportScrollDirX) : 1f;
        for (float step :
            new float[] {0.85f * dirX, 1.70f * dirX, 2.55f * dirX, 3.40f * dirX, -0.85f * dirX}) {
          float nl = Math.max(0f, Math.min(1f - vw, normalized.left + step * vw));
          RectF cand = new RectF(nl, normalized.top, nl + vw, normalized.bottom);
          if (!cand.equals(normalized) && !image.detailCovers(cand, scale)) {
            probe = cand;
            break;
          }
        }
      }
      if (probe == null) {
        detailDirty = false;
        return;
      }
      normalized = probe;
    }
    boolean tightMargin = (selected.jxl() && visibleFirst) || (pinching && !forTargetZoom);
    if (visibleFirst && !forTargetZoom && !tightMargin && image.isFlinging()) {
      RectF leadVis = new RectF();
      if (image.flingLeadViewport(0.10f, leadVis)) {
        normalized = leadVis;
      }
    }
    boolean allowJxlStrips =
        selected.jxl()
            && Images.shouldUseJxlStripCache(true, sw, sh)
            && (active == null || active.channel < 0)
            && (info == null
                || (info.optInt("frames", 1) == 1
                    && info.isNull("gainmap")
                    && !info.optString("space").startsWith("BT2020")));
    boolean isPngStrip =
        !selected.jxl() && Images.shouldUsePngStripCache(selected.mime(), selected.name(), sw, sh);
    boolean allowAndroidStrips =
        !selected.jxl()
            && !currentHasGainmap
            && Images.shouldUseDetailStripCache(selected, sw, sh);
    boolean useAlignedSingleStrip =
        sh >= sw * 3
            && normalized.left <= 0.02f
            && normalized.right >= 0.98f
            && (!selected.jxl()
                ? (isPngStrip || (allowAndroidStrips && a.images.hasDetailStrips(selected)))
                : (allowJxlStrips && a.images.hasDetailStrips(selected)));
    Rect alignedStrip = null;
    if (useAlignedSingleStrip) {
      int probeSample =
          detailSampleSize(sw, Math.min(sh, Images.DETAIL_STRIP_HEIGHT), scale, MAX_DETAIL_EDGE);
      if (probeSample == 1) {
        final float coverScale = scale;
        alignedStrip =
            pickAlignedStripRegion(
                normalized,
                sw,
                sh,
                Images.DETAIL_STRIP_HEIGHT,
                r -> image.detailCovers(r, coverScale));
      }
    }
    Rect area =
        alignedStrip != null
            ? alignedStrip
            : computeDetailRegion(
                normalized,
                sw,
                sh,
                scale,
                viewportScrollDirX,
                viewportScrollDirY,
                tightMargin);
    if (area.isEmpty()) {
      detailDirty = false;
      return;
    }
    final float reqScale = scale;
    final boolean finalForTargetZoom = forTargetZoom;
    int desiredSample =
        Math.max(1, Integer.highestOneBit(Math.max(1, (int) (1f / Math.max(1e-4f, reqScale)))));
    int sample = detailSampleSize(area.width(), area.height(), reqScale, MAX_DETAIL_EDGE);
    boolean capped = sample > desiredSample;
    int w = Math.max(1, Math.min(MAX_DETAIL_EDGE, Math.round(area.width() * reqScale)));
    int h = Math.max(1, Math.min(MAX_DETAIL_EDGE, Math.round(area.height() * reqScale)));
    int task = detailRequest, token = generation;
    boolean allowRegionDecoder = !selected.jxl() && active == null;
    Bitmap baseBitmap =
        !selected.jxl() && currentHasGainmap && drawable instanceof BitmapDrawable bd
            ? bd.getBitmap()
            : null;
    boolean jxlOpaque =
        selected.jxl()
            && (info == null
                || info.optJSONArray("channels") == null
                || info.optJSONArray("channels").length() == 0);
    int lazyDisplay = currentDisplayMode(a.settings.hdrMode());
    var metrics = a.getResources().getDisplayMetrics();
    int lazyEdge =
        Math.min(
            4096,
            Math.round(
                1.35f
                    * Math.max(
                        swipe.getWidth() > 0 ? swipe.getWidth() : metrics.widthPixels,
                        swipe.getHeight() > 0 ? swipe.getHeight() : metrics.heightPixels)));
    if (closed || detailExecutor.isShutdown()) return;
    detailInFlight = true;
    detailDirty = false;
    lastDetailDispatchMs = SystemClock.uptimeMillis();
    boolean perfLog = android.util.Log.isLoggable("RosperPerf", android.util.Log.DEBUG);
    long detailStartMs = perfLog ? SystemClock.elapsedRealtime() : 0L;
    detailExecutor.execute(
        () -> {
          Bitmap readyDetail = null;
          boolean opaque = true;
          RectF drawn = null;
          String perfVia = "none";
          try {
            if (!closed && task == detailRequest && token == generation) {
              Bitmap b = null;
              if (selected.jxl()) {
                if (allowJxlStrips) {
                  // Consume strips as soon as the builder has written the needed files, even
                  // before meta.txt marks the whole cache complete.
                  if (a.images.detailStripsAvailable(selected)) {
                    b =
                        a.images.decodeDetailStripRegion(
                            selected,
                            area,
                            sample,
                            sw,
                            sh,
                            false,
                            () -> closed || task != detailRequest || token != generation);
                    if (b != null) perfVia = "strips";
                  }
                  if (b == null) {
                    a.images.warmDetailStrips(selected, sw, sh, session);
                  }
                }
                if (b == null && !closed && task == detailRequest && token == generation) {
                  Images.Session jxlSession = obtainJxlSession(selected, token, lazyEdge, lazyDisplay);
                  if (jxlSession != null && !closed && task == detailRequest && token == generation) {
                    b = jxlSession.detail(area, w, h);
                    if (b != null) perfVia = "jxl";
                  }
                }
              } else {
                if (allowRegionDecoder) {
                  if (allowAndroidStrips) {
                    if (!isPngStrip && !a.images.hasDetailStrips(selected)) {
                      a.images.warmDetailStrips(selected, sw, sh);
                    } else {
                      b =
                          a.images.decodeDetailStripRegion(
                              selected,
                              area,
                              sample,
                              sw,
                              sh,
                              isPngStrip,
                              () -> closed || task != detailRequest || token != generation);
                      if (b != null) perfVia = "strips";
                    }
                  }
                  if (b == null && !closed && task == detailRequest && token == generation) {
                    b =
                        decodeRegionFast(
                            selected,
                            area,
                            sample,
                            sw,
                            sh,
                            () -> closed || task != detailRequest || token != generation);
                    if (b != null) perfVia = "region";
                  }
                }
                if (b == null) {
                  perfVia = "decoder";
                  float fallbackScale =
                      Math.min(
                          reqScale,
                          Math.min(
                              (float) MAX_DETAIL_EDGE / Math.max(1, area.width()),
                              (float) MAX_DETAIL_EDGE / Math.max(1, area.height())));
                  int tw = Math.max(1, Math.round(sw * fallbackScale));
                  int th = Math.max(1, Math.round(sh * fallbackScale));
                  int fw = Math.max(1, Math.round(area.width() * fallbackScale));
                  int fh = Math.max(1, Math.round(area.height() * fallbackScale));
                  try {
                    b =
                        ImageDecoder.decodeBitmap(
                            Images.source(a, selected),
                            (dec, im, src) -> {
                              dec.setTargetSize(tw, th);
                              int left = Math.min(tw - 1, Math.round(area.left * fallbackScale));
                              int top = Math.min(th - 1, Math.round(area.top * fallbackScale));
                              dec.setCrop(
                                  new Rect(
                                      left, top, Math.min(tw, left + fw), Math.min(th, top + fh)));
                            });
                  } catch (IOException | RuntimeException ignored) {
                    if (AvifDecoder.isHeifFamily(selected.mime(), selected.name())) {
                      int[] fullDims = new int[2];
                      Bitmap full =
                          AvifDecoder.decodeFullSoftware(a, selected, MAX_DETAIL_EDGE, fullDims);
                      if (full != null && fullDims[0] > 0 && fullDims[1] > 0) {
                        int fullW = full.getWidth(), fullH = full.getHeight();
                        int cl = Math.max(0, Math.min(fullW - 1, Math.round(area.left * (fullW / (float) sw))));
                        int ct = Math.max(0, Math.min(fullH - 1, Math.round(area.top * (fullH / (float) sh))));
                        int cr = Math.max(cl + 1, Math.min(fullW, Math.round(area.right * (fullW / (float) sw))));
                        int cb = Math.max(ct + 1, Math.min(fullH, Math.round(area.bottom * (fullH / (float) sh))));
                        if (cl == 0 && ct == 0 && cr == fullW && cb == fullH) {
                          b = full;
                        } else {
                          b = Bitmap.createBitmap(full, cl, ct, cr - cl, cb - ct);
                          if (b != full) full.recycle();
                        }
                        perfVia = "avif";
                      }
                    }
                    if (b == null) {
                      perfVia = "rust";
                      try (Images.Session s =
                          new Images.Session(a, selected, MAX_DETAIL_EDGE, lazyDisplay)) {
                        b = s.detail(area, w, h, MAX_DETAIL_EDGE);
                      }
                    }
                  }
                }
              }
              if (b != null && !closed && task == detailRequest && token == generation) {
                drawn =
                    new RectF(
                        (float) area.left / sw,
                        (float) area.top / sh,
                        (float) area.right / sw,
                        (float) area.bottom / sh);
                if (!selected.jxl()
                    && currentHasGainmap
                    && Build.VERSION.SDK_INT >= 34
                    && !b.hasGainmap()
                    && baseBitmap != null
                    && !baseBitmap.isRecycled()
                    && baseBitmap.hasGainmap()) {
                  attachCroppedGainmap(b, baseBitmap.getGainmap(), drawn);
                }
                Images.applyHdrCap(b, a.settings.hdrMode(), a.settings.hdrHeadroomCap());
                opaque = selected.jxl() ? jxlOpaque : !b.hasAlpha();
                b.prepareToDraw();
                readyDetail = b;
                if (perfLog) {
                  android.util.Log.d(
                      "RosperPerf",
                      "detail_ready item="
                          + selected.name()
                          + " ms="
                          + (SystemClock.elapsedRealtime() - detailStartMs)
                          + " via="
                          + perfVia);
                }
              }
            }
          } catch (Exception | OutOfMemoryError ignored) {
          } finally {
            Bitmap finalDetail = readyDetail;
            RectF finalDrawn = drawn;
            boolean finalOpaque = opaque;
            main.post(
                () -> {
                  if (token == generation) detailInFlight = false;
                  if (closed || closing || token != generation) return;
                  if (finalDetail != null
                      && finalDrawn != null
                      && task == detailRequest
                      && image.isZoomed()
                      && !image.isZoomingOutToBase()) {
                    float curScale = Math.min(1f, image.sourceScale());
                    float ratio =
                        Math.max(reqScale, curScale)
                            / Math.max(1e-4f, Math.min(reqScale, curScale));
                    RectF curVis = image.viewport();
                    boolean nearViewport =
                        curVis != null
                            && finalDrawn.right >= curVis.left - curVis.width() * 4.5f
                            && finalDrawn.left <= curVis.right + curVis.width() * 4.5f
                            && finalDrawn.bottom >= curVis.top - curVis.height() * 4.5f
                            && finalDrawn.top <= curVis.bottom + curVis.height() * 4.5f;
                    if ((finalForTargetZoom && image.isZoomingIn())
                        || (ratio <= 1.8f && nearViewport)) {
                      image.detail(finalDetail, finalDrawn, finalOpaque, reqScale, capped);
                    }
                  }
                  if (image.isZoomed() && !image.isZoomingOutToBase()) {
                    RectF curVis = new RectF();
                    float[] curScaleArr = new float[1];
                    boolean targetZoom = resolveDetailViewport(curVis, curScaleArr);
                    float curScale = curScaleArr[0];
                    if (!curVis.isEmpty() && !image.detailCovers(curVis, curScale)) {
                      detailUrgent = true;
                      detailDirty = true;
                      scheduleDetailLoad();
                    } else if (targetZoom) {
                      detailDirty = false;
                    } else if (!curVis.isEmpty() && sourceWidth > 0 && sourceHeight > 0) {
                      RectF ahead =
                          computeLookaheadRect(
                              curVis,
                              viewportScrollDirX,
                              viewportScrollDirY,
                              sourceWidth,
                              sourceHeight);
                      if (!image.detailCovers(ahead, curScale)) {
                        detailUrgent = false;
                        detailDirty = true;
                        scheduleDetailLoad();
                      } else {
                        detailDirty = false;
                      }
                    } else {
                      detailDirty = false;
                    }
                  }
                });
          }
        });
  }

  @SuppressWarnings("deprecation")
  private BitmapRegionDecoder openRegionDecoder(Uri uri) throws IOException {
    if (Build.VERSION.SDK_INT >= 31) {
      try (ParcelFileDescriptor pfd = a.getContentResolver().openFileDescriptor(uri, "r")) {
        return pfd != null ? BitmapRegionDecoder.newInstance(pfd) : null;
      }
    }
    try (InputStream in = a.getContentResolver().openInputStream(uri)) {
      return in != null ? BitmapRegionDecoder.newInstance(in, false) : null;
    }
  }

  @androidx.annotation.RequiresApi(34)
  private static void attachCroppedGainmap(Bitmap target, Gainmap base, RectF normalized) {
    try {
      Bitmap contents = base.getGainmapContents();
      if (contents == null || contents.isRecycled()) return;
      int cw = contents.getWidth(), ch = contents.getHeight();
      if (cw <= 0 || ch <= 0) return;
      int l = Math.max(0, Math.min(cw - 1, (int) Math.floor(normalized.left * cw)));
      int t = Math.max(0, Math.min(ch - 1, (int) Math.floor(normalized.top * ch)));
      int r = Math.max(l + 1, Math.min(cw, (int) Math.ceil(normalized.right * cw)));
      int b = Math.max(t + 1, Math.min(ch, (int) Math.ceil(normalized.bottom * ch)));
      Bitmap cropped = Bitmap.createBitmap(contents, l, t, r - l, b - t);
      Gainmap gm = new Gainmap(cropped);
      float[] min = base.getRatioMin();
      float[] max = base.getRatioMax();
      float[] gamma = base.getGamma();
      float[] epsSdr = base.getEpsilonSdr();
      float[] epsHdr = base.getEpsilonHdr();
      gm.setRatioMin(min[0], min[1], min[2]);
      gm.setRatioMax(max[0], max[1], max[2]);
      gm.setGamma(gamma[0], gamma[1], gamma[2]);
      gm.setEpsilonSdr(epsSdr[0], epsSdr[1], epsSdr[2]);
      gm.setEpsilonHdr(epsHdr[0], epsHdr[1], epsHdr[2]);
      gm.setMinDisplayRatioForHdrTransition(base.getMinDisplayRatioForHdrTransition());
      gm.setDisplayRatioForFullHdr(base.getDisplayRatioForFullHdr());
      target.setGainmap(gm);
    } catch (Exception | OutOfMemoryError ignored) {
    }
  }

  private boolean ensureRegionDecoderLocked(Uri uri, int sw, int sh) {
    if (closed) return false;
    if (!uri.equals(regionDecoderUri)) {
      if (regionDecoder != null) {
        regionDecoder.recycle();
        regionDecoder = null;
      }
      regionDecoderUri = uri;
      regionDecoderOrientation = ExifInterface.ORIENTATION_NORMAL;
      regionDecoderUnsupported = false;
    }
    if (regionDecoderUnsupported) return false;
    if (regionDecoder != null && !regionDecoder.isRecycled()) return true;
    try {
      int orientation = ExifInterface.ORIENTATION_NORMAL;
      try (InputStream in = a.getContentResolver().openInputStream(uri)) {
        if (in != null) {
          orientation =
              new ExifInterface(in)
                  .getAttributeInt(
                      ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        }
      } catch (IOException | RuntimeException ignored) {
      }
      BitmapRegionDecoder opened = openRegionDecoder(uri);
      int expectedRawW = isExifTransposed(orientation) ? sh : sw;
      int expectedRawH = isExifTransposed(orientation) ? sw : sh;
      if (opened == null
          || opened.getWidth() != expectedRawW
          || opened.getHeight() != expectedRawH) {
        if (opened != null) opened.recycle();
        regionDecoderUnsupported = true;
        return false;
      }
      regionDecoder = opened;
      regionDecoderOrientation = orientation;
      return true;
    } catch (IOException | RuntimeException | OutOfMemoryError e) {
      regionDecoderUnsupported = true;
      return false;
    }
  }

  private void warmDetailDecoder(Library.Item target, int token, int sw, int sh) {
    if (closed
        || closing
        || target == null
        || target.video()
        || (long) sw * sh < WARM_DETAIL_MIN_PIXELS
        || warmedDecoderToken == token
        || warmExecutor.isShutdown()) {
      return;
    }
    warmedDecoderToken = token;
    var active = session;
    JSONObject infoSnap = info;
    boolean extremeAspect = Images.isExtremeAspect(sw, sh);
    boolean canWarmCenterJxl =
        target.jxl()
            && extremeAspect
            && (active == null || active.channel < 0)
            && (infoSnap == null
                || (infoSnap.optInt("frames", 1) == 1
                    && infoSnap.isNull("gainmap")
                    && !infoSnap.optString("space").startsWith("BT2020")));
    boolean jxlOpaque =
        target.jxl()
            && (infoSnap == null
                || infoSnap.optJSONArray("channels") == null
                || infoSnap.optJSONArray("channels").length() == 0);
    int lazyDisplay = currentDisplayMode(a.settings.hdrMode());
    var metrics = a.getResources().getDisplayMetrics();
    int lazyEdge =
        Math.min(
            4096,
            Math.round(
                1.35f
                    * Math.max(
                        swipe.getWidth() > 0 ? swipe.getWidth() : metrics.widthPixels,
                        swipe.getHeight() > 0 ? swipe.getHeight() : metrics.heightPixels)));
    warmExecutor.execute(
        () -> {
          if (closed || closing || token != generation) return;
          if (!target.jxl()) {
            boolean useStrips = Images.shouldUseDetailStripCache(target, sw, sh);
            boolean stripsReady = useStrips && a.images.hasDetailStrips(target);
            if (!useStrips) {
              synchronized (regionLock) {
                ensureRegionDecoderLocked(target.uri(), sw, sh);
              }
            }
            if (extremeAspect
                && (!useStrips || stripsReady)
                && !viewerZoomed
                && !closed
                && !closing
                && token == generation) {
              Rect centerArea = computeCenterWarmRegion(sw, sh, 3600);
              if (!centerArea.isEmpty()) {
                Bitmap center =
                    decodeRegionFast(
                        target,
                        centerArea,
                        1,
                        sw,
                        sh,
                        () -> closed || closing || viewerZoomed || token != generation);
                if (center != null && !closed && !closing && token == generation) {
                  Images.applyHdrCap(center, a.settings.hdrMode(), a.settings.hdrHeadroomCap());
                  boolean opaque = !center.hasAlpha();
                  center.prepareToDraw();
                  RectF norm =
                      new RectF(
                          (float) centerArea.left / sw,
                          (float) centerArea.top / sh,
                          (float) centerArea.right / sw,
                          (float) centerArea.bottom / sh);
                  postWarmedCenterTile(token, center, norm, opaque, 1f);
                }
              }
            }
            return;
          }
          // Start building the strip cache as soon as an extreme-aspect JXL is opened so the
          // first fast scroll has random-access detail available sooner. Once strips exist,
          // also warm the center tile for the unzoomed whole-image view.
          if (canWarmCenterJxl) {
            if (!a.images.hasDetailStrips(target)) {
              if (!closed && !closing && token == generation) {
                a.images.warmDetailStrips(target, sw, sh, active);
              }
            } else if (!viewerZoomed && !closed && !closing && token == generation) {
              Rect centerArea = computeCenterWarmRegion(sw, sh, 3072);
              if (!centerArea.isEmpty()) {
                Bitmap center =
                    a.images.decodeDetailStripRegion(
                        target,
                        centerArea,
                        1,
                        sw,
                        sh,
                        false,
                        () -> closed || closing || viewerZoomed || token != generation);
                if (center != null && !closed && !closing && token == generation) {
                  Images.applyHdrCap(center, a.settings.hdrMode(), a.settings.hdrHeadroomCap());
                  center.prepareToDraw();
                  RectF norm =
                      new RectF(
                          (float) centerArea.left / sw,
                          (float) centerArea.top / sh,
                          (float) centerArea.right / sw,
                          (float) centerArea.bottom / sh);
                  postWarmedCenterTile(token, center, norm, jxlOpaque, 1f);
                }
              }
            }
          }
        });
  }

  private static Rect computeCenterWarmRegion(int sw, int sh, int maxStripSpan) {
    if (sw <= 0 || sh <= 0) return new Rect();
    if (sh >= sw * 3) {
      int h = Math.min(sh, Math.min(MAX_DETAIL_EDGE, maxStripSpan));
      int top = Math.max(0, (sh - h) / 2);
      return new Rect(0, top, sw, Math.min(sh, top + h));
    }
    if (sw >= sh * 3) {
      int w = Math.min(sw, Math.min(MAX_DETAIL_EDGE, maxStripSpan));
      int left = Math.max(0, (sw - w) / 2);
      return new Rect(left, 0, Math.min(sw, left + w), sh);
    }
    return new Rect();
  }

  private void postWarmedCenterTile(
      int token, Bitmap bitmap, RectF bounds, boolean opaque, float scale) {
    main.post(
        () -> {
          if (closed || closing || token != generation || bitmap.isRecycled()) return;
          if (image.isZoomed() && !image.isZoomingOutToBase()) {
            image.detail(bitmap, bounds, opaque, scale, false);
            RectF curVis = image.viewport();
            float curScale = Math.min(1f, image.sourceScale());
            if (curVis != null && sourceWidth > 0 && sourceHeight > 0) {
              if (!image.detailCovers(curVis, curScale)) {
                detailUrgent = true;
                detailDirty = true;
                scheduleDetailLoad();
              } else {
                RectF ahead =
                    computeLookaheadRect(
                        curVis, viewportScrollDirX, viewportScrollDirY, sourceWidth, sourceHeight);
                if (!image.detailCovers(ahead, curScale)) {
                  detailUrgent = false;
                  detailDirty = true;
                  scheduleDetailLoad();
                }
              }
            }
          } else {
            warmedDetailBitmap = bitmap;
            warmedDetailBounds = bounds;
            warmedDetailOpaque = opaque;
            warmedDetailScale = scale;
            warmedDetailToken = token;
          }
        });
  }

  private Bitmap decodeRegionFast(
      Library.Item target,
      Rect area,
      int sample,
      int sw,
      int sh,
      java.util.function.BooleanSupplier cancelled) {
    if (Images.shouldUseDetailStripCache(target, sw, sh) && !currentHasGainmap) {
      boolean waitForBuild = Images.shouldUsePngStripCache(target.mime(), target.name(), sw, sh);
      Bitmap fromStrips =
          a.images.decodeDetailStripRegion(target, area, sample, sw, sh, waitForBuild, cancelled);
      if (fromStrips != null) return fromStrips;
      if (cancelled != null && cancelled.getAsBoolean()) return null;
    }
    Uri uri = target.uri();
    synchronized (regionLock) {
      if (!ensureRegionDecoderLocked(uri, sw, sh)) return null;
      Rect rawArea = mapOrientedRectToRaw(area, sw, sh, regionDecoderOrientation);
      if (rawArea.isEmpty()) return null;
      int safeSample =
          detailSampleSize(rawArea.width(), rawArea.height(), 1f / sample, MAX_DETAIL_EDGE);
      BitmapFactory.Options opts = new BitmapFactory.Options();
      opts.inSampleSize = safeSample;
      try {
        Bitmap raw = regionDecoder.decodeRegion(rawArea, opts);
        return applyExifOrientation(raw, regionDecoderOrientation);
      } catch (RuntimeException | OutOfMemoryError e) {
        return null;
      }
    }
  }

  private void releaseRegionDecoderAsync() {
    if (detailExecutor.isShutdown()) {
      releaseRegionDecoderNow();
      return;
    }
    try {
      detailExecutor.execute(this::releaseRegionDecoderNow);
    } catch (RejectedExecutionException ignored) {
      releaseRegionDecoderNow();
    }
  }

  private void releaseRegionDecoderNow() {
    synchronized (regionLock) {
      if (regionDecoder != null) {
        regionDecoder.recycle();
        regionDecoder = null;
      }
      regionDecoderUri = null;
      regionDecoderOrientation = ExifInterface.ORIENTATION_NORMAL;
      regionDecoderUnsupported = false;
    }
  }

  private void probeNeighborMotion(Library.Item candidate, Library.Stack candidateStack) {
    if (closed
        || a.inTrash()
        || metadata.isShutdown()
        || candidate == null
        || (candidateStack != null && candidateStack.motion() != null)
        || !canHaveEmbeddedMotion(candidate)
        || motionPhotoCache.containsKey(candidate)) return;
    if (!pendingMotionProbes.add(candidate)) return;
    metadata.execute(
        () -> {
          boolean resolved = false;
          boolean live = false;
          try {
            if (closed || !isNearbyOrCurrent(candidate) || motionPhotoCache.containsKey(candidate))
              return;
            try (InputStream stream = a.getContentResolver().openInputStream(candidate.uri())) {
              if (stream != null) {
                byte[] xml = new ExifInterface(stream).getAttributeBytes(ExifInterface.TAG_XMP);
                live = hasMotionPhotoXmp(xml);
                motionPhotoCache.put(candidate, live);
                CachedEntry ce = nearby.get(candidate);
                if (ce != null) ce.motionPhoto = live;
                resolved = true;
              }
            } catch (Exception ignored) {
              motionPhotoCache.put(candidate, false);
              CachedEntry ce = nearby.get(candidate);
              if (ce != null) ce.motionPhoto = false;
              resolved = true;
            }
          } finally {
            pendingMotionProbes.remove(candidate);
            if (resolved && !closed && candidate.equals(currentItem)) {
              boolean detected = live;
              main.post(() -> onMotionProbeResolved(candidate, detected));
            }
          }
        });
  }

  private void onMotionProbeResolved(Library.Item probedItem, boolean live) {
    if (closed || closing || currentItem == null || !probedItem.equals(currentItem)) return;
    motionProbePending = false;
    boolean wasVisible = motionButton != null && motionButton.getVisibility() == View.VISIBLE;
    embedded = live;
    boolean wantVisible = !a.inTrash() && !item().video() && (embedded || stack.motion() != null);
    if (wantVisible == wasVisible) {
      if (wantVisible) applyMotionPillState(motionPlaying, false);
      return;
    }
    if (opening) return;
    animateAsyncControlsUpdate();
  }

  private void probeMotionPhoto(Library.Item item, int token, CachedEntry entry) {
    if (closed || a.inTrash() || metadata.isShutdown() || !canHaveEmbeddedMotion(item)) {
      if (motionProbePending && token == generation && !closing) {
        onMotionProbeResolved(item, false);
      }
      return;
    }
    Boolean already = motionPhotoCache.get(item);
    if (already != null) {
      onMotionProbeResolved(item, already);
      return;
    }
    metadata.execute(
        () -> {
          if (closed || token != generation) return;
          boolean live = false;
          try {
            Boolean cached = motionPhotoCache.get(item);
            if (cached != null) {
              live = cached;
            } else {
              try (InputStream stream = a.getContentResolver().openInputStream(item.uri())) {
                if (stream != null) {
                  byte[] xml = new ExifInterface(stream).getAttributeBytes(ExifInterface.TAG_XMP);
                  live = hasMotionPhotoXmp(xml);
                }
              }
              motionPhotoCache.put(item, live);
              if (entry != null) entry.motionPhoto = live;
            }
          } catch (Exception ignored) {
            motionPhotoCache.put(item, false);
            if (entry != null) entry.motionPhoto = false;
          } finally {
            boolean detected = live;
            main.post(
                () -> {
                  if (token == generation) onMotionProbeResolved(item, detected);
                });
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
    var nextLeft2 = burstMemberOffset(-2) != null ? burstMemberOffset(-2) : adjacentItem(-2);
    var nextRight2 = burstMemberOffset(2) != null ? burstMemberOffset(2) : adjacentItem(2);
    int stepDir = pendingStepDirection;
    pendingStepDirection = 0;
    boolean eligibleChromeAnim =
        hasShownItem && !opening && !closing && showChrome && !dismissing && !backPreviewing;
    boolean matchedLive = pagingDir != 0 && item.equals(pagingTargetItem);
    float liveProgress = lastPagingProgress;
    int liveDir = pagingDir;
    boolean liveFavSwapped = matchedLive && pagingCurFav != pagingNextFav && liveProgress >= 0.5f;
    String oldName = name.getText().toString();
    String oldCaption = caption.getText().toString();
    boolean oldFav =
        hasShownItem && !a.inTrash() && currentItem != null && a.isFavorite(currentItem);
    boolean wasPlaybackVisible = playbackVisible();
    boolean wasBurstVisible = burst != null && burst.view.getVisibility() == View.VISIBLE;
    boolean wasMotionVisible = motionButton != null && motionButton.getVisibility() == View.VISIBLE;
    boolean wasMotionPlaying = motionPlaying;
    boolean hasActionLayout = actions.getWidth() > 0;
    int prevChildCount = Math.min(actions.getChildCount(), 8);
    View[] prevChildren = eligibleChromeAnim ? new View[prevChildCount] : null;
    boolean[] prevVisible = eligibleChromeAnim ? new boolean[prevChildCount] : null;
    float[] prevLeft = eligibleChromeAnim ? new float[prevChildCount] : null;
    float[] prevAlpha = eligibleChromeAnim ? new float[prevChildCount] : null;
    float[] prevScale = eligibleChromeAnim ? new float[prevChildCount] : null;
    if (eligibleChromeAnim) {
      for (int i = 0; i < prevChildCount; i++) {
        View c = actions.getChildAt(i);
        prevChildren[i] = c;
        prevVisible[i] = c.getVisibility() == View.VISIBLE;
        prevLeft[i] = c.getLeft() + c.getTranslationX();
        prevAlpha[i] = c.getAlpha();
        prevScale[i] = c.getScaleX();
      }
    }
    int hdrModeSnapshot = a.settings.hdrMode();
    float hdrCapSnapshot = a.settings.hdrHeadroomCap();
    CachedEntry cachedEntry = item.video() ? null : nearby.get(item);
    if (!item.video() && cachedEntry == null) {
      Images.ViewerBitmapEntry vCached = a.images.viewerCacheGet(item, hdrModeSnapshot);
      if (vCached != null) {
        cachedEntry =
            new CachedEntry(
                vCached.bitmap,
                true,
                vCached.sourceWidth,
                vCached.sourceHeight,
                vCached.hasGainmap,
                vCached.jxlInfo);
        synchronized (nearby) {
          nearby.put(item, cachedEntry);
        }
      }
    }
    Bitmap cachedOverview = item.video() ? null : a.images.cachedOverviewMemory(item);
    int[] knownTrueDims = item.video() ? null : a.images.trueDimensionsMemory(item);
    Bitmap immediatePreview = null;
    if (!item.video()) {
      if (cachedEntry != null && cachedEntry.bitmap != null && !cachedEntry.bitmap.isRecycled()) {
        immediatePreview = cachedEntry.bitmap;
      } else if (cachedOverview != null && !cachedOverview.isRecycled()) {
        immediatePreview = cachedOverview;
      } else {
        Bitmap candidate = previewFor(item);
        if (candidate == null && stripPreview != null && !stripPreview.isRecycled()) {
          candidate = stripPreview;
        }
        // Never show a square center-cropped thumbnail for a known extreme-aspect photo.
        if (candidate != null && !a.images.isCroppedExtremeTileMemory(item, candidate)) {
          immediatePreview = candidate;
        }
      }
    }
    cancelChromeAnim(true);
    cancelActionChromeAnim(true);
    cancelChromeToggleAnim();
    cancelPlaybackAnim(true);
    if (!wasMotionPlaying) cancelMotionPillAnim();
    clearLivePagingChrome();
    reset(!item.video(), immediatePreview == null, item, nextLeft, nextRight, nextLeft2, nextRight2);
    Boolean knownMotion = knownMotionFor(item, stack);
    if (!item.video() && !a.inTrash() && stack.motion() == null) {
      if (Boolean.TRUE.equals(knownMotion)) {
        embedded = true;
      } else if (shouldHoldMotionButtonDuringProbe(
          wasMotionVisible,
          a.inTrash(),
          opening,
          canHaveEmbeddedMotion(item),
          knownMotion,
          false)) {
        motionProbePending = true;
      }
    }
    if (!item.video() && knownTrueDims != null) {
      image.sourceSize(knownTrueDims[0], knownTrueDims[1]);
    }
    int token = generation;
    if (!opening) scheduleWarmNeighbors();
    if (stack.members().size() > 1) ensureBurst().show(stack.members(), member);
    else if (burst != null) burst.show(stack.members(), member);
    String nextName = item.name();
    String nextCaption = captionFor(item);
    boolean nameChanged = hasShownItem && !opening && !nextName.contentEquals(oldName);
    boolean captionChanged = hasShownItem && !opening && !nextCaption.contentEquals(oldCaption);
    name.setText(nextName);
    caption.setText(nextCaption);
    hasShownItem = true;
    boolean animatePillReset =
        eligibleChromeAnim
            && wasMotionPlaying
            && !item.video()
            && (embedded || stack.motion() != null || motionProbePending);
    controls(animatePillReset);
    if (item.video()) {
      if (opening) {
        pendingVideoPlay = true;
        if (image.getParent() != stage) stage.addView(image, -1, -1);
        Bitmap preview = previewFor(item);
        if (preview != null) image.display(new BitmapDrawable(a.getResources(), preview), true);
      } else {
        play(item, false, !eligibleChromeAnim && !wasPlaybackVisible);
        startCommitChromeAnimation(
            eligibleChromeAnim,
            stepDir,
            matchedLive,
            liveProgress,
            liveDir,
            liveFavSwapped,
            oldName,
            oldCaption,
            nameChanged,
            captionChanged,
            oldFav,
            wasPlaybackVisible,
            wasBurstVisible,
            prevChildren,
            prevVisible,
            prevLeft,
            prevAlpha,
            prevScale,
            prevChildCount,
            hasActionLayout);
      }
      return;
    }
    startCommitChromeAnimation(
        eligibleChromeAnim,
        stepDir,
        matchedLive,
        liveProgress,
        liveDir,
        liveFavSwapped,
        oldName,
        oldCaption,
        nameChanged,
        captionChanged,
        oldFav,
        wasPlaybackVisible,
        wasBurstVisible,
        prevChildren,
        prevVisible,
        prevLeft,
        prevAlpha,
        prevScale,
        prevChildCount,
        hasActionLayout);
    boolean probeDispatched = false;
    if (!a.inTrash()
        && stack.motion() == null
        && canHaveEmbeddedMotion(item)
        && knownMotion == null) {
      if (opening) {
        pendingMotionProbe = true;
        pendingMotionEntry = cachedEntry;
        probeDispatched = true;
      } else {
        probeMotionPhoto(item, token, cachedEntry);
        probeDispatched = true;
      }
    }
    final boolean motionProbeDispatched = probeDispatched;
    pendingSeekMs = -1L;
    pendingPlayWhenReady = null;
    if (image.getParent() != stage) stage.addView(image, -1, -1);
    if (cachedEntry != null
        && cachedEntry.fullRes
        && (!item.jxl() || cachedEntry.jxlInfo == null || canReuseCachedJxl(cachedEntry.jxlInfo))) {
      BitmapDrawable ready = new BitmapDrawable(a.getResources(), cachedEntry.bitmap);
      drawable = ready;
      info = item.jxl() ? cachedEntry.jxlInfo : null;
      sourceWidth = cachedEntry.sourceWidth;
      sourceHeight = cachedEntry.sourceHeight;
      currentHasGainmap = cachedEntry.hasGainmap;
      image.sourceSize(sourceWidth, sourceHeight);
      boolean needsHdr =
          cachedEntry.hasGainmap
              || (info != null && info.optString("space").startsWith("BT2020"));
      updateColorMode(
          needsHdr
              ? ActivityInfo.COLOR_MODE_HDR
              : ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT);
      if (cachedEntry.bitmap != null && !cachedEntry.bitmap.isRecycled()) {
        a.images.viewerCachePut(
            item,
            hdrModeSnapshot,
            cachedEntry.bitmap,
            sourceWidth,
            sourceHeight,
            currentHasGainmap,
            item.jxl() ? info : null);
        a.images.touchViewerDiskCache(item, hdrModeSnapshot);
        if (!currentHasGainmap
            && !Images.isExtremeAspect(sourceWidth, sourceHeight)
            && Images.shouldDiskCacheViewer(item)) {
          a.images.saveViewerDiskCache(
              item, hdrModeSnapshot, cachedEntry.bitmap, sourceWidth, sourceHeight);
        }
      }
      if (!opening || image.getDrawable() == null) image.display(ready, true);
      if (!opening && sourceWidth > 0 && sourceHeight > 0) {
        warmDetailDecoder(item, token, sourceWidth, sourceHeight);
      }
      return;
    }
    Bitmap cached = immediatePreview;
    if (cached != null) image.display(new BitmapDrawable(a.getResources(), cached), true);
    ProgressBar spinner = null;
    if (cached == null) {
      spinner = new ProgressBar(a);
      activeSpinner = spinner;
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
    final int cachedMaxEdge =
        cached == null ? 0 : Math.max(cached.getWidth(), cached.getHeight());
    var metrics = a.getResources().getDisplayMetrics();
    int viewportWidth = swipe.getWidth() > 0 ? swipe.getWidth() : metrics.widthPixels;
    int viewportHeight = swipe.getHeight() > 0 ? swipe.getHeight() : metrics.heightPixels;
    int edge =
        item.jxl()
            ? Images.viewerJxlEdge(
                viewportWidth,
                viewportHeight,
                knownTrueDims != null ? knownTrueDims[0] : 0,
                knownTrueDims != null ? knownTrueDims[1] : 0)
            : Math.min(4096, Math.round(1.35f * Math.max(viewportWidth, viewportHeight)));
    int display = currentDisplayMode(hdrModeSnapshot);
    final Future<?> inflightPreload = pendingPreloads.get(item);
    if (closed || worker.isShutdown()) return;
    boolean perfOpenLog = android.util.Log.isLoggable("RosperPerf", android.util.Log.DEBUG);
    long openStartMs = perfOpenLog ? SystemClock.elapsedRealtime() : 0L;
    worker.execute(
        () -> {
          if (token != generation) return;
          if (inflightPreload != null && !inflightPreload.isDone()) {
            try {
              inflightPreload.get(1500L, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
            }
            if (token != generation) return;
          }
          CachedEntry preloadedNow = nearby.get(item);
          if (preloadedNow != null
              && preloadedNow.fullRes
              && (!item.jxl()
                  || preloadedNow.jxlInfo == null
                  || canReuseCachedJxl(preloadedNow.jxlInfo))) {
            Bitmap readyBmp = preloadedNow.bitmap;
            CachedEntry readyEntry = preloadedNow;
            if (perfOpenLog) {
              android.util.Log.d(
                  "RosperPerf",
                  "open_ready item="
                      + item.name()
                      + " ms="
                      + (SystemClock.elapsedRealtime() - openStartMs)
                      + " cached=true strips=false");
            }
            main.post(
                () -> {
                  if (token != generation || closing) return;
                  drawable = new BitmapDrawable(a.getResources(), readyBmp);
                  info = item.jxl() ? readyEntry.jxlInfo : null;
                  sourceWidth = readyEntry.sourceWidth;
                  sourceHeight = readyEntry.sourceHeight;
                  currentHasGainmap = readyEntry.hasGainmap;
                  image.sourceSize(sourceWidth, sourceHeight);
                  if (loadingSpinner != null) {
                    stage.removeView(loadingSpinner);
                    if (activeSpinner == loadingSpinner) activeSpinner = null;
                  }
                  if (!opening || image.getDrawable() == null) image.upgrade(drawable);
                  if (readyBmp != null && !readyBmp.isRecycled()) {
                    a.images.viewerCachePut(
                        item,
                        hdrModeSnapshot,
                        readyBmp,
                        sourceWidth,
                        sourceHeight,
                        currentHasGainmap,
                        item.jxl() ? info : null);
                    a.images.touchViewerDiskCache(item, hdrModeSnapshot);
                    if (!currentHasGainmap
                        && !Images.isExtremeAspect(sourceWidth, sourceHeight)
                        && Images.shouldDiskCacheViewer(item)) {
                      a.images.saveViewerDiskCache(
                          item, hdrModeSnapshot, readyBmp, sourceWidth, sourceHeight);
                    }
                  }
                  if (sourceWidth > 0 && sourceHeight > 0) {
                    warmDetailDecoder(item, token, sourceWidth, sourceHeight);
                  }
                });
            return;
          }
          if (cached == null && item.jxl()) {
            Bitmap diskThumb = a.images.readDiskTileSync(item, a.tileEdge());
            if (diskThumb != null && token == generation) {
              diskThumb.prepareToDraw();
              main.post(
                  () -> {
                    if (token != generation || closing || drawable != null) return;
                    if (loadingSpinner != null) {
                      stage.removeView(loadingSpinner);
                      if (activeSpinner == loadingSpinner) activeSpinner = null;
                    }
                    if (image.getDrawable() == null) {
                      image.display(new BitmapDrawable(a.getResources(), diskThumb), true);
                    }
                  });
            }
          }
          Images.Session decoder = null;
          try {
            int[] dimensions = new int[2];
            Drawable d = null;
            boolean cameraPreview = false;
            boolean overviewHit = false;
            Bitmap bgOverview =
                cachedOverview != null && !cachedOverview.isRecycled()
                    ? cachedOverview
                    : a.images.cachedOverview(item);
            if (bgOverview != null
                && !bgOverview.isRecycled()
                && cachedOverview == null
                && token == generation) {
              bgOverview.prepareToDraw();
              Bitmap readyOv = bgOverview;
              main.post(
                  () -> {
                    if (token != generation || closing) return;
                    if (opening && transition != null) {
                      transition.upgradeTargetBitmap(readyOv);
                    }
                    if (image.getDrawable() == null && drawable == null) {
                      image.display(new BitmapDrawable(a.getResources(), readyOv), true);
                    }
                  });
            }
            int[] bgTrueDims =
                knownTrueDims != null ? knownTrueDims : a.images.trueDimensions(item);
            if (d == null
                && !item.video()
                && Images.shouldDiskCacheViewer(item)) {
              int[] vdDims = new int[2];
              Bitmap vd = a.images.readViewerDiskCache(item, hdrModeSnapshot, vdDims);
              if (vd != null) {
                dimensions[0] = vdDims[0];
                dimensions[1] = vdDims[1];
                d = new BitmapDrawable(a.getResources(), vd);
                overviewHit = true;
              }
            }
            if (d == null && !item.jxl()) {
              if (bgOverview != null
                  && !bgOverview.isRecycled()
                  && bgTrueDims != null
                  && Images.isExtremeAspect(bgTrueDims[0], bgTrueDims[1])
                  && !"image/gif".equalsIgnoreCase(item.mime())) {
                dimensions[0] = bgTrueDims[0];
                dimensions[1] = bgTrueDims[1];
                d = new BitmapDrawable(a.getResources(), bgOverview);
                overviewHit = true;
              } else {
                try {
                  d =
                      ImageDecoder.decodeDrawable(
                          Images.source(a, item),
                          (dec, im, source) -> {
                            dimensions[0] = im.getSize().getWidth();
                            dimensions[1] = im.getSize().getHeight();
                            if (Images.isExtremeAspect(dimensions[0], dimensions[1])) {
                              dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                            }
                            Images.scaleForViewer(dec, im.getSize(), viewportWidth, viewportHeight);
                          });
                } catch (IOException | IllegalArgumentException ignored) {
                }
              }
            }
            if (d == null && item.cameraRaw()) {
              Bitmap preview = Images.rawPreview(a, item, edge);
              if (preview != null) {
                if (dimensions[0] <= 0 || dimensions[1] <= 0) {
                  dimensions[0] = preview.getWidth();
                  dimensions[1] = preview.getHeight();
                }
                d = new BitmapDrawable(a.getResources(), preview);
                cameraPreview = true;
              }
            }
            if (d == null && !item.jxl() && AvifDecoder.isHeifFamily(item.mime(), item.name())) {
              Bitmap avif =
                  AvifDecoder.decodeForViewer(
                      a,
                      item,
                      viewportWidth,
                      viewportHeight,
                      hdrModeSnapshot == GallerySettings.HDR_OFF,
                      dimensions);
              if (avif != null) {
                d = new BitmapDrawable(a.getResources(), avif);
              }
            }
            final boolean usingRawPreview = cameraPreview;
            if (d == null) {
              boolean hasCachedOverview =
                  item.jxl() && bgOverview != null && !bgOverview.isRecycled();
              if (hasCachedOverview
                  && bgTrueDims != null
                  && Images.isExtremeAspect(bgTrueDims[0], bgTrueDims[1])
                  && a.images.hasDetailStrips(item)) {
                dimensions[0] = bgTrueDims[0];
                dimensions[1] = bgTrueDims[1];
                d = new BitmapDrawable(a.getResources(), bgOverview);
                overviewHit = true;
              } else {
                decoder =
                    new Images.Session(a, item, edge, display, item.jxl() && !hasCachedOverview);
                if (token != generation) {
                  decoder.close();
                  return;
                }
                if (hasCachedOverview
                    && decoder.info.optInt("frames", 1) == 1
                    && decoder.info.isNull("gainmap")
                    && !decoder.info.optBoolean("half_float", false)
                    && !decoder.info.optString("space").startsWith("BT2020")
                    && Images.isExtremeAspect(
                        decoder.info.optInt("width"), decoder.info.optInt("height"))) {
                  d = new BitmapDrawable(a.getResources(), bgOverview);
                } else {
                  if (item.jxl()
                      && shouldRequestJxlFastPreview(
                          cachedMaxEdge,
                          Math.max(
                              decoder.info.optInt("width"), decoder.info.optInt("height")),
                          edge)) {
                    Bitmap fastPreview = decoder.renderFastPreview();
                    if (fastPreview != null && token == generation) {
                      fastPreview.prepareToDraw();
                      main.post(
                          () -> {
                            if (token != generation || closing || drawable != null) return;
                            if (loadingSpinner != null) {
                              stage.removeView(loadingSpinner);
                              if (activeSpinner == loadingSpinner) activeSpinner = null;
                            }
                            BitmapDrawable progressive =
                                new BitmapDrawable(a.getResources(), fastPreview);
                            if (opening) {
                              pendingProgressiveDrawable = progressive;
                              if (image.getDrawable() == null) image.upgrade(progressive);
                            } else {
                              image.upgrade(progressive);
                            }
                          });
                    }
                  }
                  if (token != generation) {
                    decoder.close();
                    return;
                  }
                  d = new BitmapDrawable(a.getResources(), decoder.render(0));
                }
              }
            }
            if (token != generation) {
              if (decoder != null) decoder.close();
              return;
            }
            if (d instanceof BitmapDrawable still) {
              Images.applyHdrCap(still.getBitmap(), hdrModeSnapshot, hdrCapSnapshot);
              still.getBitmap().prepareToDraw();
            }
            Images.Session ready = decoder;
            Drawable result = d;
            final boolean isOverviewOrDiskHit = overviewHit;
            if (perfOpenLog) {
              android.util.Log.d(
                  "RosperPerf",
                  "open_ready item="
                      + item.name()
                      + " ms="
                      + (SystemClock.elapsedRealtime() - openStartMs)
                      + " cached="
                      + overviewHit
                      + " strips="
                      + (overviewHit && a.images.hasDetailStrips(item)));
            }
            main.post(
                () -> {
                  if (token != generation) {
                    closeSessionAsync(ready);
                    return;
                  }
                  if (closing) {
                    closeSessionAsync(ready);
                    return;
                  }
                  renderedHdrMode = hdrModeSnapshot;
                  info = ready == null ? null : ready.info;
                  if (ready != null && !item.jxl()) {
                    // Non-JXL fallback bitmaps are already uploaded; release Rust pixel buffer now.
                    closeSessionAsync(ready);
                    synchronized (jxlSessionLock) {
                      session = null;
                      sessionToken = 0;
                    }
                  } else if (ready != null) {
                    synchronized (jxlSessionLock) {
                      if (session == null) {
                        session = ready;
                        sessionToken = token;
                      } else if (session != ready) {
                        closeSessionAsync(ready);
                      }
                    }
                  }
                  drawable = result;
                  pendingProgressiveDrawable = null;
                  if (result instanceof AnimatedImageDrawable aid) {
                    animatedCallback =
                        new Animatable2.AnimationCallback() {
                          @Override
                          public void onAnimationEnd(Drawable d) {
                            if (drawable == d && !userPausedAnimation && !paused && !closing) {
                              animationFinished = true;
                              controls();
                            }
                          }
                        };
                    aid.registerAnimationCallback(animatedCallback);
                  }
                  sourceWidth = info != null ? info.optInt("width") : dimensions[0];
                  sourceHeight = info != null ? info.optInt("height") : dimensions[1];
                  image.sourceSize(sourceWidth, sourceHeight);
                  boolean hasGainmap =
                      Build.VERSION.SDK_INT >= 34
                          && result instanceof BitmapDrawable b
                          && b.getBitmap().hasGainmap();
                  currentHasGainmap = hasGainmap;
                  CachedEntry storedEntry = null;
                  if (result instanceof BitmapDrawable still
                      && Images.isExtremeAspect(sourceWidth, sourceHeight)) {
                    a.images.cacheOverview(item, still.getBitmap(), sourceWidth, sourceHeight);
                  }
                  if (result instanceof BitmapDrawable still
                      && still.getBitmap().getAllocationByteCount() <= maxNearbyEntryBytes()) {
                    boolean cacheFullRes =
                        !usingRawPreview
                            && (ready == null || canReuseCachedJxl(info));
                    storedEntry =
                        new CachedEntry(
                            still.getBitmap(),
                            cacheFullRes,
                            sourceWidth,
                            sourceHeight,
                            hasGainmap,
                            item.jxl() ? info : null);
                    synchronized (nearby) {
                      nearby.put(item, storedEntry);
                    }
                    if (cacheFullRes) {
                      a.images.viewerCachePut(
                          item,
                          hdrModeSnapshot,
                          still.getBitmap(),
                          sourceWidth,
                          sourceHeight,
                          hasGainmap,
                          item.jxl() ? info : null);
                      if (!isOverviewOrDiskHit
                          && !hasGainmap
                          && !Images.isExtremeAspect(sourceWidth, sourceHeight)
                          && Images.shouldDiskCacheViewer(item)) {
                        a.images.saveViewerDiskCache(
                            item, hdrModeSnapshot, still.getBitmap(), sourceWidth, sourceHeight);
                      }
                    }
                  }
                  if (opening && transition != null && result instanceof BitmapDrawable still) {
                    transition.upgradeTargetBitmap(still.getBitmap());
                  }
                  if (usingRawPreview && !a.inTrash()) {
                    if (opening) pendingRawCaption = true;
                    else caption.setText(a.getString(R.string.embedded_raw_preview));
                  }
                  boolean needsHdr =
                      (info != null && info.optString("space").startsWith("BT2020")) || hasGainmap;
                  updateColorMode(
                      needsHdr
                          ? ActivityInfo.COLOR_MODE_HDR
                          : ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT);
                  if (loadingSpinner != null) {
                    stage.removeView(loadingSpinner);
                    if (activeSpinner == loadingSpinner) activeSpinner = null;
                  }
                  boolean sameBitmap =
                      image.getDrawable() instanceof BitmapDrawable cur
                          && result instanceof BitmapDrawable next
                          && cur.getBitmap() == next.getBitmap();
                  if (!sameBitmap && (!opening || image.getDrawable() == null)) {
                    image.upgrade(result);
                  } else if (sameBitmap && image.isZoomed() && !image.isZoomingOutToBase()) {
                    detailUrgent = true;
                    detailDirty = true;
                    scheduleDetailLoad();
                  }
                  if (sourceWidth > 0 && sourceHeight > 0) {
                    warmDetailDecoder(item, token, sourceWidth, sourceHeight);
                  }
                  if (!opening) startImageAnimation();
                  if (!opening && isAnimatedImage()) animateAsyncControlsUpdate();
                  if (storedEntry != null) {
                    storedEntry.motionPhoto = motionPhotoCache.get(item);
                  }
                  if (opening && pendingMotionProbe) {
                    pendingMotionEntry = storedEntry;
                  } else if (!motionProbeDispatched
                      && !a.inTrash()
                      && stack.motion() == null
                      && canHaveEmbeddedMotion(item)
                      && motionPhotoCache.get(item) == null) {
                    probeMotionPhoto(item, token, storedEntry);
                  }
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
    final Images.Session active = session;
    final JSONObject activeInfo = info;
    if (paused
        || userPausedAnimation
        || closing
        || active == null
        || activeInfo == null
        || active.channel >= 0
        || animationFinished
        || activeInfo.optInt("frames") < 2) return;
    int next = frame + 1;
    if (next >= activeInfo.optInt("frames")) {
      int limit = activeInfo.optInt("loops", 1);
      if (limit > 0 && loops + 1 >= limit) {
        animationFinished = true;
        controls();
        return;
      }
      next = 0;
    }
    final int index = next, token = generation, epoch = animationEpoch;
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
    pendingStepDirection = delta;
    member = next;
    show();
  }

  private Bitmap currentEditableBitmap() {
    if (drawable instanceof BitmapDrawable bd && bd.getBitmap() != null && !bd.getBitmap().isRecycled()) {
      return bd.getBitmap();
    }
    if (image.getDrawable() instanceof BitmapDrawable bd
        && bd.getBitmap() != null
        && !bd.getBitmap().isRecycled()) {
      return bd.getBitmap();
    }
    CachedEntry cached = nearby.get(item());
    if (cached != null && cached.bitmap != null && !cached.bitmap.isRecycled()) {
      return cached.bitmap;
    }
    return null;
  }

  private void controls() {
    controls(false);
  }

  private void controls(boolean animateMotionPill) {
    boolean trash = a.inTrash();
    if (trash) {
      ensureTrashButtons();
      restoreButton.setVisibility(View.VISIBLE);
      trashDeleteButton.setVisibility(View.VISIBLE);
    } else if (restoreButton != null) {
      restoreButton.setVisibility(View.GONE);
      trashDeleteButton.setVisibility(View.GONE);
    }
    favoriteButton.setVisibility(trash ? View.GONE : View.VISIBLE);
    shareButton.setVisibility(trash ? View.GONE : View.VISIBLE);
    deleteButton.setVisibility(trash ? View.GONE : View.VISIBLE);
    boolean animated = isAnimatedImage();
    boolean isVideo = item().video();
    // Keep Edit visible for non-trash photos (including playing Live Photos) and videos.
    boolean editable = !trash && (isVideo || !animated);
    editButton.setVisibility(editable ? View.VISIBLE : View.GONE);
    if (editable) {
      String editDesc = isVideo ? "Edit video" : "Edit photo";
      editButton.setContentDescription(editDesc);
      editButton.setTooltipText(editDesc);
    }
    if (animated) {
      ImageButton animBtn = ensureAnimToggleButton();
      animBtn.setVisibility(View.VISIBLE);
      animBtn.setImageResource(
          userPausedAnimation || animationFinished
              ? R.drawable.ic_video_play
              : R.drawable.ic_video_pause);
      String animDesc =
          animationFinished
              ? "Replay animation"
              : userPausedAnimation ? "Play animation" : "Pause animation";
      animBtn.setContentDescription(animDesc);
      animBtn.setTooltipText(animDesc);
    } else if (animToggleButton != null) {
      animToggleButton.setVisibility(View.GONE);
    }
    if (trash) {
      if (motionButton != null) {
        resetMotionPillVisualIdle();
        motionButton.setVisibility(View.GONE);
      }
      return;
    }
    boolean fav = a.isFavorite(item());
    applyFavoriteVisual(fav);
    boolean hasMotion = !isVideo && (embedded || stack.motion() != null || motionProbePending);
    if (hasMotion) {
      MaterialButton motionBtn = ensureMotionButton();
      motionBtn.setVisibility(View.VISIBLE);
      applyMotionPillState(motionPlaying, animateMotionPill);
    } else if (motionButton != null) {
      resetMotionPillVisualIdle();
      motionButton.setVisibility(View.GONE);
    }
    String deleteDescription = a.canMoveToTrash(item()) ? "Move to Trash" : "Delete permanently";
    deleteButton.setContentDescription(deleteDescription);
    deleteButton.setTooltipText(deleteDescription);
  }

  private void stopMotionPlayback() {
    if (!motionPlaying || closed) return;
    motionPlaying = false;
    detachVideo(true);
    clearStage(true);
    if (image.getParent() != stage) stage.addView(image, 0, new FrameLayout.LayoutParams(-1, -1));
    Drawable still = drawable;
    if (still == null) {
      Bitmap preview = previewFor(item());
      if (preview != null) still = new BitmapDrawable(a.getResources(), preview);
    }
    if (still != null) {
      image.display(still, true);
    }
    updateColorMode(
        currentHasGainmap
            ? ActivityInfo.COLOR_MODE_HDR
            : ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT);
    animatePlayback(false, null);
    controls(true);
  }

  private void play(Library.Item media, boolean embeddedFile, boolean animatePlaybackIn) {
    detachVideo(false);
    animationEpoch++;
    cancelPendingFrame();
    if (drawable instanceof Animatable anim) anim.stop();
    Bitmap preview =
        item().video()
            ? previewFor(media)
            : image.getDrawable() instanceof BitmapDrawable still ? still.getBitmap() : null;
    clearStage(false);
    motionPlaying = !item().video();
    updateColorMode(ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT);
    video = (PlayerView) a.getLayoutInflater().inflate(R.layout.video_player, stage, false);
    video.setShutterBackgroundColor(viewerSurfaceColor);
    video.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
    videoZoom = new ZoomVideo(a, video, this::toggleChrome);
    videoZoom.setOnMotionChanged(moving -> updateVideoSurfaceBoost());
    stage.addView(video, -1, -1);
    if (Build.VERSION.SDK_INT >= 33 && video.getVideoSurfaceView() instanceof SurfaceView sv) {
      surfaceHdrCallback =
          new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
              applyVideoSurfaceHdr();
              if (videoSurfaceBoosted) {
                DisplayRefresh.setVideoSurfaceFrameRate(sv, view, true, 0f);
              }
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
              applyVideoSurfaceHdr();
              if (videoSurfaceBoosted) {
                DisplayRefresh.setVideoSurfaceFrameRate(sv, view, true, 0f);
              }
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {}
          };
      sv.getHolder().addCallback(surfaceHdrCallback);
      applyVideoSurfaceHdr();
      updateVideoSurfaceBoost();
    }
    if (preview != null) showVideoPoster(preview);
    boolean disableVideoHdr = a.settings.hdrDisabled();
    if (player != null && playerHdrDisabled != disableVideoHdr) {
      releasePlayer();
    }
    if (player == null) {
      playerHdrDisabled = disableVideoHdr;
      DefaultRenderersFactory renderers =
          new DefaultRenderersFactory(a) {
            @Override
            protected void buildVideoRenderers(
                Context context,
                int extensionRendererMode,
                MediaCodecSelector mediaCodecSelector,
                boolean enableDecoderFallback,
                Handler eventHandler,
                VideoRendererEventListener eventListener,
                long allowedVideoJoiningTimeMs,
                ArrayList<Renderer> out) {
              out.add(
                  new MediaCodecVideoRenderer(
                      context,
                      getCodecAdapterFactory(),
                      mediaCodecSelector,
                      allowedVideoJoiningTimeMs,
                      enableDecoderFallback,
                      eventHandler,
                      eventListener,
                      MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY) {
                    @Override
                    protected MediaFormat getMediaFormat(
                        Format format,
                        String codecMimeType,
                        CodecMaxValues codecMaxValues,
                        float codecOperatingRate,
                        boolean deviceNeedsNoPostProcessWorkaround,
                        int tunnelingAudioSessionId) {
                      MediaFormat mf =
                          super.getMediaFormat(
                              format,
                              codecMimeType,
                              codecMaxValues,
                              codecOperatingRate,
                              deviceNeedsNoPostProcessWorkaround,
                              tunnelingAudioSessionId);
                      if (Build.VERSION.SDK_INT >= 31
                          && disableVideoHdr
                          && ColorInfo.isTransferHdr(format.colorInfo)) {
                        mf.setInteger(
                            MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                            MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                      }
                      return mf;
                    }
                  });
            }
          };
      renderers.forceEnableMediaCodecAsynchronousQueueing();
      player =
          new ExoPlayer.Builder(a, renderers)
              .setSeekBackIncrementMs(10_000)
              .setSeekForwardIncrementMs(10_000)
              .setHandleAudioBecomingNoisy(true)
              .build();
      player.setAudioAttributes(AudioAttributes.DEFAULT, !videoMuted);
      player.addListener(playerListener);
    } else {
      player.setAudioAttributes(AudioAttributes.DEFAULT, !videoMuted);
    }
    if (!videoSurfaceBoosted && DisplayRefresh.currentPeakRefreshRate(view) > 60.5f) {
      videoSurfaceBoosted = true;
      DisplayRefresh.setVideoSurfaceFrameRate(video.getVideoSurfaceView(), view, true, 0f);
    }
    player.setVideoChangeFrameRateStrategy(
        videoSurfaceBoosted
            ? C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
            : C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS);
    player.setPlaybackSpeed(pendingPlaybackSpeed);
    pendingPlaybackSpeed = 1f;
    player.setVolume(videoMuted ? 0f : 1f);
    player.setRepeatMode(
        !motionPlaying && videoLooping ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
    video.setPlayer(player);
    bindPlayback(animatePlaybackIn);
    MediaItem source = MediaItem.fromUri(media.uri());
    if (embeddedFile)
      player.setMediaSource(
          new ProgressiveMediaSource.Factory(
                  new DefaultDataSource.Factory(a), () -> new JpegExtractor[] {new JpegExtractor()})
              .createMediaSource(source));
    else player.setMediaItem(source);
    if (pendingSeekMs > 0L) {
      player.seekTo(pendingSeekMs);
      pendingSeekMs = -1L;
    }
    boolean shouldPlay =
        pendingPlayWhenReady != null
            ? pendingPlayWhenReady
            : (motionPlaying || a.settings.autoplayVideos());
    pendingPlayWhenReady = null;
    player.prepare();
    if (paused) {
      resumePlayer = shouldPlay;
      player.setPlayWhenReady(false);
    } else {
      player.setPlayWhenReady(shouldPlay);
    }
    controls(motionPlaying);
  }

  private void updateVideoHdrColorMode() {
    if (player == null || video == null) return;
    Format format = player.getVideoFormat();
    boolean isHdr = format != null && ColorInfo.isTransferHdr(format.colorInfo);
    updateColorMode(
        isHdr ? ActivityInfo.COLOR_MODE_HDR : ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT);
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
          .setInterpolator(Motion.DECELERATE)
          .withEndAction(() -> stage.removeView(placeholder))
          .start();
  }

  private void detachVideo() {
    detachVideo(false);
  }

  private void detachVideo(boolean keepPlaybackForExitAnim) {
    view.setKeepScreenOn(false);
    main.removeCallbacks(reapplyVideoSurfaceBoost);
    poster = null;
    firstVideoFrame = false;
    videoSurfaceBoosted = false;
    videoHighFpsHeld = false;
    videoMetadataProbed = false;
    videoNativeFps = 0f;
    scrubbingVideo = false;
    closingVideoPixelCopy = false;
    a.motionRefreshLock.release(videoHighFpsToken);
    a.motionRefreshLock.release(videoScrubToken);
    a.motionRefreshLock.release(videoCloseToken);
    if (playback != null) {
      playback.setPlayer(null);
      if (!keepPlaybackForExitAnim) {
        cancelPlaybackAnim(false);
        playback.hide();
      }
    }
    if (video != null) {
      if (surfaceHdrCallback != null && video.getVideoSurfaceView() instanceof SurfaceView sv) {
        sv.getHolder().removeCallback(surfaceHdrCallback);
      }
      surfaceHdrCallback = null;
      video.setPlayer(null);
      video = null;
    }
    videoZoom = null;
    if (player != null) {
      player.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS);
      player.stop();
      player.clearMediaItems();
    }
  }

  private void releasePlayer() {
    detachVideo();
    if (player != null) {
      ExoPlayer old = player;
      player = null;
      old.removeListener(playerListener);
      if (!a.isDestroyed()) {
        main.post(old::release);
      } else {
        old.release();
      }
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
            viewerInkColor);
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
      boolean keepImage,
      boolean clearDrawable,
      Library.Item nextCurrent,
      Library.Item nextLeft,
      Library.Item nextRight,
      Library.Item nextLeft2,
      Library.Item nextRight2) {
    swipe.reset();
    image.stopMotion();
    cancelBackRestoreAnim();
    activeSpinner = null;
    detailRequest++;
    detailScheduled = false;
    detailScheduledUrgent = false;
    detailInFlight = false;
    detailDirty = false;
    lastDetailDispatchMs = 0L;
    lastViewportCenterX = 0.5f;
    lastViewportCenterY = 0.5f;
    viewportScrollDirX = 0f;
    viewportScrollDirY = 0f;
    warmedDetailBitmap = null;
    warmedDetailBounds = null;
    warmedDetailToken = 0;
    warmedDecoderToken = 0;
    viewerZoomed = false;
    main.removeCallbacks(loadDetail);
    main.removeCallbacks(warmNeighborsTask);
    image.clearDetail();
    sourceWidth = 0;
    sourceHeight = 0;
    currentHasGainmap = false;
    releaseRegionDecoderAsync();
    image.sourceSize(0, 0);
    currentItem = nextCurrent;
    leftItem = nextLeft;
    rightItem = nextRight;
    left2Item = nextLeft2;
    right2Item = nextRight2;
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
    detachVideo(false);
    Images.Session oldSession;
    synchronized (jxlSessionLock) {
      oldSession = session;
      session = null;
      sessionToken = 0;
    }
    if (oldSession != null) {
      closeSessionAsync(oldSession);
    }
    if (drawable instanceof AnimatedImageDrawable aid && animatedCallback != null) {
      aid.unregisterAnimationCallback(animatedCallback);
      animatedCallback = null;
    }
    if (drawable instanceof Animatable anim) anim.stop();
    drawable = null;
    pendingProgressiveDrawable = null;
    if (clearDrawable) image.setImageDrawable(null);
    info = null;
    embedded = false;
    motionPlaying = false;
    motionProbePending = false;
    animationFinished = false;
    userPausedAnimation = false;
    backPreviewing = false;
    pendingMotionProbe = false;
    pendingRawCaption = false;
    pendingVideoPlay = false;
    pendingMotionEntry = null;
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
      if (video != null) updateVideoSurfaceBoost();
    } else {
      if (player != null && video != null && resumePlayer) player.play();
      if (!opening && !userPausedAnimation) {
        if (drawable instanceof Animatable anim) anim.start();
        nextFrameDeadline = 0L;
        scheduleFrame();
      }
    }
  }

  void pause() {
    lifecyclePaused = true;
    applyViewerBrightness(false);
    updatePaused();
  }

  void trimForBackground() {
    if (closed) return;
    nearby.evictAll();
    warmedDetailBitmap = null;
    warmedDetailBounds = null;
    warmedDetailToken = 0;
    image.clearDetail();
    releaseRegionDecoderAsync();
    if (!isAnimatedImage()) {
      Images.Session oldSession;
      synchronized (jxlSessionLock) {
        oldSession = session;
        session = null;
        sessionToken = 0;
      }
      if (oldSession != null) closeSessionAsync(oldSession);
    }
    if (!metadata.isShutdown()) {
      try {
        metadata.execute(Native::tryPurgeMemory);
      } catch (RejectedExecutionException ignored) {
      }
    }
  }

  void resume() {
    lifecyclePaused = false;
    applyViewerBrightness(true);
    updatePaused();
    if (!closed && !closing && image.isZoomed() && !image.isZoomingOutToBase()) {
      detailUrgent = true;
      detailDirty = true;
      scheduleDetailLoad();
    }
  }

  void setDialogPaused(boolean dialogOpen) {
    dialogPaused = dialogOpen;
    updatePaused();
  }

  void close() {
    close(true, true);
  }

  void close(boolean restoreBrightness, boolean restoreTile) {
    closed = true;
    warmedDetailBitmap = null;
    warmedDetailBounds = null;
    warmedDetailToken = 0;
    warmedDecoderToken = 0;
    viewerZoomed = false;
    view.setKeepScreenOn(false);
    pendingSeekMs = -1L;
    pendingPlayWhenReady = null;
    pendingPlaybackSpeed = 1f;
    dismissActiveDialog();
    cancelBackRestoreAnim();
    cancelOpenFinishAnim(restoreTile);
    if (burst != null) burst.cancelPending();
    main.removeCallbacksAndMessages(null);
    if (restoreBrightness) applyViewerBrightness(false);
    stage.animate().cancel();
    if (exit != null) {
      exit.removeAllListeners();
      exit.cancel();
      exit = null;
    }
    a.motionRefreshLock.release(exitAnimToken);
    a.motionRefreshLock.release(backCancelToken);
    a.motionRefreshLock.release(openFinishToken);
    a.motionRefreshLock.release(videoCloseToken);
    a.motionRefreshLock.release(videoScrubToken);
    videoHighFpsHeld = false;
    a.motionRefreshLock.release(videoHighFpsToken);
    if (transition != null) {
      transition.cancel(restoreTile);
      transition = null;
    }
    transitionTile = null;
    pendingMotionProbes.clear();
    favoriteButton.animate().cancel();
    cancelChromeAnim(true);
    cancelActionChromeAnim(true);
    cancelChromeToggleAnim();
    cancelPlaybackAnim(true);
    cancelMotionPillAnim();
    clearLivePagingChrome();
    a.motionRefreshLock.release(chromeAnimToken);
    a.motionRefreshLock.release(actionChromeAnimToken);
    a.motionRefreshLock.release(chromeToggleToken);
    a.motionRefreshLock.release(playbackAnimToken);
    a.motionRefreshLock.release(motionPillAnimToken);
    reset(false, true, null, null, null, null, null);
    releasePlayer();
    releaseRegionDecoderAsync();
    nearby.evictAll();
    motionPhotoCache.clear();
    if (!metadata.isShutdown()) {
      try {
        metadata.execute(Native::tryPurgeMemory);
      } catch (RejectedExecutionException ignored) {
        Native.tryPurgeMemory();
      }
    } else {
      Native.tryPurgeMemory();
    }
  }

  private void showMoreMenu() {
    Library.Item selected = item();
    var menu = new androidx.appcompat.widget.PopupMenu(a, moreButton, Gravity.END);
    if (!selected.video() && !motionPlaying && image.getParent() == stage) {
      menu.getMenu().add(0, 1, 0, "Rotate 90°");
    }
    menu.getMenu().add(0, 2, 1, "Open with / Edit");
    if (!selected.video()) {
      menu.getMenu().add(0, 3, 2, "Set as wallpaper");
    }
    menu.getMenu().add(0, 5, 3, "HDR brightness: " + a.settings.hdrLabel());
    menu.getMenu().add(0, 4, 4, "File details");
    menu.setOnMenuItemClickListener(
        mi -> {
          switch (mi.getItemId()) {
            case 1 -> {
              image.rotate90();
              a.haptic(moreButton, HapticFeedbackConstants.CLOCK_TICK);
            }
            case 2 -> openWithExternal(selected);
            case 3 -> setAsWallpaper(selected);
            case 4 -> details();
            case 5 ->
                a.settings.showHdrDialog(
                    () -> a.haptic(moreButton, HapticFeedbackConstants.CLOCK_TICK));
            default -> {}
          }
          return true;
        });
    menu.show();
  }

  private void openWithExternal(Library.Item item) {
    String mime = item.jxl() ? "image/jxl" : item.mime();
    if (mime.isEmpty() || "application/octet-stream".equals(mime)) {
      mime = item.video() ? "video/*" : "image/*";
    }
    try {
      android.content.Intent intent =
          new android.content.Intent(android.content.Intent.ACTION_EDIT)
              .setDataAndType(item.uri(), mime)
              .addFlags(
                  android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                      | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
      a.startActivity(android.content.Intent.createChooser(intent, "Open with"));
    } catch (android.content.ActivityNotFoundException | SecurityException editFailure) {
      try {
        android.content.Intent view =
            new android.content.Intent(android.content.Intent.ACTION_VIEW)
                .setDataAndType(item.uri(), mime)
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        a.startActivity(android.content.Intent.createChooser(view, "Open with"));
      } catch (android.content.ActivityNotFoundException | SecurityException e) {
        a.toast("No compatible app found to edit this file.");
      }
    }
  }

  private void setAsWallpaper(Library.Item item) {
    String mime = item.jxl() ? "image/jxl" : item.mime();
    if (mime.isEmpty() || "application/octet-stream".equals(mime)) mime = "image/*";
    try {
      android.content.Intent intent =
          new android.content.Intent(android.content.Intent.ACTION_ATTACH_DATA)
              .setDataAndType(item.uri(), mime)
              .putExtra("mimeType", mime)
              .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
      a.startActivity(android.content.Intent.createChooser(intent, "Set as wallpaper"));
    } catch (android.content.ActivityNotFoundException | SecurityException e) {
      a.toast("Unable to set this image as wallpaper.");
    }
  }

  private void details() {
    swipe.stopMotion();
    Bitmap previewBitmap =
        drawable instanceof BitmapDrawable bd
            ? bd.getBitmap()
            : image.getDrawable() instanceof BitmapDrawable ibd ? ibd.getBitmap() : null;
    int activeChannel = session != null ? session.channel : -1;
    BottomSheetDialog dialog =
        MediaInfoSheet.create(
            a,
            item(),
            info,
            activeChannel,
            sourceWidth,
            sourceHeight,
            previewBitmap,
            player,
            metadata,
            main,
            this::selectChannel);
    trackDialog(dialog);
    dialog.show();
  }

  private void selectChannel(int channel) {
    int token = generation, epoch = ++animationEpoch, index = frame;
    cancelPendingFrame();
    nextFrameDeadline = 0L;
    var selected = item();
    Images.Session active = session;
    if (closed || worker.isShutdown() || (active == null && !selected.jxl())) return;
    int display = currentDisplayMode(a.settings.hdrMode());
    var metrics = a.getResources().getDisplayMetrics();
    int edge =
        Images.viewerJxlEdge(
            swipe.getWidth() > 0 ? swipe.getWidth() : metrics.widthPixels,
            swipe.getHeight() > 0 ? swipe.getHeight() : metrics.heightPixels,
            sourceWidth,
            sourceHeight);
    worker.execute(
        () -> {
          Images.Session opened = null;
          try {
            if (token != generation || epoch != animationEpoch) return;
            Images.Session targetSession = active;
            if (targetSession == null) {
              opened = new Images.Session(a, selected, edge, display);
              targetSession = opened;
            }
            targetSession.channel = channel;
            Bitmap bitmap = targetSession.render(index);
            long delay = targetSession.delay;
            if (token != generation || epoch != animationEpoch) {
              if (opened != null) closeSessionAsync(opened);
              return;
            }
            bitmap.prepareToDraw();
            final Images.Session readySession = opened;
            main.post(
                () -> {
                  if (token == generation && epoch == animationEpoch) {
                    if (readySession != null) {
                      synchronized (jxlSessionLock) {
                        if (session == null) {
                          session = readySession;
                          sessionToken = token;
                        } else if (session != readySession) {
                          closeSessionAsync(readySession);
                        }
                      }
                    }
                    image.clearDetail();
                    image.display(new BitmapDrawable(a.getResources(), bitmap), false);
                    frameDelay = delay;
                    scheduleFrame();
                  } else if (readySession != null) {
                    closeSessionAsync(readySession);
                  }
                });
          } catch (Exception | OutOfMemoryError e) {
            if (opened != null) closeSessionAsync(opened);
            main.post(
                () -> {
                  if (token == generation) a.toast(e.getMessage());
                });
          }
        });
  }
}
