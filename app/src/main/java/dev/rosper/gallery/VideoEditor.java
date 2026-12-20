package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.core.graphics.Insets;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.SeekParameters;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Full-featured Material 3 video editor supporting trim, save frame, playback speed, 90° rotate,
 * flip H/V, aspect/free crop, audio mute/volume/fades, color & look adjustments, and dual-path
 * lossless remux / hardware GLES transcode export.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class VideoEditor {
  private static final int TAB_TRIM = 0;
  private static final int TAB_SPEED = 1;
  private static final int TAB_TRANSFORM = 2;
  private static final int TAB_AUDIO = 3;
  private static final int TAB_ADJUST = 4;

  private static final int ADJ_BRIGHTNESS = 0;
  private static final int ADJ_CONTRAST = 1;
  private static final int ADJ_SATURATION = 2;
  private static final String[] ADJUST_LABELS = {"Brightness", "Contrast", "Saturation"};
  private static final String[] TAB_LABELS = {"Trim", "Speed", "Transform", "Audio", "Adjust"};

  private static final int FILMSTRIP_SLOTS = 9;
  private static final long SCRUB_SEEK_INTERVAL_MS = 40L;
  private static final long END_LOOP_MARGIN_MS = 24L;
  private static final long NUDGE_STEP_MS = 100L;

  final FrameLayout view;
  private final MainActivity a;
  private final Library.Item item;
  private final Consumer<Uri> onSaved;
  private final Runnable onClosed;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final VideoEdit edit = new VideoEdit();

  private final Object chromeLockToken = new Object();
  private final Object scrubLockToken = new Object();

  private final int surfaceColor;
  private final int surfaceContainerColor;
  private final int surfaceContainerHighColor;
  private final int tileColor;
  private final int inkColor;
  private final int mutedColor;
  private final int primaryColor;
  private final int onPrimaryColor;
  private final int selectedColor;

  private final LinearLayout toolbar;
  private final LinearLayout bottomDock;
  private final MaterialButton resetButton;
  private final MaterialButton saveButton;
  private final FrameLayout previewWrap;
  private final TextureView textureView;
  private final CropOverlayView cropOverlayView;
  private final ImageView centerPlayPulse;
  private final TextView summaryBadge;
  private final LinearLayout exportCard;
  private final TextView exportStatusLabel;
  private final TextView exportModeLabel;
  private final ProgressBar exportProgressBar;

  private final FrameLayout panelHost;
  private final View[] panels = new View[5];
  private final TextView[] tabViews = new TextView[5];

  // Trim panel views
  private final TextView startTimeLabel;
  private final TextView trimInfoLabel;
  private final TextView endTimeLabel;
  private final TrimTimelineView timelineView;
  private final ImageButton trimPlayButton;
  private final TextView saveFrameButton;

  // Speed panel views
  private final ImageButton speedPlayButton;
  private final TextView speedReadoutLabel;
  private final TextView speedHintLabel;
  private final List<TextView> speedChips = new ArrayList<>();

  // Transform panel views
  private final LinearLayout rotateChip;
  private final ImageView rotateIcon;
  private final TextView rotateLabel;
  private final LinearLayout flipHChip;
  private final ImageView flipHIcon;
  private final TextView flipHLabel;
  private final LinearLayout flipVChip;
  private final ImageView flipVIcon;
  private final TextView flipVLabel;
  private final List<TextView> aspectChips = new ArrayList<>();

  // Audio panel views
  private final LinearLayout muteChip;
  private final ImageView muteIcon;
  private final TextView muteLabel;
  private final TextView fadeInChip;
  private final TextView fadeOutChip;
  private final SeekBar volumeBar;
  private final TextView volumeValueLabel;

  // Adjust panel views
  private final List<TextView> lookChips = new ArrayList<>();
  private final List<TextView> adjustParamChips = new ArrayList<>();
  private final TextView adjustParamLabel;
  private final SeekBar adjustSeekBar;
  private final TextView adjustValueLabel;

  private final Paint liveColorPaint = new Paint();

  private final ExecutorService thumbExecutor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "rosper-video-thumbs");
            t.setDaemon(true);
            return t;
          });
  private final ExecutorService exportExecutor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "rosper-video-export");
            t.setDaemon(true);
            return t;
          });
  private final AtomicBoolean thumbCancelled = new AtomicBoolean(false);
  private final AtomicBoolean exportCancelled = new AtomicBoolean(false);

  private ExoPlayer player;
  private Player.Listener playerListener;
  private int videoWidth;
  private int videoHeight;
  private float visualRotationDeg;
  private long playheadMs;
  private long lastScrubSeekUptimeMs;
  private int activeTab = TAB_TRIM;
  private int activeAdjustParam = ADJ_BRIGHTNESS;
  private VideoEdit.AspectPreset selectedAspect = VideoEdit.AspectPreset.FREE;
  private boolean hasAudioTrack = true;
  private boolean thumbsStarted;
  private boolean scrubbing;
  private boolean wasPlayingBeforeScrub;
  private boolean wasPlayingBeforePause;
  private boolean paused;
  private boolean saving;
  private boolean savingFrame;
  private volatile boolean closed;
  private boolean forceClosed;
  private boolean entryAnimating;
  private boolean exitAnimating;
  private boolean rotateAnimating;
  private boolean tabAnimating;
  private int tabAnimGen;
  private boolean chromeLockHeld;
  private boolean scrubLockHeld;
  private boolean tickerRunning;
  private boolean suppressSliderCallback;
  private android.app.Dialog discardDialog;

  private final Runnable playheadTick =
      new Runnable() {
        @Override
        public void run() {
          tickerRunning = false;
          if (closed || forceClosed || paused || scrubbing || player == null) return;
          if (!player.isPlaying()) return;
          long pos = Math.max(0L, player.getCurrentPosition());
          if (edit.durationMs > 0L
              && pos >= Math.max(edit.startMs, edit.endMs - END_LOOP_MARGIN_MS)) {
            player.seekTo(edit.startMs);
            playheadMs = edit.startMs;
          } else if (pos < edit.startMs) {
            player.seekTo(edit.startMs);
            playheadMs = edit.startMs;
          } else {
            playheadMs = pos;
          }
          applyLivePreviewAudioGain();
          timelineView.invalidate();
          updateTimeLabels();
          schedulePlayheadTick();
        }
      };

  @SuppressLint({"ClickableViewAccessibility", "SetTextI18n"})
  VideoEditor(MainActivity a, Library.Item item, Consumer<Uri> onSaved, Runnable onClosed) {
    this.a = a;
    this.item = item;
    this.onSaved = onSaved;
    this.onClosed = onClosed;

    surfaceColor = a.color(R.color.surface);
    surfaceContainerColor = a.color(R.color.surface_container);
    surfaceContainerHighColor = a.color(R.color.surface_container_high);
    tileColor = a.color(R.color.tile);
    inkColor = a.color(R.color.ink);
    mutedColor = a.color(R.color.muted);
    primaryColor = a.color(R.color.primary);
    onPrimaryColor = a.color(R.color.on_primary);
    selectedColor = a.color(R.color.selected);

    if (item != null && item.duration() > 0L) {
      edit.setDuration(item.duration());
    }

    view = new FrameLayout(a);
    view.setBackgroundColor(surfaceColor);
    view.setClickable(true);
    DisplayRefresh.requestHighFrameRate(view);

    LinearLayout rootCol = Ui.column(a);
    view.addView(rootCol, -1, -1);

    // 1. Fixed-height top toolbar (56dp)
    toolbar = Ui.row(a);
    toolbar.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(toolbar, 4, 4, 10, 4);
    toolbar.addView(
        Ui.icon(a, R.drawable.ic_back, "Close editor", inkColor, this::handleBack),
        a.dp(44),
        a.dp(44));
    TextView title = Ui.label(a, "Edit video", 19, inkColor);
    title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    Ui.pad(title, 4, 0, 4, 0);
    toolbar.addView(title, Ui.weight());

    resetButton =
        new MaterialButton(
            a, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
    resetButton.setText(R.string.editor_reset);
    resetButton.setMinimumWidth(0);
    resetButton.setMinWidth(0);
    resetButton.setPadding(a.dp(10), 0, a.dp(10), 0);
    resetButton.setStrokeColor(ColorStateList.valueOf(mutedColor));
    resetButton.setTextColor(inkColor);
    resetButton.setOnClickListener(v -> resetAllEdits());
    var resetLp = new LinearLayout.LayoutParams(-2, a.dp(36));
    resetLp.setMargins(a.dp(4), 0, a.dp(6), 0);
    toolbar.addView(resetButton, resetLp);

    saveButton = Ui.button(a, a.getString(R.string.editor_save_copy), this::saveCopy);
    saveButton.setBackgroundTintList(ColorStateList.valueOf(primaryColor));
    saveButton.setTextColor(onPrimaryColor);
    toolbar.addView(saveButton, -2, -2);
    rootCol.addView(toolbar, -1, a.dp(56));

    // 2. Flex preview stage (takes all remaining vertical height, ~60-66% of screen)
    previewWrap = new FrameLayout(a);
    previewWrap.setClipChildren(true);
    previewWrap.setClipToPadding(true);
    GradientDrawable stageBg = Ui.shape(0xFF141110, a.dp(20));
    previewWrap.setBackground(stageBg);
    previewWrap.setClipToOutline(true);
    previewWrap.setOnClickListener(v -> togglePlayPause(true));

    textureView = new TextureView(a);
    DisplayRefresh.requestHighFrameRate(textureView);
    previewWrap.addView(textureView, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

    cropOverlayView = new CropOverlayView(a);
    DisplayRefresh.requestHighFrameRate(cropOverlayView);
    previewWrap.addView(cropOverlayView, new FrameLayout.LayoutParams(-1, -1));

    previewWrap.addOnLayoutChangeListener(
        (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
          if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
            layoutTextureForVideo(false);
          }
        });

    centerPlayPulse = new ImageView(a);
    centerPlayPulse.setImageResource(R.drawable.ic_video_play);
    centerPlayPulse.setImageTintList(ColorStateList.valueOf(0xFFFFFFFF));
    centerPlayPulse.setBackground(Ui.shape(0x88221C18, a.dp(28)));
    Ui.pad(centerPlayPulse, 14, 14, 14, 14);
    centerPlayPulse.setAlpha(0f);
    centerPlayPulse.setVisibility(View.GONE);
    centerPlayPulse.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    previewWrap.addView(
        centerPlayPulse, new FrameLayout.LayoutParams(a.dp(56), a.dp(56), Gravity.CENTER));

    summaryBadge = Ui.label(a, "", 11, 0xFFFFFFFF);
    summaryBadge.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    summaryBadge.setBackground(Ui.shape(0x99221C18, a.dp(10)));
    Ui.pad(summaryBadge, 10, 4, 10, 4);
    summaryBadge.setVisibility(View.GONE);
    summaryBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    var badgeLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
    badgeLp.setMargins(a.dp(12), a.dp(12), 0, 0);
    previewWrap.addView(summaryBadge, badgeLp);

    // Non-blocking export progress card
    exportCard = Ui.column(a);
    exportCard.setBackground(Ui.shape(0xEB221C18, a.dp(16)));
    Ui.pad(exportCard, 14, 12, 14, 12);
    exportCard.setVisibility(View.GONE);
    exportCard.setClickable(true);

    LinearLayout exportHeader = Ui.row(a);
    LinearLayout exportTexts = Ui.column(a);
    exportStatusLabel = Ui.label(a, a.getString(R.string.editor_saving), 13, 0xFFFFFFFF);
    exportStatusLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    exportModeLabel = Ui.label(a, "", 11, 0xCCFFFFFF);
    exportTexts.addView(exportStatusLabel, -1, -2);
    exportTexts.addView(exportModeLabel, -1, -2);
    exportHeader.addView(exportTexts, Ui.weight());

    TextView cancelExportBtn = Ui.label(a, "Cancel", 13, 0xFFFFDBC5);
    cancelExportBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    Ui.pad(cancelExportBtn, 10, 6, 4, 6);
    cancelExportBtn.setOnClickListener(v -> cancelExport());
    exportHeader.addView(cancelExportBtn, -2, -2);
    exportCard.addView(exportHeader, -1, -2);

    exportProgressBar = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
    exportProgressBar.setMax(100);
    exportProgressBar.setProgress(0);
    exportProgressBar.setProgressTintList(ColorStateList.valueOf(0xFFFFDBC5));
    exportProgressBar.setProgressBackgroundTintList(ColorStateList.valueOf(0x44FFFFFF));
    var progLp = new LinearLayout.LayoutParams(-1, a.dp(6));
    progLp.topMargin = a.dp(8);
    exportCard.addView(exportProgressBar, progLp);

    var exportCardLp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
    exportCardLp.setMargins(a.dp(14), 0, a.dp(14), a.dp(14));
    previewWrap.addView(exportCard, exportCardLp);

    var previewLp = new LinearLayout.LayoutParams(-1, 0, 1f);
    previewLp.setMargins(a.dp(12), a.dp(4), a.dp(12), a.dp(8));
    rootCol.addView(previewWrap, previewLp);

    // 3. Compact fixed-height studio dock (zero MATCH_PARENT children in WRAP_CONTENT!)
    bottomDock = Ui.column(a);
    bottomDock.setBackgroundColor(surfaceColor);
    Ui.pad(bottomDock, 12, 4, 12, 8);
    rootCol.addView(bottomDock, -1, -2);

    // Explicit fixed-height panel host (156dp)
    panelHost = new FrameLayout(a);
    bottomDock.addView(panelHost, new LinearLayout.LayoutParams(-1, a.dp(156)));

    // --- Panel 0: Trim + Save Frame ---
    LinearLayout trimPanel = Ui.column(a);
    trimPanel.setGravity(Gravity.CENTER_VERTICAL);
    LinearLayout timeRow = Ui.row(a);
    Ui.pad(timeRow, 2, 0, 2, 4);
    startTimeLabel = Ui.label(a, "0:00.0", 12, mutedColor);
    startTimeLabel.setFontFeatureSettings("tnum");
    trimInfoLabel = Ui.label(a, "0:00.0", 13, inkColor);
    trimInfoLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    trimInfoLabel.setFontFeatureSettings("tnum");
    trimInfoLabel.setGravity(Gravity.CENTER);
    endTimeLabel = Ui.label(a, "0:00.0", 12, mutedColor);
    endTimeLabel.setFontFeatureSettings("tnum");
    endTimeLabel.setGravity(Gravity.END);
    timeRow.addView(startTimeLabel, -2, -2);
    timeRow.addView(trimInfoLabel, Ui.weight());
    timeRow.addView(endTimeLabel, -2, -2);
    trimPanel.addView(timeRow, -1, a.dp(22));

    timelineView = new TrimTimelineView(a);
    DisplayRefresh.requestHighFrameRate(timelineView);
    var tlLp = new LinearLayout.LayoutParams(-1, a.dp(64));
    tlLp.bottomMargin = a.dp(8);
    trimPanel.addView(timelineView, tlLp);

    LinearLayout trimToolsRow = Ui.row(a);
    trimToolsRow.setGravity(Gravity.CENTER_VERTICAL);
    trimPlayButton = makePlayCircleButton();
    var tpLp = new LinearLayout.LayoutParams(a.dp(40), a.dp(40));
    tpLp.rightMargin = a.dp(8);
    trimToolsRow.addView(trimPlayButton, tpLp);

    HorizontalScrollView trimNudgeScroll = new HorizontalScrollView(a);
    trimNudgeScroll.setHorizontalScrollBarEnabled(false);
    LinearLayout trimNudgeRow = Ui.row(a);
    trimNudgeRow.addView(
        makeCompactPill("Start -0.1s", () -> nudgeTrimStart(-NUDGE_STEP_MS)),
        marginEnd(a.dp(6), a.dp(34)));
    trimNudgeRow.addView(
        makeCompactPill("Start +0.1s", () -> nudgeTrimStart(NUDGE_STEP_MS)),
        marginEnd(a.dp(6), a.dp(34)));
    trimNudgeRow.addView(
        makeCompactPill("End -0.1s", () -> nudgeTrimEnd(-NUDGE_STEP_MS)),
        marginEnd(a.dp(6), a.dp(34)));
    trimNudgeRow.addView(
        makeCompactPill("End +0.1s", () -> nudgeTrimEnd(NUDGE_STEP_MS)),
        marginEnd(a.dp(6), a.dp(34)));
    saveFrameButton = makeCompactPill("Save frame", this::saveCurrentFrame);
    saveFrameButton.setBackground(Ui.shape(selectedColor, a.dp(17)));
    saveFrameButton.setTextColor(primaryColor);
    trimNudgeRow.addView(saveFrameButton, new LinearLayout.LayoutParams(-2, a.dp(34)));
    trimNudgeScroll.addView(trimNudgeRow, -2, a.dp(36));
    trimToolsRow.addView(trimNudgeScroll, new LinearLayout.LayoutParams(0, a.dp(38), 1f));
    trimPanel.addView(trimToolsRow, -1, a.dp(42));
    panels[TAB_TRIM] = trimPanel;

    // --- Panel 1: Speed ---
    LinearLayout speedPanel = Ui.column(a);
    speedPanel.setGravity(Gravity.CENTER_VERTICAL);
    LinearLayout speedTop = Ui.row(a);
    speedPlayButton = makePlayCircleButton();
    var spLp = new LinearLayout.LayoutParams(a.dp(40), a.dp(40));
    spLp.rightMargin = a.dp(10);
    speedTop.addView(speedPlayButton, spLp);
    LinearLayout speedHeaderCol = Ui.column(a);
    speedReadoutLabel = Ui.label(a, "Speed 1×", 14, inkColor);
    speedReadoutLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    speedReadoutLabel.setFontFeatureSettings("tnum");
    speedHintLabel = Ui.label(a, "Normal playback speed", 12, mutedColor);
    speedHeaderCol.addView(speedReadoutLabel, -1, -2);
    speedHeaderCol.addView(speedHintLabel, -1, -2);
    speedTop.addView(speedHeaderCol, Ui.weight());
    var speedTopLp = new LinearLayout.LayoutParams(-1, a.dp(44));
    speedTopLp.bottomMargin = a.dp(12);
    speedPanel.addView(speedTop, speedTopLp);

    HorizontalScrollView speedScroll = new HorizontalScrollView(a);
    speedScroll.setHorizontalScrollBarEnabled(false);
    LinearLayout speedChipRow = Ui.row(a);
    for (float preset : VideoEdit.SPEED_PRESETS) {
      TextView chip = makeChoicePill(VideoEdit.formatSpeed(preset), () -> selectSpeed(preset));
      speedChips.add(chip);
      speedChipRow.addView(chip, marginEnd(a.dp(8), a.dp(40)));
    }
    speedScroll.addView(speedChipRow, -2, a.dp(42));
    speedPanel.addView(speedScroll, -1, a.dp(44));
    panels[TAB_SPEED] = speedPanel;

    // --- Panel 2: Transform (Rotate, Flip H/V, Aspect Crop) ---
    LinearLayout transformPanel = Ui.column(a);
    transformPanel.setGravity(Gravity.CENTER_VERTICAL);
    LinearLayout transformActions = Ui.row(a);
    rotateChip = buildIconChip(R.drawable.ic_rotate, a.getString(R.string.editor_rotate));
    rotateIcon = (ImageView) rotateChip.getChildAt(0);
    rotateLabel = (TextView) rotateChip.getChildAt(1);
    rotateChip.setOnClickListener(v -> rotate90());
    var rotLp = new LinearLayout.LayoutParams(0, a.dp(42), 1f);
    rotLp.rightMargin = a.dp(6);
    transformActions.addView(rotateChip, rotLp);

    flipHChip = buildIconChip(R.drawable.ic_flip, a.getString(R.string.editor_flip_h));
    flipHIcon = (ImageView) flipHChip.getChildAt(0);
    flipHLabel = (TextView) flipHChip.getChildAt(1);
    flipHChip.setOnClickListener(v -> toggleFlipH());
    var fhLp = new LinearLayout.LayoutParams(0, a.dp(42), 1f);
    fhLp.rightMargin = a.dp(6);
    transformActions.addView(flipHChip, fhLp);

    flipVChip = buildIconChip(R.drawable.ic_flip, a.getString(R.string.editor_flip_v));
    flipVIcon = (ImageView) flipVChip.getChildAt(0);
    flipVIcon.setRotation(90f);
    flipVLabel = (TextView) flipVChip.getChildAt(1);
    flipVChip.setOnClickListener(v -> toggleFlipV());
    transformActions.addView(flipVChip, new LinearLayout.LayoutParams(0, a.dp(42), 1f));
    var taLp = new LinearLayout.LayoutParams(-1, a.dp(44));
    taLp.bottomMargin = a.dp(12);
    transformPanel.addView(transformActions, taLp);

    HorizontalScrollView aspectScroll = new HorizontalScrollView(a);
    aspectScroll.setHorizontalScrollBarEnabled(false);
    LinearLayout aspectRow = Ui.row(a);
    for (VideoEdit.AspectPreset preset : VideoEdit.AspectPreset.values()) {
      TextView chip = makeChoicePill(preset.label, () -> selectAspectPreset(preset));
      aspectChips.add(chip);
      aspectRow.addView(chip, marginEnd(a.dp(6), a.dp(36)));
    }
    aspectScroll.addView(aspectRow, -2, a.dp(38));
    transformPanel.addView(aspectScroll, -1, a.dp(40));
    panels[TAB_TRANSFORM] = transformPanel;

    // --- Panel 3: Audio (Mute, Volume 0-200%, Fade In/Out) ---
    LinearLayout audioPanel = Ui.column(a);
    audioPanel.setGravity(Gravity.CENTER_VERTICAL);
    LinearLayout audioToggleRow = Ui.row(a);
    muteChip = buildIconChip(R.drawable.ic_volume_on, "Audio");
    muteIcon = (ImageView) muteChip.getChildAt(0);
    muteLabel = (TextView) muteChip.getChildAt(1);
    muteChip.setOnClickListener(v -> toggleMute());
    var mLp = new LinearLayout.LayoutParams(0, a.dp(42), 1.15f);
    mLp.rightMargin = a.dp(6);
    audioToggleRow.addView(muteChip, mLp);

    fadeInChip = makeChoicePill("Fade in", this::toggleFadeIn);
    var fiLp = new LinearLayout.LayoutParams(0, a.dp(42), 1f);
    fiLp.rightMargin = a.dp(6);
    audioToggleRow.addView(fadeInChip, fiLp);

    fadeOutChip = makeChoicePill("Fade out", this::toggleFadeOut);
    audioToggleRow.addView(fadeOutChip, new LinearLayout.LayoutParams(0, a.dp(42), 1f));
    var atLp = new LinearLayout.LayoutParams(-1, a.dp(44));
    atLp.bottomMargin = a.dp(12);
    audioPanel.addView(audioToggleRow, atLp);

    LinearLayout volRow = Ui.row(a);
    volRow.setGravity(Gravity.CENTER_VERTICAL);
    TextView volLabel = Ui.label(a, "Volume", 13, inkColor);
    volLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    volRow.addView(volLabel, new LinearLayout.LayoutParams(a.dp(58), -2));

    volumeBar = new SeekBar(a);
    volumeBar.setMax(200);
    volumeBar.setProgress(100);
    volumeBar.setProgressTintList(ColorStateList.valueOf(primaryColor));
    volumeBar.setThumbTintList(ColorStateList.valueOf(primaryColor));
    volumeBar.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          @Override
          public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
            if (!fromUser || suppressSliderCallback || closed || saving) return;
            edit.setVolume(progress / 100f);
            applyLivePreviewAudioGain();
            syncAudioPanel();
            updateToolbarAndSummary();
          }

          @Override
          public void onStartTrackingTouch(SeekBar seekBar) {
            setScrubRefreshLock(true);
          }

          @Override
          public void onStopTrackingTouch(SeekBar seekBar) {
            setScrubRefreshLock(false);
          }
        });
    volRow.addView(volumeBar, new LinearLayout.LayoutParams(0, a.dp(36), 1f));

    volumeValueLabel = Ui.label(a, "100%", 12, inkColor);
    volumeValueLabel.setFontFeatureSettings("tnum");
    volumeValueLabel.setGravity(Gravity.CENTER);
    volumeValueLabel.setBackground(Ui.shape(surfaceContainerHighColor, a.dp(12)));
    Ui.pad(volumeValueLabel, 8, 4, 8, 4);
    volumeValueLabel.setOnClickListener(
        v -> {
          if (closed || saving || !hasAudioTrack || edit.muted) return;
          edit.setVolume(1.0f);
          applyLivePreviewAudioGain();
          syncAllControls();
          a.haptic(volumeValueLabel, HapticFeedbackConstants.CLOCK_TICK);
        });
    var vvLp = new LinearLayout.LayoutParams(a.dp(52), a.dp(28));
    vvLp.leftMargin = a.dp(6);
    volRow.addView(volumeValueLabel, vvLp);
    audioPanel.addView(volRow, -1, a.dp(44));
    panels[TAB_AUDIO] = audioPanel;

    // --- Panel 4: Adjust (Look presets + Brightness / Contrast / Saturation) ---
    LinearLayout adjustPanel = Ui.column(a);
    adjustPanel.setGravity(Gravity.CENTER_VERTICAL);

    HorizontalScrollView lookScroll = new HorizontalScrollView(a);
    lookScroll.setHorizontalScrollBarEnabled(false);
    LinearLayout lookRow = Ui.row(a);
    for (VideoEdit.Look look : VideoEdit.Look.values()) {
      TextView chip = makeChoicePill(look.label, () -> selectLook(look));
      lookChips.add(chip);
      lookRow.addView(chip, marginEnd(a.dp(6), a.dp(34)));
    }
    lookScroll.addView(lookRow, -2, a.dp(36));
    var lookLp = new LinearLayout.LayoutParams(-1, a.dp(38));
    lookLp.bottomMargin = a.dp(8);
    adjustPanel.addView(lookScroll, lookLp);

    LinearLayout paramRow = Ui.row(a);
    for (int i = 0; i < ADJUST_LABELS.length; i++) {
      final int idx = i;
      TextView chip = makeChoicePill(ADJUST_LABELS[i], () -> selectAdjustParam(idx));
      adjustParamChips.add(chip);
      var lp = new LinearLayout.LayoutParams(0, a.dp(34), 1f);
      if (i < ADJUST_LABELS.length - 1) lp.rightMargin = a.dp(6);
      paramRow.addView(chip, lp);
    }
    var prLp = new LinearLayout.LayoutParams(-1, a.dp(36));
    prLp.bottomMargin = a.dp(8);
    adjustPanel.addView(paramRow, prLp);

    LinearLayout sliderRow = Ui.row(a);
    sliderRow.setGravity(Gravity.CENTER_VERTICAL);
    adjustParamLabel = Ui.label(a, ADJUST_LABELS[0], 12, inkColor);
    adjustParamLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    sliderRow.addView(adjustParamLabel, new LinearLayout.LayoutParams(a.dp(68), -2));

    adjustSeekBar = new SeekBar(a);
    adjustSeekBar.setMin(-100);
    adjustSeekBar.setMax(100);
    adjustSeekBar.setProgress(0);
    adjustSeekBar.setProgressTintList(ColorStateList.valueOf(primaryColor));
    adjustSeekBar.setThumbTintList(ColorStateList.valueOf(primaryColor));
    adjustSeekBar.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          private int lastProgress;

          @Override
          public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
            if (!fromUser || suppressSliderCallback || closed || saving) return;
            if ((lastProgress < 0 && progress >= 0) || (lastProgress > 0 && progress <= 0)) {
              a.haptic(seekBar, HapticFeedbackConstants.CLOCK_TICK);
            }
            lastProgress = progress;
            setActiveAdjustValue(progress / 100f);
            applyLiveColorFilter();
            syncAdjustPanel();
            updateToolbarAndSummary();
          }

          @Override
          public void onStartTrackingTouch(SeekBar seekBar) {
            lastProgress = seekBar.getProgress();
            setScrubRefreshLock(true);
          }

          @Override
          public void onStopTrackingTouch(SeekBar seekBar) {
            setScrubRefreshLock(false);
          }
        });
    sliderRow.addView(adjustSeekBar, new LinearLayout.LayoutParams(0, a.dp(36), 1f));

    adjustValueLabel = Ui.label(a, "0", 12, inkColor);
    adjustValueLabel.setFontFeatureSettings("tnum");
    adjustValueLabel.setGravity(Gravity.CENTER);
    adjustValueLabel.setBackground(Ui.shape(surfaceContainerHighColor, a.dp(12)));
    Ui.pad(adjustValueLabel, 8, 4, 8, 4);
    adjustValueLabel.setOnClickListener(
        v -> {
          if (closed || saving) return;
          setActiveAdjustValue(0f);
          applyLiveColorFilter();
          syncAllControls();
          a.haptic(adjustValueLabel, HapticFeedbackConstants.CLOCK_TICK);
        });
    var avLp = new LinearLayout.LayoutParams(a.dp(46), a.dp(28));
    avLp.leftMargin = a.dp(6);
    sliderRow.addView(adjustValueLabel, avLp);
    adjustPanel.addView(sliderRow, -1, a.dp(40));
    panels[TAB_ADJUST] = adjustPanel;

    for (int i = 0; i < panels.length; i++) {
      panels[i].setVisibility(i == TAB_TRIM ? View.VISIBLE : View.GONE);
      panelHost.addView(panels[i], new FrameLayout.LayoutParams(-1, -1));
    }

    // Explicit fixed-height bottom tab bar (46dp, zero MATCH_PARENT height trap!)
    LinearLayout tabRow = Ui.row(a);
    tabRow.setGravity(Gravity.CENTER);
    tabRow.setBackground(Ui.shape(surfaceContainerColor, a.dp(23)));
    Ui.pad(tabRow, 4, 4, 4, 4);
    for (int i = 0; i < TAB_LABELS.length; i++) {
      final int tabIdx = i;
      TextView tab = Ui.label(a, TAB_LABELS[i], 12, inkColor);
      tab.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
      tab.setGravity(Gravity.CENTER);
      tab.setSingleLine(true);
      tab.setOnClickListener(
          v -> {
            selectTab(tabIdx);
            a.haptic(tab, HapticFeedbackConstants.CLOCK_TICK);
          });
      tabViews[i] = tab;
      tabRow.addView(tab, new LinearLayout.LayoutParams(0, a.dp(38), 1f));
    }
    var tabRowLp = new LinearLayout.LayoutParams(-1, a.dp(46));
    tabRowLp.topMargin = a.dp(6);
    bottomDock.addView(tabRow, tabRowLp);

    syncAllControls();
    updateTabBarVisuals();
    initPlayer();
    probeMetadataAndLoadFilmstrip();
    animateIn();
  }

  private ImageButton makePlayCircleButton() {
    ImageButton btn =
        Ui.icon(
            a,
            R.drawable.ic_video_play,
            "Play",
            onPrimaryColor,
            () -> togglePlayPause(false));
    btn.setBackground(Ui.shape(primaryColor, a.dp(20)));
    return btn;
  }

  private TextView makeCompactPill(String label, Runnable click) {
    TextView tv = Ui.label(a, label, 12, inkColor);
    tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    tv.setGravity(Gravity.CENTER);
    tv.setSingleLine(true);
    tv.setBackground(Ui.shape(surfaceContainerColor, a.dp(17)));
    Ui.pad(tv, 12, 0, 12, 0);
    tv.setOnClickListener(v -> click.run());
    return tv;
  }

  private TextView makeChoicePill(String label, Runnable click) {
    TextView tv = Ui.label(a, label, 12, inkColor);
    tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    tv.setGravity(Gravity.CENTER);
    tv.setSingleLine(true);
    tv.setBackground(Ui.shape(surfaceContainerColor, a.dp(18)));
    Ui.pad(tv, 14, 0, 14, 0);
    tv.setOnClickListener(v -> click.run());
    return tv;
  }

  private LinearLayout buildIconChip(int iconRes, String text) {
    LinearLayout chip = Ui.row(a);
    chip.setGravity(Gravity.CENTER);
    chip.setBackground(Ui.shape(surfaceContainerColor, a.dp(21)));
    Ui.pad(chip, 10, 0, 10, 0);
    ImageView iv = new ImageView(a);
    iv.setImageResource(iconRes);
    iv.setImageTintList(ColorStateList.valueOf(inkColor));
    var iconLp = new LinearLayout.LayoutParams(a.dp(18), a.dp(18));
    iconLp.rightMargin = a.dp(6);
    chip.addView(iv, iconLp);
    TextView tv = Ui.label(a, text, 12, inkColor);
    tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    tv.setSingleLine(true);
    chip.addView(tv, -2, -2);
    return chip;
  }

  private LinearLayout.LayoutParams marginEnd(int rightPx, int heightPx) {
    var lp = new LinearLayout.LayoutParams(-2, heightPx);
    lp.rightMargin = rightPx;
    return lp;
  }

  void insets(Insets safeArea) {
    if (safeArea == null) return;
    view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom);
  }

  void handleBack() {
    if (closed || forceClosed) return;
    if (saving) {
      cancelExport();
      return;
    }
    if (!edit.hasEdits()) {
      closeAnimated();
      return;
    }
    if (discardDialog != null && discardDialog.isShowing()) return;
    discardDialog =
        new MaterialAlertDialogBuilder(a)
            .setTitle(R.string.editor_discard_title)
            .setMessage(R.string.editor_discard_message)
            .setNegativeButton(R.string.editor_keep_editing, null)
            .setPositiveButton(
                R.string.editor_discard,
                (d, w) -> {
                  discardDialog = null;
                  closeAnimated();
                })
            .setOnDismissListener(
                d -> {
                  if (discardDialog == d) discardDialog = null;
                })
            .show();
  }

  void pause() {
    if (closed || forceClosed) return;
    paused = true;
    stopPlayheadTick();
    if (player != null) {
      wasPlayingBeforePause = player.isPlaying();
      player.setPlayWhenReady(false);
    } else {
      wasPlayingBeforePause = false;
    }
    releaseAllRefreshLocks();
    updatePlayPauseIcons();
  }

  void resume() {
    if (closed || forceClosed) return;
    paused = false;
    if (player != null && !saving && wasPlayingBeforePause) {
      if (playheadMs >= edit.endMs - END_LOOP_MARGIN_MS || playheadMs < edit.startMs) {
        playheadMs = edit.startMs;
        player.seekTo(edit.startMs);
      }
      player.setPlayWhenReady(true);
      schedulePlayheadTick();
    }
    updatePlayPauseIcons();
  }

  void close() {
    forceClosed = true;
    closed = true;
    thumbCancelled.set(true);
    exportCancelled.set(true);
    stopPlayheadTick();
    main.removeCallbacksAndMessages(null);
    if (discardDialog != null && discardDialog.isShowing()) {
      discardDialog.dismiss();
    }
    discardDialog = null;
    cancelViewAnimations();
    releaseAllRefreshLocks();
    releasePlayer();
    thumbExecutor.shutdownNow();
    exportExecutor.shutdownNow();
    timelineView.disposeBitmaps();
  }

  private void closeAnimated() {
    if (closed) return;
    closed = true;
    thumbCancelled.set(true);
    exportCancelled.set(true);
    stopPlayheadTick();
    if (player != null) {
      player.setPlayWhenReady(false);
    }
    animateOut(
        () -> {
          releasePlayer();
          thumbExecutor.shutdownNow();
          exportExecutor.shutdownNow();
          timelineView.disposeBitmaps();
          if (onClosed != null) onClosed.run();
        });
  }

  private void selectTab(int nextTab) {
    if (closed || nextTab < 0 || nextTab >= panels.length || nextTab == activeTab) return;
    int prevTab = activeTab;
    activeTab = nextTab;
    updateTabBarVisuals();
    cropOverlayView.invalidate();

    View outPanel = panels[prevTab];
    View inPanel = panels[nextTab];
    int dir = nextTab > prevTab ? 1 : -1;
    final int gen = ++tabAnimGen;

    for (View p : panels) {
      p.animate().setListener(null).setUpdateListener(null).cancel();
      if (p != outPanel && p != inPanel) {
        p.setVisibility(View.GONE);
        p.setAlpha(1f);
        p.setTranslationX(0f);
      }
    }

    int dur = a.settings.duration(200);
    if (dur <= 0) {
      outPanel.setVisibility(View.GONE);
      outPanel.setAlpha(1f);
      outPanel.setTranslationX(0f);
      inPanel.setVisibility(View.VISIBLE);
      inPanel.setAlpha(1f);
      inPanel.setTranslationX(0f);
      tabAnimating = false;
      updateChromeRefreshLock();
      return;
    }

    float shift = a.dp(22) * dir;
    tabAnimating = true;
    updateChromeRefreshLock();

    outPanel
        .animate()
        .alpha(0f)
        .translationX(-shift * 0.6f)
        .setDuration(Math.max(80, dur * 3 / 4))
        .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
        .withEndAction(
            () -> {
              if (tabAnimGen == gen && activeTab != prevTab) {
                outPanel.setVisibility(View.GONE);
                outPanel.setAlpha(1f);
                outPanel.setTranslationX(0f);
              }
            })
        .start();

    inPanel.setVisibility(View.VISIBLE);
    inPanel.setAlpha(0f);
    inPanel.setTranslationX(shift);
    inPanel
        .animate()
        .alpha(1f)
        .translationX(0f)
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_DECELERATE)
        .setUpdateListener(v -> pulseChromeRefreshLock())
        .setListener(
            new AnimatorListenerAdapter() {
              @Override
              public void onAnimationEnd(Animator animation) {
                inPanel.animate().setListener(null).setUpdateListener(null);
                if (tabAnimGen == gen) {
                  tabAnimating = false;
                  updateChromeRefreshLock();
                }
              }
            })
        .start();
  }

  private void updateTabBarVisuals() {
    for (int i = 0; i < tabViews.length; i++) {
      boolean sel = i == activeTab;
      TextView tv = tabViews[i];
      tv.setBackground(sel ? Ui.shape(selectedColor, a.dp(19)) : null);
      tv.setTextColor(sel ? primaryColor : mutedColor);
    }
  }

  private void initPlayer() {
    if (item == null || item.uri() == null) return;
    ExoPlayer p = new ExoPlayer.Builder(a).build();
    p.setRepeatMode(Player.REPEAT_MODE_OFF);
    p.setSeekParameters(SeekParameters.EXACT);
    p.setVideoTextureView(textureView);
    playerListener =
        new Player.Listener() {
          @Override
          public void onPlaybackStateChanged(int playbackState) {
            if (closed || forceClosed || player == null) return;
            if (playbackState == Player.STATE_READY) {
              long dur = player.getDuration();
              if (dur > 0L && (edit.durationMs <= 0L || Math.abs(dur - edit.durationMs) > 200L)) {
                edit.setDuration(dur);
                playheadMs = Math.max(edit.startMs, Math.min(edit.endMs, playheadMs));
                syncAllControls();
                startFilmstripLoadIfReady();
              }
            } else if (playbackState == Player.STATE_ENDED) {
              if (!scrubbing && !saving && !paused && edit.durationMs > 0L) {
                playheadMs = edit.startMs;
                player.seekTo(edit.startMs);
                player.play();
                schedulePlayheadTick();
              }
            }
            updatePlayPauseIcons();
          }

          @Override
          public void onIsPlayingChanged(boolean isPlaying) {
            if (closed || forceClosed) return;
            updatePlayPauseIcons();
            if (isPlaying && !scrubbing && !paused) {
              schedulePlayheadTick();
            } else {
              stopPlayheadTick();
            }
          }

          @Override
          public void onVideoSizeChanged(VideoSize size) {
            if (closed || forceClosed || size == null) return;
            if (size.width > 0 && size.height > 0) {
              videoWidth = Math.round(size.width * size.pixelWidthHeightRatio);
              videoHeight = size.height;
              layoutTextureForVideo(false);
            }
          }

          @Override
          public void onPlayerError(PlaybackException error) {
            if (closed || forceClosed) return;
            stopPlayheadTick();
            updatePlayPauseIcons();
            a.toast("Couldn’t preview video");
          }
        };
    p.addListener(playerListener);
    p.setMediaItem(MediaItem.fromUri(item.uri()));
    p.prepare();
    p.setPlayWhenReady(true);
    player = p;
  }

  private void releasePlayer() {
    ExoPlayer p = player;
    player = null;
    if (p != null) {
      if (playerListener != null) {
        p.removeListener(playerListener);
        playerListener = null;
      }
      p.setVideoTextureView(null);
      p.release();
    }
  }

  private void probeMetadataAndLoadFilmstrip() {
    if (item == null || item.uri() == null || closed) return;
    final Context appCtx = a.getApplicationContext();
    final Uri uri = item.uri();
    try {
      thumbExecutor.execute(
          () -> {
            if (closed || thumbCancelled.get()) return;
            long probedDur = 0L;
            boolean audioPresent = true;
            try (MediaMetadataRetriever mmr = new MediaMetadataRetriever()) {
              mmr.setDataSource(appCtx, uri);
              String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
              if (durStr != null) {
                try {
                  probedDur = Long.parseLong(durStr.trim());
                } catch (NumberFormatException ignored) {
                }
              }
              String hasAudioStr =
                  mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO);
              audioPresent = "yes".equalsIgnoreCase(hasAudioStr);
            } catch (IOException | RuntimeException ignored) {
            }
            if (closed || thumbCancelled.get()) return;
            final long finalDur = probedDur;
            final boolean finalHasAudio = audioPresent;
            main.post(
                () -> {
                  if (closed || forceClosed || a.isDestroyed()) return;
                  hasAudioTrack = finalHasAudio;
                  if (!hasAudioTrack) {
                    edit.setMuted(false);
                    edit.setVolume(1.0f);
                    edit.fadeIn = false;
                    edit.fadeOut = false;
                  }
                  if (finalDur > 0L && edit.durationMs <= 0L) {
                    edit.setDuration(finalDur);
                  }
                  syncAllControls();
                  startFilmstripLoadIfReady();
                });
          });
    } catch (RejectedExecutionException ignored) {
    }
  }

  private void startFilmstripLoadIfReady() {
    if (thumbsStarted || closed || thumbCancelled.get() || edit.durationMs <= 0L) return;
    if (item == null || item.uri() == null) return;
    thumbsStarted = true;
    final Context appCtx = a.getApplicationContext();
    final Uri uri = item.uri();
    final long durationUs = edit.durationMs * 1000L;
    final int thumbH = Math.max(72, Math.min(160, a.dp(60)));
    final int thumbW = Math.max(72, Math.min(180, a.dp(68)));
    final long[] timestamps = VideoEdit.filmstripTimestampsUs(durationUs, FILMSTRIP_SLOTS);
    try {
      thumbExecutor.execute(
          () -> {
            if (closed || thumbCancelled.get()) return;
            try (MediaMetadataRetriever mmr = new MediaMetadataRetriever()) {
              mmr.setDataSource(appCtx, uri);
              for (int i = 0; i < timestamps.length; i++) {
                if (closed || thumbCancelled.get()) return;
                Bitmap frame = null;
                try {
                  frame =
                      mmr.getScaledFrameAtTime(
                          timestamps[i],
                          MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                          thumbW,
                          thumbH);
                } catch (RuntimeException | OutOfMemoryError ignored) {
                }
                if (frame == null) continue;
                if (closed || thumbCancelled.get()) {
                  frame.recycle();
                  return;
                }
                final int slot = i;
                final Bitmap ready = frame;
                main.post(
                    () -> {
                      if (closed || forceClosed || a.isDestroyed()) {
                        if (!ready.isRecycled()) ready.recycle();
                        return;
                      }
                      timelineView.setThumbnail(slot, ready);
                    });
              }
            } catch (IOException | RuntimeException ignored) {
            }
          });
    } catch (RejectedExecutionException ignored) {
    }
  }

  private void layoutTextureForVideo(boolean animateTransform) {
    int pw = previewWrap.getWidth();
    int ph = previewWrap.getHeight();
    if (pw <= 0 || ph <= 0 || videoWidth <= 0 || videoHeight <= 0) return;
    float baseScale = Math.min((float) pw / videoWidth, (float) ph / videoHeight);
    int fittedW = Math.max(1, Math.round(videoWidth * baseScale));
    int fittedH = Math.max(1, Math.round(videoHeight * baseScale));
    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) textureView.getLayoutParams();
    if (lp.width != fittedW || lp.height != fittedH) {
      lp.width = fittedW;
      lp.height = fittedH;
      lp.gravity = Gravity.CENTER;
      textureView.setLayoutParams(lp);
    }
    float fitScale =
        VideoEdit.computeRotatedFitScale(pw, ph, videoWidth, videoHeight, edit.rotationDegrees);
    float[] scaleXY =
        VideoEdit.computePreviewScaleXY(
            fitScale, edit.rotationDegrees, edit.flipHorizontal, edit.flipVertical);

    // Update crop overlay display rect in screen coordinates
    boolean swapped = edit.rotationDegrees % 180 != 0;
    float visW = swapped ? (fittedH * fitScale) : fittedW;
    float visH = swapped ? (fittedW * fitScale) : fittedH;
    float cx = pw * 0.5f;
    float cy = ph * 0.5f;
    cropOverlayView.setVideoRect(cx - visW * 0.5f, cy - visH * 0.5f, cx + visW * 0.5f, cy + visH * 0.5f);

    textureView.animate().setListener(null).setUpdateListener(null).cancel();
    int dur = animateTransform ? a.settings.duration(200) : 0;
    if (dur <= 0) {
      rotateAnimating = false;
      textureView.setRotation(visualRotationDeg);
      textureView.setScaleX(scaleXY[0]);
      textureView.setScaleY(scaleXY[1]);
      updateChromeRefreshLock();
      return;
    }
    rotateAnimating = true;
    updateChromeRefreshLock();
    textureView
        .animate()
        .rotation(visualRotationDeg)
        .scaleX(scaleXY[0])
        .scaleY(scaleXY[1])
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED)
        .setUpdateListener(v -> pulseChromeRefreshLock())
        .setListener(
            new AnimatorListenerAdapter() {
              @Override
              public void onAnimationEnd(Animator animation) {
                textureView.animate().setListener(null).setUpdateListener(null);
                rotateAnimating = false;
                updateChromeRefreshLock();
              }
            })
        .start();
  }

  private void applyLiveColorFilter() {
    if (!edit.hasColorEdits()) {
      textureView.setLayerPaint(null);
      return;
    }
    ColorMatrix cm =
        new ColorMatrix(
            VideoEdit.buildColorMatrixValues(
                edit.brightness, edit.contrast, edit.saturation, edit.look));
    liveColorPaint.setColorFilter(new ColorMatrixColorFilter(cm));
    textureView.setLayerPaint(liveColorPaint);
  }

  private void applyLivePreviewAudioGain() {
    if (player == null) return;
    if (edit.muted || !hasAudioTrack) {
      player.setVolume(0f);
      return;
    }
    long trimmedDurUs = Math.max(1_000L, edit.trimmedDurationMs() * 1000L);
    long elapsedUs = Math.max(0L, (playheadMs - edit.startMs) * 1000L);
    float outDurUs = VideoEdit.scaleTimestampForSpeedUs(trimmedDurUs, edit.speed);
    long outTimeUs = VideoEdit.scaleTimestampForSpeedUs(elapsedUs, edit.speed);
    float gain =
        VideoEdit.computeAudioGainAtUs(
            outTimeUs, Math.max(1L, (long) outDurUs), edit.volume, edit.fadeIn, edit.fadeOut);
    player.setVolume(Math.max(0f, Math.min(1f, gain)));
  }

  private void togglePlayPause(boolean showPulse) {
    if (closed || saving || player == null) return;
    boolean willPlay = !player.isPlaying();
    if (willPlay) {
      if (edit.durationMs > 0L
          && (playheadMs >= edit.endMs - END_LOOP_MARGIN_MS || playheadMs < edit.startMs)) {
        playheadMs = edit.startMs;
        player.seekTo(edit.startMs);
      }
      player.setSeekParameters(SeekParameters.EXACT);
      applyLivePreviewAudioGain();
      player.play();
      schedulePlayheadTick();
    } else {
      player.pause();
      stopPlayheadTick();
    }
    a.haptic(trimPlayButton, HapticFeedbackConstants.CLOCK_TICK);
    updatePlayPauseIcons();
    if (showPulse) {
      pulseCenterPlayIcon(willPlay);
    }
  }

  private void pulseCenterPlayIcon(boolean playing) {
    centerPlayPulse.animate().cancel();
    centerPlayPulse.setImageResource(
        playing ? R.drawable.ic_video_play : R.drawable.ic_video_pause);
    int dur = a.settings.duration(280);
    if (dur <= 0) {
      centerPlayPulse.setVisibility(View.GONE);
      return;
    }
    centerPlayPulse.setVisibility(View.VISIBLE);
    centerPlayPulse.setAlpha(0.92f);
    centerPlayPulse.setScaleX(0.86f);
    centerPlayPulse.setScaleY(0.86f);
    centerPlayPulse
        .animate()
        .alpha(0f)
        .scaleX(1.16f)
        .scaleY(1.16f)
        .setDuration(dur)
        .setInterpolator(Motion.DECELERATE)
        .withEndAction(() -> centerPlayPulse.setVisibility(View.GONE))
        .start();
  }

  private void nudgeTrimStart(long deltaMs) {
    if (closed || saving || edit.durationMs <= 0L) return;
    edit.nudgeStartMs(deltaMs);
    seekPreview(edit.startMs, true);
    syncAllControls();
    a.haptic(timelineView, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void nudgeTrimEnd(long deltaMs) {
    if (closed || saving || edit.durationMs <= 0L) return;
    edit.nudgeEndMs(deltaMs);
    seekPreview(edit.endMs, true);
    syncAllControls();
    a.haptic(timelineView, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void selectSpeed(float speed) {
    if (closed || saving) return;
    edit.setSpeed(speed);
    if (player != null) {
      player.setPlaybackSpeed(edit.speed);
    }
    syncAllControls();
    a.haptic(speedPlayButton, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void rotate90() {
    if (closed || saving) return;
    edit.rotate90();
    visualRotationDeg += 90f;
    if (selectedAspect != VideoEdit.AspectPreset.FREE
        && selectedAspect != VideoEdit.AspectPreset.ORIGINAL) {
      edit.applyAspectPreset(currentOrientedAspect(), selectedAspect);
    }
    layoutTextureForVideo(true);
    syncAllControls();
    a.haptic(rotateChip, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void toggleFlipH() {
    if (closed || saving) return;
    edit.toggleFlipHorizontal();
    layoutTextureForVideo(true);
    syncAllControls();
    a.haptic(flipHChip, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void toggleFlipV() {
    if (closed || saving) return;
    edit.toggleFlipVertical();
    layoutTextureForVideo(true);
    syncAllControls();
    a.haptic(flipVChip, HapticFeedbackConstants.CLOCK_TICK);
  }

  private float currentOrientedAspect() {
    if (videoWidth <= 0 || videoHeight <= 0) return 16f / 9f;
    boolean swapped = edit.rotationDegrees % 180 != 0;
    float w = swapped ? videoHeight : videoWidth;
    float h = swapped ? videoWidth : videoHeight;
    return w / Math.max(1f, h);
  }

  private void selectAspectPreset(VideoEdit.AspectPreset preset) {
    if (closed || saving || preset == null) return;
    selectedAspect = preset;
    if (preset == VideoEdit.AspectPreset.ORIGINAL) {
      edit.setCropRect(0f, 0f, 1f, 1f);
    } else if (preset != VideoEdit.AspectPreset.FREE) {
      edit.applyAspectPreset(currentOrientedAspect(), preset);
    }
    cropOverlayView.invalidate();
    syncAllControls();
    a.haptic(cropOverlayView, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void toggleMute() {
    if (closed || saving || !hasAudioTrack) return;
    edit.toggleMuted();
    applyLivePreviewAudioGain();
    syncAllControls();
    a.haptic(muteChip, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void toggleFadeIn() {
    if (closed || saving || !hasAudioTrack || edit.muted) return;
    edit.toggleFadeIn();
    applyLivePreviewAudioGain();
    syncAllControls();
    a.haptic(fadeInChip, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void toggleFadeOut() {
    if (closed || saving || !hasAudioTrack || edit.muted) return;
    edit.toggleFadeOut();
    applyLivePreviewAudioGain();
    syncAllControls();
    a.haptic(fadeOutChip, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void selectLook(VideoEdit.Look look) {
    if (closed || saving || look == null) return;
    edit.setLook(look);
    applyLiveColorFilter();
    syncAllControls();
    a.haptic(adjustSeekBar, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void selectAdjustParam(int param) {
    if (closed || saving || param < 0 || param >= ADJUST_LABELS.length) return;
    activeAdjustParam = param;
    syncAdjustPanel();
    a.haptic(adjustSeekBar, HapticFeedbackConstants.CLOCK_TICK);
  }

  private float getActiveAdjustValue() {
    return switch (activeAdjustParam) {
      case ADJ_CONTRAST -> edit.contrast;
      case ADJ_SATURATION -> edit.saturation;
      default -> edit.brightness;
    };
  }

  private void setActiveAdjustValue(float v) {
    switch (activeAdjustParam) {
      case ADJ_CONTRAST -> edit.setContrast(v);
      case ADJ_SATURATION -> edit.setSaturation(v);
      default -> edit.setBrightness(v);
    }
  }

  private void resetAllEdits() {
    if (closed || saving || !edit.hasEdits()) return;
    boolean hadTransform =
        edit.rotationDegrees != 0 || edit.flipHorizontal || edit.flipVertical || edit.isCropped();
    edit.reset();
    selectedAspect = VideoEdit.AspectPreset.FREE;
    if (hadTransform) {
      visualRotationDeg = Math.round(visualRotationDeg / 360f) * 360f;
      layoutTextureForVideo(true);
    }
    applyLiveColorFilter();
    if (player != null) {
      player.setPlaybackSpeed(1.0f);
      applyLivePreviewAudioGain();
      playheadMs = 0L;
      player.seekTo(0L);
    }
    syncAllControls();
    cropOverlayView.invalidate();
    timelineView.invalidate();
    a.haptic(resetButton, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void saveCurrentFrame() {
    if (closed || saving || savingFrame || item == null || item.uri() == null) return;
    savingFrame = true;
    saveFrameButton.setEnabled(false);
    saveFrameButton.setAlpha(0.5f);
    final long targetMs =
        player != null ? Math.max(0L, player.getCurrentPosition()) : Math.max(0L, playheadMs);
    final VideoEdit snapshot = edit.copy();
    final Context appCtx = a.getApplicationContext();
    final Uri uri = item.uri();
    final String name = item.name();
    try {
      exportExecutor.execute(
          () -> {
            try {
              VideoEdit.saveFrameJpeg(appCtx, uri, name, targetMs, snapshot);
              main.post(
                  () -> {
                    savingFrame = false;
                    if (closed || forceClosed || a.isDestroyed()) return;
                    saveFrameButton.setEnabled(true);
                    saveFrameButton.setAlpha(1f);
                    a.hapticConfirm(saveFrameButton);
                    a.toast("Saved frame to Pictures/Rosper");
                  });
            } catch (Exception e) {
              main.post(
                  () -> {
                    savingFrame = false;
                    if (closed || forceClosed || a.isDestroyed()) return;
                    saveFrameButton.setEnabled(true);
                    saveFrameButton.setAlpha(1f);
                    a.toast("Couldn’t save frame");
                  });
            }
          });
    } catch (RejectedExecutionException ignored) {
      savingFrame = false;
      saveFrameButton.setEnabled(true);
      saveFrameButton.setAlpha(1f);
    }
  }

  @SuppressLint("SetTextI18n")
  private void saveCopy() {
    if (closed || saving || !edit.hasEdits() || item == null || item.uri() == null) return;
    saving = true;
    exportCancelled.set(false);
    if (player != null && player.isPlaying()) {
      player.pause();
      stopPlayheadTick();
    }
    final VideoEdit snapshot = edit.copy();
    saveButton.setText(R.string.editor_saving);
    exportStatusLabel.setText(R.string.editor_saving);
    exportModeLabel.setText(
        snapshot.needsTranscode() ? "Rendering video edits…" : "Fast lossless copy");
    exportProgressBar.setProgress(0);
    exportCard.setVisibility(View.VISIBLE);
    syncAllControls();

    final Context appCtx = a.getApplicationContext();
    final Uri sourceUri = item.uri();
    final String sourceName = item.name();

    try {
      exportExecutor.execute(
          () -> {
            try {
              Uri savedUri =
                  VideoEdit.export(
                      appCtx,
                      sourceUri,
                      sourceName,
                      snapshot,
                      exportCancelled,
                      pct ->
                          main.post(
                              () -> {
                                if (closed || forceClosed || !saving) return;
                                exportProgressBar.setProgress(pct);
                                exportStatusLabel.setText(
                                    String.format(Locale.US, "Saving copy… %d%%", pct));
                              }));
              main.post(
                  () -> {
                    saving = false;
                    exportCard.setVisibility(View.GONE);
                    if (closed || forceClosed || a.isDestroyed()) return;
                    if (savedUri == null) {
                      saveButton.setText(R.string.editor_save_copy);
                      syncAllControls();
                      a.toast("Export cancelled");
                      return;
                    }
                    closed = true;
                    thumbCancelled.set(true);
                    stopPlayheadTick();
                    a.hapticConfirm(saveButton);
                    animateOut(
                        () -> {
                          releasePlayer();
                          thumbExecutor.shutdownNow();
                          exportExecutor.shutdownNow();
                          timelineView.disposeBitmaps();
                          if (onSaved != null) onSaved.accept(savedUri);
                        });
                  });
            } catch (Exception e) {
              main.post(
                  () -> {
                    saving = false;
                    exportCard.setVisibility(View.GONE);
                    if (closed || forceClosed || a.isDestroyed()) return;
                    saveButton.setText(R.string.editor_save_copy);
                    syncAllControls();
                    a.toast(
                        String.format(
                            Locale.ROOT,
                            "Couldn’t save video%s",
                            e.getMessage() != null ? ": " + e.getMessage() : ""));
                  });
            }
          });
    } catch (RejectedExecutionException ignored) {
      saving = false;
      exportCard.setVisibility(View.GONE);
      saveButton.setText(R.string.editor_save_copy);
      syncAllControls();
    }
  }

  @SuppressLint("SetTextI18n")
  private void cancelExport() {
    if (!saving) return;
    exportCancelled.set(true);
    exportStatusLabel.setText("Cancelling…");
  }

  private void syncAllControls() {
    updateToolbarAndSummary();
    updatePlayPauseIcons();
    updateTimeLabels();
    syncSpeedPanel();
    syncTransformPanel();
    syncAudioPanel();
    syncAdjustPanel();
    timelineView.invalidate();
    cropOverlayView.invalidate();
  }

  private void updateToolbarAndSummary() {
    boolean dirty = edit.hasEdits();
    resetButton.setEnabled(dirty && !saving);
    resetButton.setAlpha(dirty && !saving ? 1f : 0.42f);
    saveButton.setEnabled(dirty && !saving);
    saveButton.setAlpha(dirty && !saving ? 1f : 0.42f);
    trimPlayButton.setEnabled(!saving);
    trimPlayButton.setAlpha(!saving ? 1f : 0.42f);
    speedPlayButton.setEnabled(!saving);
    speedPlayButton.setAlpha(!saving ? 1f : 0.42f);
    updateSummaryBadge();
  }

  @SuppressLint("SetTextI18n")
  private void syncSpeedPanel() {
    String speedStr = VideoEdit.formatSpeed(edit.speed);
    if (edit.durationMs > 0L) {
      speedReadoutLabel.setText(
          String.format(
              Locale.US,
              "Speed %s  ·  Out %s",
              speedStr,
              VideoEdit.formatTimeMs(edit.outputDurationMs(), true)));
    } else {
      speedReadoutLabel.setText("Speed " + speedStr);
    }
    if (!edit.hasSpeedEdit()) {
      speedHintLabel.setText("Normal playback speed");
    } else if (edit.muted || !hasAudioTrack) {
      speedHintLabel.setText("Fast lossless speed export (muted)");
    } else {
      speedHintLabel.setText("Audio resamples smoothly on export");
    }
    for (int i = 0; i < VideoEdit.SPEED_PRESETS.length && i < speedChips.size(); i++) {
      boolean sel = Math.abs(VideoEdit.SPEED_PRESETS[i] - edit.speed) < 0.01f;
      styleChoicePill(speedChips.get(i), sel, false);
    }
  }

  @SuppressLint("SetTextI18n")
  private void syncTransformPanel() {
    boolean rotated = edit.rotationDegrees != 0;
    rotateChip.setEnabled(!saving);
    rotateChip.setAlpha(!saving ? 1f : 0.45f);
    rotateChip.setBackground(Ui.shape(rotated ? selectedColor : surfaceContainerColor, a.dp(21)));
    int rotTint = rotated ? primaryColor : inkColor;
    rotateIcon.setImageTintList(ColorStateList.valueOf(rotTint));
    rotateLabel.setTextColor(rotTint);
    rotateLabel.setText(
        rotated
            ? String.format(Locale.US, "%d°", edit.rotationDegrees)
            : a.getString(R.string.editor_rotate));

    flipHChip.setEnabled(!saving);
    flipHChip.setAlpha(!saving ? 1f : 0.45f);
    flipHChip.setBackground(
        Ui.shape(edit.flipHorizontal ? selectedColor : surfaceContainerColor, a.dp(21)));
    int fhTint = edit.flipHorizontal ? primaryColor : inkColor;
    flipHIcon.setImageTintList(ColorStateList.valueOf(fhTint));
    flipHLabel.setTextColor(fhTint);

    flipVChip.setEnabled(!saving);
    flipVChip.setAlpha(!saving ? 1f : 0.45f);
    flipVChip.setBackground(
        Ui.shape(edit.flipVertical ? selectedColor : surfaceContainerColor, a.dp(21)));
    int fvTint = edit.flipVertical ? primaryColor : inkColor;
    flipVIcon.setImageTintList(ColorStateList.valueOf(fvTint));
    flipVLabel.setTextColor(fvTint);

    VideoEdit.AspectPreset[] presets = VideoEdit.AspectPreset.values();
    for (int i = 0; i < presets.length && i < aspectChips.size(); i++) {
      styleChoicePill(aspectChips.get(i), presets[i] == selectedAspect, false);
    }
  }

  @SuppressLint("SetTextI18n")
  private void syncAudioPanel() {
    boolean audioEnabled = hasAudioTrack && !saving;
    boolean muted = hasAudioTrack && edit.muted;
    muteChip.setEnabled(audioEnabled);
    muteChip.setAlpha(audioEnabled ? 1f : 0.45f);
    muteChip.setBackground(Ui.shape(muted ? selectedColor : surfaceContainerColor, a.dp(21)));
    int muteTint = muted ? primaryColor : (hasAudioTrack ? inkColor : mutedColor);
    muteIcon.setImageResource(
        (muted || !hasAudioTrack) ? R.drawable.ic_volume_off : R.drawable.ic_volume_on);
    muteIcon.setImageTintList(ColorStateList.valueOf(muteTint));
    muteLabel.setTextColor(muteTint);
    muteLabel.setText(!hasAudioTrack ? "No audio" : (muted ? "Muted" : "Audio"));

    boolean canAdjustAudio = hasAudioTrack && !edit.muted && !saving;
    fadeInChip.setEnabled(canAdjustAudio);
    fadeInChip.setAlpha(canAdjustAudio ? 1f : 0.42f);
    styleChoicePill(fadeInChip, canAdjustAudio && edit.fadeIn, false);

    fadeOutChip.setEnabled(canAdjustAudio);
    fadeOutChip.setAlpha(canAdjustAudio ? 1f : 0.42f);
    styleChoicePill(fadeOutChip, canAdjustAudio && edit.fadeOut, false);

    volumeBar.setEnabled(canAdjustAudio);
    volumeBar.setAlpha(canAdjustAudio ? 1f : 0.42f);
    int pct = Math.round(edit.volume * 100f);
    suppressSliderCallback = true;
    volumeBar.setProgress(Math.max(0, Math.min(200, pct)));
    suppressSliderCallback = false;
    volumeValueLabel.setText(String.format(Locale.US, "%d%%", pct));
    boolean volChanged = canAdjustAudio && Math.abs(edit.volume - 1.0f) > 0.005f;
    volumeValueLabel.setBackground(
        Ui.shape(volChanged ? selectedColor : surfaceContainerHighColor, a.dp(12)));
    volumeValueLabel.setTextColor(volChanged ? primaryColor : inkColor);
  }

  @SuppressLint("SetTextI18n")
  private void syncAdjustPanel() {
    VideoEdit.Look[] looks = VideoEdit.Look.values();
    for (int i = 0; i < looks.length && i < lookChips.size(); i++) {
      styleChoicePill(lookChips.get(i), looks[i] == edit.look, false);
    }
    float[] vals = {edit.brightness, edit.contrast, edit.saturation};
    for (int i = 0; i < adjustParamChips.size(); i++) {
      styleChoicePill(adjustParamChips.get(i), i == activeAdjustParam, Math.abs(vals[i]) > 0.005f);
    }
    adjustParamLabel.setText(ADJUST_LABELS[activeAdjustParam]);
    int v = Math.round(getActiveAdjustValue() * 100f);
    suppressSliderCallback = true;
    adjustSeekBar.setProgress(Math.max(-100, Math.min(100, v)));
    suppressSliderCallback = false;
    adjustValueLabel.setText(v > 0 ? ("+" + v) : String.valueOf(v));
    boolean modified = v != 0;
    adjustValueLabel.setBackground(
        Ui.shape(modified ? selectedColor : surfaceContainerHighColor, a.dp(12)));
    adjustValueLabel.setTextColor(modified ? primaryColor : inkColor);
  }

  private void styleChoicePill(TextView chip, boolean selected, boolean modifiedDot) {
    chip.setBackground(Ui.shape(selected ? selectedColor : surfaceContainerColor, a.dp(18)));
    chip.setTextColor(selected || modifiedDot ? primaryColor : inkColor);
  }

  private void updatePlayPauseIcons() {
    boolean playing = player != null && player.isPlaying();
    int icon = playing ? R.drawable.ic_video_pause : R.drawable.ic_video_play;
    String desc = playing ? "Pause" : "Play";
    trimPlayButton.setImageResource(icon);
    trimPlayButton.setContentDescription(desc);
    trimPlayButton.setTooltipText(desc);
    speedPlayButton.setImageResource(icon);
    speedPlayButton.setContentDescription(desc);
    speedPlayButton.setTooltipText(desc);
  }

  private void updateTimeLabels() {
    startTimeLabel.setText(VideoEdit.formatTimeMs(edit.startMs, true));
    endTimeLabel.setText(VideoEdit.formatTimeMs(edit.endMs, true));
    long cur = Math.max(edit.startMs, Math.min(edit.endMs, playheadMs));
    if (edit.isTrimmed() || edit.hasSpeedEdit()) {
      trimInfoLabel.setText(
          String.format(
              Locale.US,
              "%s  ·  %s",
              VideoEdit.formatTimeMs(cur, true),
              VideoEdit.formatTimeMs(edit.outputDurationMs(), true)));
    } else {
      trimInfoLabel.setText(
          String.format(
              Locale.US,
              "%s / %s",
              VideoEdit.formatTimeMs(cur, true),
              VideoEdit.formatTimeMs(edit.durationMs, true)));
    }
  }

  private void updateSummaryBadge() {
    if (!edit.hasEdits()) {
      summaryBadge.setVisibility(View.GONE);
      return;
    }
    StringBuilder sb = new StringBuilder();
    if (edit.isTrimmed()) {
      sb.append("Trim ").append(VideoEdit.formatTimeMs(edit.trimmedDurationMs(), true));
    }
    if (edit.hasSpeedEdit()) {
      appendToken(sb, VideoEdit.formatSpeed(edit.speed));
    }
    if (edit.rotationDegrees != 0) {
      appendToken(sb, edit.rotationDegrees + "°");
    }
    if (edit.flipHorizontal || edit.flipVertical) {
      appendToken(sb, "Flipped");
    }
    if (edit.isCropped()) {
      appendToken(sb, "Cropped");
    }
    if (edit.muted) {
      appendToken(sb, "Muted");
    } else if (edit.hasAudioAdjustments()) {
      appendToken(sb, Math.round(edit.volume * 100f) + "% vol");
    }
    if (edit.look != VideoEdit.Look.ORIGINAL) {
      appendToken(sb, edit.look.label);
    } else if (edit.hasColorEdits()) {
      appendToken(sb, "Color");
    }
    summaryBadge.setText(sb.toString());
    summaryBadge.setVisibility(View.VISIBLE);
  }

  private static void appendToken(StringBuilder sb, String token) {
    if (sb.length() > 0) sb.append(" · ");
    sb.append(token);
  }

  private void schedulePlayheadTick() {
    if (tickerRunning || closed || forceClosed || paused || scrubbing) return;
    tickerRunning = true;
    view.postOnAnimation(playheadTick);
  }

  private void stopPlayheadTick() {
    tickerRunning = false;
    view.removeCallbacks(playheadTick);
  }

  private void seekPreview(long targetMs, boolean exact) {
    playheadMs = Math.max(0L, Math.min(edit.durationMs, targetMs));
    if (player == null) return;
    long now = SystemClock.uptimeMillis();
    if (!exact && (now - lastScrubSeekUptimeMs) < SCRUB_SEEK_INTERVAL_MS) return;
    lastScrubSeekUptimeMs = now;
    player.setSeekParameters(exact ? SeekParameters.EXACT : SeekParameters.CLOSEST_SYNC);
    player.seekTo(playheadMs);
  }

  private View motionAnchor() {
    if (view.isAttachedToWindow()) return view;
    android.view.Window w = a.getWindow();
    View decor = w != null ? w.peekDecorView() : null;
    return decor != null ? decor : view;
  }

  private void updateChromeRefreshLock() {
    boolean active =
        !forceClosed && (entryAnimating || exitAnimating || rotateAnimating || tabAnimating);
    if (active && (!chromeLockHeld || !a.motionRefreshLock.hasHolder(chromeLockToken))) {
      chromeLockHeld = true;
      a.motionRefreshLock.acquire(chromeLockToken, motionAnchor());
    } else if (!active && chromeLockHeld) {
      chromeLockHeld = false;
      a.motionRefreshLock.release(chromeLockToken);
    }
  }

  private void pulseChromeRefreshLock() {
    if (chromeLockHeld && !forceClosed) {
      View anchor = motionAnchor();
      if (!a.motionRefreshLock.hasHolder(chromeLockToken)) {
        a.motionRefreshLock.acquire(chromeLockToken, anchor);
      }
      a.motionRefreshLock.pulse(chromeLockToken, anchor);
    }
  }

  private void setScrubRefreshLock(boolean active) {
    if (active && !forceClosed) {
      View anchor = motionAnchor();
      if (!scrubLockHeld || !a.motionRefreshLock.hasHolder(scrubLockToken)) {
        scrubLockHeld = true;
        a.motionRefreshLock.acquire(scrubLockToken, anchor);
      } else {
        a.motionRefreshLock.pulse(scrubLockToken, anchor);
      }
    } else if (scrubLockHeld) {
      scrubLockHeld = false;
      a.motionRefreshLock.release(scrubLockToken);
    }
  }

  private void releaseAllRefreshLocks() {
    entryAnimating = false;
    exitAnimating = false;
    rotateAnimating = false;
    tabAnimating = false;
    scrubbing = false;
    chromeLockHeld = false;
    scrubLockHeld = false;
    a.motionRefreshLock.release(chromeLockToken);
    a.motionRefreshLock.release(scrubLockToken);
  }

  private void cancelViewAnimations() {
    toolbar.animate().setListener(null).setUpdateListener(null).cancel();
    bottomDock.animate().setListener(null).setUpdateListener(null).cancel();
    previewWrap.animate().setListener(null).setUpdateListener(null).cancel();
    textureView.animate().setListener(null).setUpdateListener(null).cancel();
    centerPlayPulse.animate().setListener(null).setUpdateListener(null).cancel();
    for (View p : panels) {
      if (p != null) p.animate().setListener(null).setUpdateListener(null).cancel();
    }
    view.animate().setListener(null).setUpdateListener(null).cancel();
  }

  private void animateIn() {
    cancelViewAnimations();
    entryAnimating = false;
    int dur = a.settings.duration(240);
    if (dur <= 0) {
      updateChromeRefreshLock();
      return;
    }
    entryAnimating = true;
    updateChromeRefreshLock();
    view.setAlpha(0f);
    view.animate()
        .alpha(1f)
        .setDuration(a.settings.duration(180))
        .setInterpolator(Motion.EMPHASIZED_DECELERATE)
        .start();
    toolbar.setAlpha(0f);
    toolbar.setTranslationY(-a.dp(14));
    toolbar
        .animate()
        .alpha(1f)
        .translationY(0f)
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_DECELERATE)
        .start();
    bottomDock.setAlpha(0f);
    bottomDock.setTranslationY(a.dp(32));
    bottomDock
        .animate()
        .alpha(1f)
        .translationY(0f)
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_DECELERATE)
        .setUpdateListener(v -> pulseChromeRefreshLock())
        .setListener(
            new AnimatorListenerAdapter() {
              @Override
              public void onAnimationEnd(Animator animation) {
                bottomDock.animate().setListener(null).setUpdateListener(null);
                entryAnimating = false;
                updateChromeRefreshLock();
              }
            })
        .start();
    previewWrap.setScaleX(1.03f);
    previewWrap.setScaleY(1.03f);
    previewWrap
        .animate()
        .scaleX(1f)
        .scaleY(1f)
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_DECELERATE)
        .start();
  }

  private void animateOut(Runnable done) {
    cancelViewAnimations();
    entryAnimating = false;
    rotateAnimating = false;
    tabAnimating = false;
    if (forceClosed) {
      exitAnimating = false;
      updateChromeRefreshLock();
      return;
    }
    int dur = a.settings.duration(180);
    if (dur <= 0) {
      exitAnimating = false;
      updateChromeRefreshLock();
      done.run();
      return;
    }
    exitAnimating = true;
    updateChromeRefreshLock();
    toolbar
        .animate()
        .alpha(0f)
        .translationY(-a.dp(12))
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
        .start();
    bottomDock
        .animate()
        .alpha(0f)
        .translationY(a.dp(24))
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
        .start();
    previewWrap
        .animate()
        .scaleX(0.97f)
        .scaleY(0.97f)
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
        .start();
    view.animate()
        .alpha(0f)
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
        .setUpdateListener(v -> pulseChromeRefreshLock())
        .setListener(
            new AnimatorListenerAdapter() {
              private boolean canceled;

              @Override
              public void onAnimationCancel(Animator animation) {
                canceled = true;
              }

              @Override
              public void onAnimationEnd(Animator animation) {
                view.animate().setListener(null).setUpdateListener(null);
                exitAnimating = false;
                updateChromeRefreshLock();
                if (!canceled && !forceClosed) {
                  done.run();
                }
              }
            })
        .start();
  }

  /** Interactive crop overlay rendered over the live video preview. */
  @SuppressLint("ViewConstructor")
  private final class CropOverlayView extends View {
    private static final int HANDLE_NONE = 0;
    private static final int HANDLE_TL = 1;
    private static final int HANDLE_TR = 2;
    private static final int HANDLE_BL = 3;
    private static final int HANDLE_BR = 4;
    private static final int HANDLE_MOVE = 5;

    private final RectF videoRect = new RectF();
    private final RectF cropScreen = new RectF();
    private final Paint scrimPaint = new Paint();
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float hitRadiusPx;
    private final float cornerLenPx;

    private int activeHandle = HANDLE_NONE;
    private float lastX;
    private float lastY;

    CropOverlayView(Context ctx) {
      super(ctx);
      hitRadiusPx = a.dp(32);
      cornerLenPx = a.dp(20);
      scrimPaint.setColor(0x99000000);
      borderPaint.setColor(0xFFFFFFFF);
      borderPaint.setStyle(Paint.Style.STROKE);
      borderPaint.setStrokeWidth(a.dp(1.5f));
      gridPaint.setColor(0x80FFFFFF);
      gridPaint.setStrokeWidth(a.dp(1));
      handlePaint.setColor(0xFFFFFFFF);
      handlePaint.setStyle(Paint.Style.STROKE);
      handlePaint.setStrokeCap(Paint.Cap.ROUND);
      handlePaint.setStrokeWidth(a.dp(3.5f));
    }

    void setVideoRect(float left, float top, float right, float bottom) {
      videoRect.set(left, top, right, bottom);
      invalidate();
    }

    private void updateCropScreenRect() {
      float vw = videoRect.width();
      float vh = videoRect.height();
      cropScreen.set(
          videoRect.left + edit.cropLeft * vw,
          videoRect.top + edit.cropTop * vh,
          videoRect.left + edit.cropRight * vw,
          videoRect.top + edit.cropBottom * vh);
    }

    @Override
    protected void onDraw(Canvas canvas) {
      if (videoRect.width() <= 1f || videoRect.height() <= 1f) return;
      boolean showInteractive = activeTab == TAB_TRANSFORM;
      if (!showInteractive && !edit.isCropped()) return;

      updateCropScreenRect();
      int w = getWidth();
      int h = getHeight();

      // Dim outside crop region
      canvas.drawRect(0, 0, w, cropScreen.top, scrimPaint);
      canvas.drawRect(0, cropScreen.bottom, w, h, scrimPaint);
      canvas.drawRect(0, cropScreen.top, cropScreen.left, cropScreen.bottom, scrimPaint);
      canvas.drawRect(cropScreen.right, cropScreen.top, w, cropScreen.bottom, scrimPaint);

      if (!showInteractive) return;

      // Rule of thirds grid
      float thirdW = cropScreen.width() / 3f;
      float thirdH = cropScreen.height() / 3f;
      canvas.drawLine(
          cropScreen.left + thirdW, cropScreen.top, cropScreen.left + thirdW, cropScreen.bottom, gridPaint);
      canvas.drawLine(
          cropScreen.left + thirdW * 2f, cropScreen.top, cropScreen.left + thirdW * 2f, cropScreen.bottom, gridPaint);
      canvas.drawLine(
          cropScreen.left, cropScreen.top + thirdH, cropScreen.right, cropScreen.top + thirdH, gridPaint);
      canvas.drawLine(
          cropScreen.left, cropScreen.top + thirdH * 2f, cropScreen.right, cropScreen.top + thirdH * 2f, gridPaint);

      canvas.drawRect(cropScreen, borderPaint);

      // Corner brackets
      float len = Math.min(cornerLenPx, Math.min(cropScreen.width(), cropScreen.height()) * 0.35f);
      float l = cropScreen.left;
      float t = cropScreen.top;
      float r = cropScreen.right;
      float b = cropScreen.bottom;
      canvas.drawLine(l, t, l + len, t, handlePaint);
      canvas.drawLine(l, t, l, t + len, handlePaint);
      canvas.drawLine(r - len, t, r, t, handlePaint);
      canvas.drawLine(r, t, r, t + len, handlePaint);
      canvas.drawLine(l, b - len, l, b, handlePaint);
      canvas.drawLine(l, b, l + len, b, handlePaint);
      canvas.drawLine(r - len, b, r, b, handlePaint);
      canvas.drawLine(r, b - len, r, b, handlePaint);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent ev) {
      if (closed || saving || activeTab != TAB_TRANSFORM) return false;
      if (videoRect.width() <= 1f || videoRect.height() <= 1f) return false;

      int action = ev.getActionMasked();
      float x = ev.getX();
      float y = ev.getY();

      switch (action) {
        case MotionEvent.ACTION_DOWN -> {
          updateCropScreenRect();
          activeHandle = hitTestHandle(x, y);
          if (activeHandle == HANDLE_NONE) return false;
          lastX = x;
          lastY = y;
          setScrubRefreshLock(true);
          a.haptic(this, HapticFeedbackConstants.CLOCK_TICK);
          getParent().requestDisallowInterceptTouchEvent(true);
          return true;
        }
        case MotionEvent.ACTION_MOVE -> {
          if (activeHandle == HANDLE_NONE) return false;
          setScrubRefreshLock(true);
          float dx = (x - lastX) / videoRect.width();
          float dy = (y - lastY) / videoRect.height();
          lastX = x;
          lastY = y;
          applyCropDelta(dx, dy);
          return true;
        }
        case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          if (activeHandle == HANDLE_NONE) return false;
          activeHandle = HANDLE_NONE;
          setScrubRefreshLock(false);
          return true;
        }
        default -> {
          return false;
        }
      }
    }

    private int hitTestHandle(float x, float y) {
      if (dist(x, y, cropScreen.left, cropScreen.top) <= hitRadiusPx) return HANDLE_TL;
      if (dist(x, y, cropScreen.right, cropScreen.top) <= hitRadiusPx) return HANDLE_TR;
      if (dist(x, y, cropScreen.left, cropScreen.bottom) <= hitRadiusPx) return HANDLE_BL;
      if (dist(x, y, cropScreen.right, cropScreen.bottom) <= hitRadiusPx) return HANDLE_BR;
      if (edit.isCropped() && cropScreen.contains(x, y)) return HANDLE_MOVE;
      return HANDLE_NONE;
    }

    private float dist(float x1, float y1, float x2, float y2) {
      return (float) Math.hypot(x1 - x2, y1 - y2);
    }

    private void applyCropDelta(float dx, float dy) {
      float l = edit.cropLeft;
      float t = edit.cropTop;
      float r = edit.cropRight;
      float b = edit.cropBottom;
      if (activeHandle == HANDLE_MOVE) {
        float w = r - l;
        float h = b - t;
        l = Math.max(0f, Math.min(1f - w, l + dx));
        t = Math.max(0f, Math.min(1f - h, t + dy));
        r = l + w;
        b = t + h;
      } else {
        selectedAspect = VideoEdit.AspectPreset.FREE;
        if (activeHandle == HANDLE_TL || activeHandle == HANDLE_BL) {
          l = Math.max(0f, Math.min(r - VideoEdit.MIN_CROP_SIZE, l + dx));
        }
        if (activeHandle == HANDLE_TR || activeHandle == HANDLE_BR) {
          r = Math.min(1f, Math.max(l + VideoEdit.MIN_CROP_SIZE, r + dx));
        }
        if (activeHandle == HANDLE_TL || activeHandle == HANDLE_TR) {
          t = Math.max(0f, Math.min(b - VideoEdit.MIN_CROP_SIZE, t + dy));
        }
        if (activeHandle == HANDLE_BL || activeHandle == HANDLE_BR) {
          b = Math.min(1f, Math.max(t + VideoEdit.MIN_CROP_SIZE, b + dy));
        }
      }
      edit.setCropRect(l, t, r, b);
      syncTransformPanel();
      updateToolbarAndSummary();
      invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
      super.onDetachedFromWindow();
      activeHandle = HANDLE_NONE;
      setScrubRefreshLock(false);
    }
  }

  /** Interactive filmstrip trim timeline with draggable start/end handles and playhead scrub. */
  @SuppressLint("ViewConstructor")
  private final class TrimTimelineView extends View {
    private static final int DRAG_NONE = 0;
    private static final int DRAG_START = 1;
    private static final int DRAG_END = 2;
    private static final int DRAG_PLAYHEAD = 3;

    private final Bitmap[] thumbs = new Bitmap[FILMSTRIP_SLOTS];
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint dimPaint = new Paint();
    private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gripPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint playheadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint playheadBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipPath = new Path();
    private final RectF stripRect = new RectF();
    private final RectF dstRect = new RectF();
    private final Rect srcRect = new Rect();
    private final RectF handleRect = new RectF();

    private final float handleWidthPx;
    private final float touchRadiusPx;
    private final float cornerRadiusPx;
    private final float borderThicknessPx;
    private final float verticalPadPx;
    private final float playheadWidthPx;

    private int dragMode = DRAG_NONE;
    private boolean hitClampHaptic;

    TrimTimelineView(Context ctx) {
      super(ctx);
      handleWidthPx = a.dp(15);
      touchRadiusPx = a.dp(30);
      cornerRadiusPx = a.dp(10);
      borderThicknessPx = a.dp(3);
      verticalPadPx = a.dp(6);
      playheadWidthPx = a.dp(3);

      bgPaint.setColor(tileColor);
      dimPaint.setColor(0x99000000);
      framePaint.setColor(primaryColor);
      handlePaint.setColor(primaryColor);
      gripPaint.setColor(onPrimaryColor);
      gripPaint.setStrokeCap(Paint.Cap.ROUND);
      gripPaint.setStrokeWidth(a.dp(2));
      playheadPaint.setColor(0xFFFFFFFF);
      playheadBorderPaint.setColor(0x88000000);
    }

    void setThumbnail(int slot, Bitmap bmp) {
      if (slot < 0 || slot >= thumbs.length) {
        if (bmp != null && !bmp.isRecycled()) bmp.recycle();
        return;
      }
      Bitmap old = thumbs[slot];
      thumbs[slot] = bmp;
      if (old != null && old != bmp && !old.isRecycled()) {
        old.recycle();
      }
      invalidate();
    }

    void disposeBitmaps() {
      for (int i = 0; i < thumbs.length; i++) {
        Bitmap b = thumbs[i];
        thumbs[i] = null;
        if (b != null && !b.isRecycled()) b.recycle();
      }
    }

    @Override
    protected void onDetachedFromWindow() {
      super.onDetachedFromWindow();
      dragMode = DRAG_NONE;
      scrubbing = false;
      setScrubRefreshLock(false);
    }

    private float trackLeft() {
      return handleWidthPx;
    }

    private float trackRight() {
      return Math.max(trackLeft() + 1f, getWidth() - handleWidthPx);
    }

    private float msToX(long ms) {
      float left = trackLeft();
      float span = trackRight() - left;
      if (edit.durationMs <= 0L || span <= 0f) return left;
      float frac = Math.max(0f, Math.min(1f, (float) ms / edit.durationMs));
      return left + frac * span;
    }

    private long xToMs(float x) {
      float left = trackLeft();
      float span = trackRight() - left;
      if (edit.durationMs <= 0L || span <= 0f) return 0L;
      float frac = Math.max(0f, Math.min(1f, (x - left) / span));
      return Math.round(frac * edit.durationMs);
    }

    @Override
    protected void onDraw(Canvas canvas) {
      int w = getWidth();
      int h = getHeight();
      if (w <= 0 || h <= 0) return;

      float left = trackLeft();
      float right = trackRight();
      float top = verticalPadPx;
      float bottom = h - verticalPadPx;
      if (bottom <= top || right <= left) return;

      stripRect.set(left, top, right, bottom);

      canvas.save();
      clipPath.reset();
      clipPath.addRoundRect(stripRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW);
      canvas.clipPath(clipPath);
      canvas.drawRect(stripRect, bgPaint);

      float slotW = (right - left) / FILMSTRIP_SLOTS;
      float stripH = bottom - top;
      for (int i = 0; i < FILMSTRIP_SLOTS; i++) {
        Bitmap bmp = thumbs[i];
        if (bmp == null || bmp.isRecycled()) continue;
        float sl = left + i * slotW;
        float sr = (i == FILMSTRIP_SLOTS - 1) ? right : (sl + slotW + 0.5f);
        dstRect.set(sl, top, sr, bottom);
        computeCenterCropSrc(bmp.getWidth(), bmp.getHeight(), sr - sl, stripH, srcRect);
        canvas.drawBitmap(bmp, srcRect, dstRect, thumbPaint);
      }

      float startX = msToX(edit.startMs);
      float endX = msToX(edit.endMs);
      if (startX > left) {
        canvas.drawRect(left, top, startX, bottom, dimPaint);
      }
      if (endX < right) {
        canvas.drawRect(endX, top, right, bottom, dimPaint);
      }
      canvas.restore();

      canvas.drawRect(startX, top, endX, top + borderThicknessPx, framePaint);
      canvas.drawRect(startX, bottom - borderThicknessPx, endX, bottom, framePaint);

      handleRect.set(startX - handleWidthPx, top, startX, bottom);
      canvas.drawRoundRect(handleRect, a.dp(6), a.dp(6), handlePaint);
      float gripTop = top + (bottom - top) * 0.30f;
      float gripBottom = bottom - (bottom - top) * 0.30f;
      float leftGripX = startX - handleWidthPx * 0.5f;
      canvas.drawLine(leftGripX, gripTop, leftGripX, gripBottom, gripPaint);

      handleRect.set(endX, top, endX + handleWidthPx, bottom);
      canvas.drawRoundRect(handleRect, a.dp(6), a.dp(6), handlePaint);
      float rightGripX = endX + handleWidthPx * 0.5f;
      canvas.drawLine(rightGripX, gripTop, rightGripX, gripBottom, gripPaint);

      long clampedPos = Math.max(edit.startMs, Math.min(edit.endMs, playheadMs));
      float px = msToX(clampedPos);
      float halfW = playheadWidthPx * 0.5f;
      canvas.drawRoundRect(
          px - halfW - 1f,
          a.dp(2),
          px + halfW + 1f,
          h - a.dp(2),
          a.dp(2),
          a.dp(2),
          playheadBorderPaint);
      canvas.drawRoundRect(
          px - halfW,
          a.dp(3),
          px + halfW,
          h - a.dp(3),
          a.dp(2),
          a.dp(2),
          playheadPaint);
    }

    private void computeCenterCropSrc(
        int bmpW, int bmpH, float dstW, float dstH, Rect out) {
      if (bmpW <= 0 || bmpH <= 0 || dstW <= 0f || dstH <= 0f) {
        out.set(0, 0, Math.max(0, bmpW), Math.max(0, bmpH));
        return;
      }
      float bmpRatio = (float) bmpW / bmpH;
      float dstRatio = dstW / dstH;
      if (bmpRatio > dstRatio) {
        int cropW = Math.max(1, Math.round(bmpH * dstRatio));
        int x = (bmpW - cropW) / 2;
        out.set(x, 0, x + cropW, bmpH);
      } else {
        int cropH = Math.max(1, Math.round(bmpW / dstRatio));
        int y = (bmpH - cropH) / 2;
        out.set(0, y, bmpW, y + cropH);
      }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent ev) {
      if (closed || saving || edit.durationMs <= 0L) return false;
      int action = ev.getActionMasked();
      float x = ev.getX();

      switch (action) {
        case MotionEvent.ACTION_DOWN -> {
          float startCenterX = msToX(edit.startMs) - handleWidthPx * 0.5f;
          float endCenterX = msToX(edit.endMs) + handleWidthPx * 0.5f;
          float distStart = Math.abs(x - startCenterX);
          float distEnd = Math.abs(x - endCenterX);

          if (distStart <= touchRadiusPx && distStart <= distEnd) {
            dragMode = DRAG_START;
          } else if (distEnd <= touchRadiusPx) {
            dragMode = DRAG_END;
          } else {
            dragMode = DRAG_PLAYHEAD;
          }

          scrubbing = true;
          hitClampHaptic = false;
          stopPlayheadTick();
          wasPlayingBeforeScrub = player != null && player.isPlaying();
          if (player != null && wasPlayingBeforeScrub) {
            player.pause();
          }
          setScrubRefreshLock(true);
          a.haptic(this, HapticFeedbackConstants.CLOCK_TICK);
          applyDragX(x, false);
          getParent().requestDisallowInterceptTouchEvent(true);
          return true;
        }
        case MotionEvent.ACTION_MOVE -> {
          if (dragMode == DRAG_NONE) return false;
          setScrubRefreshLock(true);
          applyDragX(x, false);
          return true;
        }
        case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          if (dragMode == DRAG_NONE) return false;
          int finishedMode = dragMode;
          dragMode = DRAG_NONE;
          applyDragX(x, true);
          scrubbing = false;
          setScrubRefreshLock(false);
          if (player != null) {
            player.setSeekParameters(SeekParameters.EXACT);
            if (finishedMode == DRAG_START) {
              seekPreview(edit.startMs, true);
            } else if (finishedMode == DRAG_END) {
              seekPreview(edit.endMs, true);
            } else {
              seekPreview(playheadMs, true);
            }
            if (wasPlayingBeforeScrub && !paused && !closed) {
              if (finishedMode == DRAG_END) {
                playheadMs = edit.startMs;
                player.seekTo(edit.startMs);
              }
              player.play();
              schedulePlayheadTick();
            }
          }
          updatePlayPauseIcons();
          invalidate();
          return true;
        }
        default -> {
          return super.onTouchEvent(ev);
        }
      }
    }

    private void applyDragX(float x, boolean exactSeek) {
      long targetMs = xToMs(x);
      if (dragMode == DRAG_START) {
        long prev = edit.startMs;
        edit.setStartMs(targetMs);
        boolean clamped = targetMs > edit.startMs || targetMs < 0L;
        if (clamped && !hitClampHaptic && edit.startMs != prev) {
          hitClampHaptic = true;
          a.haptic(this, HapticFeedbackConstants.CLOCK_TICK);
        } else if (!clamped) {
          hitClampHaptic = false;
        }
        seekPreview(edit.startMs, exactSeek);
        syncAllControls();
      } else if (dragMode == DRAG_END) {
        long prev = edit.endMs;
        edit.setEndMs(targetMs);
        boolean clamped = targetMs < edit.endMs || targetMs > edit.durationMs;
        if (clamped && !hitClampHaptic && edit.endMs != prev) {
          hitClampHaptic = true;
          a.haptic(this, HapticFeedbackConstants.CLOCK_TICK);
        } else if (!clamped) {
          hitClampHaptic = false;
        }
        seekPreview(edit.endMs, exactSeek);
        syncAllControls();
      } else if (dragMode == DRAG_PLAYHEAD) {
        long clamped = Math.max(edit.startMs, Math.min(edit.endMs, targetMs));
        seekPreview(clamped, exactSeek);
        updateTimeLabels();
        invalidate();
      }
    }
  }
}
