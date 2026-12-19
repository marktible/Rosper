package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.core.graphics.Insets;
import androidx.exifinterface.media.ExifInterface;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Non-destructive photo editor supporting 8-handle crop, straighten, rotate/flip, adjustments, filters, undo/redo, inspect zoom, and EXIF-preserving copy export. */
final class PhotoEditor {
  private static final int TAB_CROP = 0;
  private static final int TAB_ADJUST = 1;
  private static final int TAB_FILTER = 2;

  private static final int HANDLE_NONE = PhotoEdit.HANDLE_NONE;
  private static final int HANDLE_TL = PhotoEdit.HANDLE_TL;
  private static final int HANDLE_TR = PhotoEdit.HANDLE_TR;
  private static final int HANDLE_BL = PhotoEdit.HANDLE_BL;
  private static final int HANDLE_BR = PhotoEdit.HANDLE_BR;
  private static final int HANDLE_LEFT = PhotoEdit.HANDLE_LEFT;
  private static final int HANDLE_TOP = PhotoEdit.HANDLE_TOP;
  private static final int HANDLE_RIGHT = PhotoEdit.HANDLE_RIGHT;
  private static final int HANDLE_BOTTOM = PhotoEdit.HANDLE_BOTTOM;
  private static final int HANDLE_MOVE = PhotoEdit.HANDLE_MOVE;

  private record HistoryState(PhotoEdit edit, int selectedAspectIdx, boolean aspectPortrait) {}

  private record SaveSource(Bitmap bitmap, byte[] jxlExif) {}

  private static final int MAX_HISTORY = 32;
  private static final String[] ADJUST_LABELS = {
    "Exposure", "Brightness", "Contrast", "Saturation", "Warmth", "Tint", "Fade", "Vignette"
  };

  final FrameLayout view;
  private final MainActivity a;
  private final Library.Item item;
  private final Bitmap preview;
  private final Runnable onClose;
  private final Consumer<Uri> onSaved;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final PhotoEdit edit = new PhotoEdit();
  private final ArrayDeque<HistoryState> undoStack = new ArrayDeque<>();
  private final ArrayDeque<HistoryState> redoStack = new ArrayDeque<>();
  private final Object chromeLockToken = new Object();
  private final Object canvasLockToken = new Object();

  private final int surfaceColor, tileColor, inkColor, mutedColor, primaryColor, onPrimaryColor;
  private final LinearLayout toolbar, bottomDock, cropPanel, adjustPanel, filterPanel;
  private final ImageButton undoButton, redoButton;
  private final MaterialButton resetButton, saveButton;
  private final TextView beforeBadge, dimsBadge, compareButton;
  private final EditorCanvas canvasView;
  private final TextView[] modeTabs = new TextView[3];
  private final List<TextView> aspectChips = new ArrayList<>();
  private final List<ImageView> filterThumbViews = new ArrayList<>();
  private final List<View> filterCardBorders = new ArrayList<>();
  private final List<TextView> filterLabels = new ArrayList<>();
  private final List<TextView> adjustToolChips = new ArrayList<>();
  private TextView autoChip, straightenLabel, straightenValue, adjustActiveLabel, adjustActiveValue, filterStrengthLabel, filterStrengthValue;
  private SeekBar straightenBar, adjustActiveBar, filterStrengthBar;
  private LinearLayout filterStrengthRow;

  private Bitmap filterThumb;
  private float[] autoEnhanceParams = new float[] {0f, 0f, 0f, 0f};
  private boolean autoEnhanceReady, pendingAutoApply;
  private int sourceExportWidth, sourceExportHeight;
  private int activeTab = TAB_CROP;
  private int activeAdjustTool = 0;
  private int selectedAspectIdx = 0; // 0=Free, 1=Original, 2=1:1, 3=4:5, 4=4:3, 5=3:2, 6=16:9
  private boolean aspectPortrait;
  private boolean showingBefore, autoApplied, saving;
  private volatile boolean closed;
  private boolean forceClosed;
  private boolean entryAnimating, exitAnimating, tabAnimating, chromeLockHeld;
  private boolean draggingSlider;
  private HistoryState sliderStartSnapshot;
  private android.app.Dialog discardDialog;

  @SuppressLint("ClickableViewAccessibility")
  PhotoEditor(
      MainActivity a,
      Library.Item item,
      Bitmap initialPreview,
      Runnable onClose,
      Consumer<Uri> onSaved) {
    this.a = a;
    this.item = item;
    this.preview = initialPreview;
    this.onClose = onClose;
    this.onSaved = onSaved;
    if (initialPreview != null && !initialPreview.isRecycled()) {
      this.sourceExportWidth = initialPreview.getWidth();
      this.sourceExportHeight = initialPreview.getHeight();
    }

    surfaceColor = a.color(R.color.surface);
    tileColor = a.color(R.color.tile);
    inkColor = a.color(R.color.ink);
    mutedColor = a.color(R.color.muted);
    primaryColor = a.color(R.color.primary);
    onPrimaryColor = a.color(R.color.on_primary);

    view = new FrameLayout(a);
    view.setBackgroundColor(surfaceColor);
    view.setClickable(true);
    DisplayRefresh.requestHighFrameRate(view);

    LinearLayout rootCol = Ui.column(a);
    view.addView(rootCol, -1, -1);

    toolbar = Ui.row(a);
    toolbar.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(toolbar, 4, 4, 10, 4);
    toolbar.addView(
        Ui.icon(a, R.drawable.ic_back, "Close editor", inkColor, this::requestClose),
        a.dp(44),
        a.dp(44));
    TextView title = Ui.label(a, a.getString(R.string.editor_title), 19, inkColor);
    title.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    Ui.pad(title, 4, 0, 4, 0);
    toolbar.addView(title, Ui.weight());

    undoButton =
        Ui.icon(a, R.drawable.ic_undo, a.getString(R.string.editor_undo), inkColor, this::undo);
    toolbar.addView(undoButton, a.dp(40), a.dp(40));

    redoButton =
        Ui.icon(a, R.drawable.ic_redo, a.getString(R.string.editor_redo), inkColor, this::redo);
    toolbar.addView(redoButton, a.dp(40), a.dp(40));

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

    FrameLayout previewWrap = new FrameLayout(a);
    canvasView = new EditorCanvas(a);
    DisplayRefresh.requestHighFrameRate(canvasView);
    previewWrap.addView(canvasView, -1, -1);

    dimsBadge = Ui.label(a, "", 11, 0xFFFFFFFF);
    dimsBadge.setBackground(Ui.shape(0x99221C18, a.dp(10)));
    Ui.pad(dimsBadge, 9, 4, 9, 4);
    dimsBadge.setVisibility(View.GONE);
    dimsBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    var dimsLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
    dimsLp.setMargins(a.dp(12), a.dp(10), 0, 0);
    previewWrap.addView(dimsBadge, dimsLp);

    beforeBadge = Ui.label(a, a.getString(R.string.editor_original), 12, 0xFFFFFFFF);
    beforeBadge.setBackground(Ui.shape(0xB8221C18, a.dp(12)));
    Ui.pad(beforeBadge, 10, 4, 10, 4);
    beforeBadge.setVisibility(View.GONE);
    beforeBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    var badgeLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    badgeLp.topMargin = a.dp(10);
    previewWrap.addView(beforeBadge, badgeLp);

    compareButton = Ui.label(a, a.getString(R.string.editor_compare), 12, 0xFFFFFFFF);
    compareButton.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    compareButton.setBackground(Ui.shape(0x99221C18, a.dp(12)));
    Ui.pad(compareButton, 10, 5, 10, 5);
    compareButton.setVisibility(View.GONE);
    compareButton.setOnTouchListener(
        (v, ev) -> {
          int action = ev.getActionMasked();
          if (action == MotionEvent.ACTION_DOWN) {
            setShowingBefore(true);
            return true;
          } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            setShowingBefore(false);
            return true;
          }
          return true;
        });
    var compareLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
    compareLp.setMargins(0, a.dp(10), a.dp(12), 0);
    previewWrap.addView(compareButton, compareLp);

    rootCol.addView(previewWrap, new LinearLayout.LayoutParams(-1, 0, 1f));

    bottomDock = Ui.column(a);
    bottomDock.setBackgroundColor(surfaceColor);
    Ui.pad(bottomDock, 0, 6, 0, 8);
    rootCol.addView(bottomDock, -1, -2);

    cropPanel = buildCropPanel();
    adjustPanel = buildAdjustPanel();
    filterPanel = buildFilterPanel();
    bottomDock.addView(cropPanel, -1, -2);
    bottomDock.addView(adjustPanel, -1, -2);
    bottomDock.addView(filterPanel, -1, -2);

    LinearLayout modeRow = Ui.row(a);
    modeRow.setGravity(Gravity.CENTER);
    Ui.pad(modeRow, 12, 8, 12, 4);
    int[] tabRes = {R.string.editor_crop, R.string.editor_adjust, R.string.editor_filter};
    for (int i = 0; i < 3; i++) {
      final int tabIndex = i;
      TextView tab = Ui.label(a, a.getString(tabRes[i]), 14, inkColor);
      tab.setTypeface(
          android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
      tab.setGravity(Gravity.CENTER);
      Ui.pad(tab, 18, 9, 18, 9);
      tab.setOnClickListener(
          v -> {
            selectTab(tabIndex);
            a.haptic(tab, HapticFeedbackConstants.CLOCK_TICK);
          });
      modeTabs[i] = tab;
      var tabLp = new LinearLayout.LayoutParams(0, a.dp(40), 1f);
      tabLp.setMargins(a.dp(4), 0, a.dp(4), 0);
      modeRow.addView(tab, tabLp);
    }
    bottomDock.addView(modeRow, -1, -2);

    syncAllControls();
    selectTab(TAB_CROP);
    animateIn();
    loadEditorAssetsAsync();
  }

  void insets(Insets safeArea) {
    view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom);
  }

  private void setShowingBefore(boolean before) {
    if (showingBefore == before) return;
    showingBefore = before;
    beforeBadge.animate().cancel();
    int dur = a.settings.duration(120);
    if (dur <= 0) {
      beforeBadge.setAlpha(before ? 1f : 0f);
      beforeBadge.setVisibility(before ? View.VISIBLE : View.GONE);
    } else if (before) {
      beforeBadge.setAlpha(0f);
      beforeBadge.setVisibility(View.VISIBLE);
      beforeBadge.animate().alpha(1f).setDuration(dur).setInterpolator(Motion.DECELERATE).start();
    } else {
      beforeBadge
          .animate()
          .alpha(0f)
          .setDuration(dur)
          .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
          .withEndAction(
              () -> {
                if (!showingBefore) beforeBadge.setVisibility(View.GONE);
              })
          .start();
    }
    canvasView.invalidateFilterOnly();
  }

  private View motionAnchor() {
    if (view.isAttachedToWindow()) return view;
    android.view.Window w = a.getWindow();
    View decor = w != null ? w.peekDecorView() : null;
    return decor != null ? decor : view;
  }

  private void updateChromeRefreshLock() {
    boolean active = !forceClosed && (entryAnimating || exitAnimating || tabAnimating);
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

  private void releaseAllRefreshLocks() {
    entryAnimating = false;
    exitAnimating = false;
    tabAnimating = false;
    draggingSlider = false;
    chromeLockHeld = false;
    a.motionRefreshLock.release(chromeLockToken);
    canvasView.releaseRefreshLock();
  }

  private HistoryState captureState() {
    return new HistoryState(edit.copy(), selectedAspectIdx, aspectPortrait);
  }

  private void restoreState(HistoryState state) {
    edit.copyFrom(state.edit());
    selectedAspectIdx = state.selectedAspectIdx();
    aspectPortrait = state.aspectPortrait();
  }

  private void pushHistory(HistoryState snapshot) {
    if (snapshot == null || snapshot.edit().equalsEdit(edit)) return;
    undoStack.push(snapshot);
    while (undoStack.size() > MAX_HISTORY) undoStack.removeLast();
    redoStack.clear();
  }

  private void resetAllEdits() {
    if (!edit.hasEdits() || saving || closed) return;
    HistoryState before = captureState();
    edit.reset();
    selectedAspectIdx = 0;
    aspectPortrait = false;
    autoApplied = false;
    pendingAutoApply = false;
    pushHistory(before);
    canvasView.animateCropToEdit();
    syncAllControls();
    a.haptic(resetButton, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void undo() {
    if (undoStack.isEmpty() || saving || closed) return;
    redoStack.push(captureState());
    restoreState(undoStack.pop());
    autoApplied = false;
    pendingAutoApply = false;
    canvasView.animateCropToEdit();
    syncAllControls();
    a.haptic(undoButton, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void redo() {
    if (redoStack.isEmpty() || saving || closed) return;
    undoStack.push(captureState());
    restoreState(redoStack.pop());
    autoApplied = false;
    pendingAutoApply = false;
    canvasView.animateCropToEdit();
    syncAllControls();
    a.haptic(redoButton, HapticFeedbackConstants.CLOCK_TICK);
  }

  private void animateIn() {
    toolbar.animate().setListener(null).setUpdateListener(null).cancel();
    bottomDock.animate().setListener(null).setUpdateListener(null).cancel();
    canvasView.animate().setListener(null).setUpdateListener(null).cancel();
    view.animate().setListener(null).setUpdateListener(null).cancel();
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
    bottomDock.setTranslationY(a.dp(36));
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
    canvasView.setScaleX(1.04f);
    canvasView.setScaleY(1.04f);
    canvasView
        .animate()
        .scaleX(1f)
        .scaleY(1f)
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_DECELERATE)
        .start();
  }

  private void animateOut(Runnable done) {
    toolbar.animate().setListener(null).setUpdateListener(null).cancel();
    bottomDock.animate().setListener(null).setUpdateListener(null).cancel();
    canvasView.animate().setListener(null).setUpdateListener(null).cancel();
    for (LinearLayout panel : new LinearLayout[] {cropPanel, adjustPanel, filterPanel}) {
      panel.animate().setListener(null).setUpdateListener(null).cancel();
    }
    view.animate().setListener(null).setUpdateListener(null).cancel();
    entryAnimating = false;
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
      disposeThumbnails();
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
        .translationY(a.dp(28))
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
        .start();
    canvasView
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
                  disposeThumbnails();
                  done.run();
                }
              }
            })
        .start();
  }

  private void disposeThumbnails() {
    for (ImageView iv : filterThumbViews) iv.setImageDrawable(null);
    if (filterThumb != null && !filterThumb.isRecycled()) {
      filterThumb.recycle();
    }
    filterThumb = null;
  }

  private void loadEditorAssetsAsync() {
    if (closed || a.ioExecutor.isShutdown()) return;
    final Context appCtx = a.getApplicationContext();
    final Library.Item sourceItem = this.item;
    final Bitmap initialPreview = this.preview;
    final int thumbPx = a.dp(56);
    final boolean previewIsHardware =
        initialPreview != null
            && !initialPreview.isRecycled()
            && initialPreview.getConfig() == Bitmap.Config.HARDWARE;
    try {
      a.ioExecutor.execute(
          () -> {
            if (closed) return;
            int[] probedDims = {0, 0};
            Bitmap sample = null;
            boolean ownsSample = false;
            Bitmap readyThumb = null;
            float[] readyAuto = null;
            try {
              if (sourceItem.jxl()) {
                probeSessionDimensions(appCtx, sourceItem, probedDims);
                if (previewIsHardware) {
                  sample = decodeSessionSample(appCtx, sourceItem, 128);
                  ownsSample = sample != null;
                }
              } else if (previewIsHardware) {
                sample = decodeImageDecoderSample(appCtx, sourceItem, 128, probedDims);
                ownsSample = sample != null;
                if (sample == null && sourceItem.cameraRaw()) {
                  try {
                    sample = Images.rawPreview(appCtx, sourceItem, 128);
                    ownsSample = sample != null;
                  } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
                  }
                }
              } else {
                probeBitmapFactoryDimensions(appCtx, sourceItem.uri(), probedDims);
                if (probedDims[0] <= 0 && !sourceItem.cameraRaw()) {
                  probeSessionDimensions(appCtx, sourceItem, probedDims);
                }
              }

              if (closed) return;

              if (sample != null && !sample.isRecycled()) {
                readyThumb = buildFilterThumbnail(sample, thumbPx);
              } else if (initialPreview != null && !initialPreview.isRecycled()) {
                try {
                  readyThumb = buildFilterThumbnail(initialPreview, thumbPx);
                } catch (RuntimeException | OutOfMemoryError ignored) {
                }
              }
              if (closed) {
                if (readyThumb != null && !readyThumb.isRecycled()) readyThumb.recycle();
                return;
              }
              Bitmap analyzeSrc =
                  sample != null
                          && !sample.isRecycled()
                          && (sample.getConfig() == Bitmap.Config.ARGB_8888
                              || sample.getConfig() == Bitmap.Config.RGB_565)
                      ? sample
                      : readyThumb;
              readyAuto = analyzeAutoEnhance(analyzeSrc);
            } finally {
              if (ownsSample && sample != null && !sample.isRecycled()) {
                sample.recycle();
              }
            }

            if (closed) {
              if (readyThumb != null && !readyThumb.isRecycled()) readyThumb.recycle();
              return;
            }
            int[] exportDims =
                PhotoEdit.exportSourceDimensions(
                    probedDims[0], probedDims[1], PhotoEdit.MAX_EXPORT_EDGE);
            final Bitmap finalThumb = readyThumb;
            final float[] finalAuto = readyAuto;
            final int exportW = exportDims[0];
            final int exportH = exportDims[1];
            main.post(
                () -> {
                  if (closed || forceClosed || a.isDestroyed()) {
                    if (finalThumb != null && !finalThumb.isRecycled()) finalThumb.recycle();
                    return;
                  }
                  if (finalThumb != null && !finalThumb.isRecycled()) {
                    Bitmap old = filterThumb;
                    filterThumb = finalThumb;
                    for (ImageView iv : filterThumbViews) {
                      iv.setImageBitmap(filterThumb);
                    }
                    if (old != null && old != filterThumb && !old.isRecycled()) {
                      old.recycle();
                    }
                  }
                  if (finalAuto != null && finalAuto.length >= 4) {
                    autoEnhanceParams = finalAuto;
                    autoEnhanceReady = true;
                    if (pendingAutoApply) {
                      pendingAutoApply = false;
                      if (!autoApplied) toggleAutoEnhance();
                    }
                  }
                  if (exportW > 0 && exportH > 0) {
                    sourceExportWidth = exportW;
                    sourceExportHeight = exportH;
                    updateDimsBadge();
                  }
                });
          });
    } catch (RejectedExecutionException ignored) {
    }
  }

  private static Bitmap decodeImageDecoderSample(
      Context ctx, Library.Item item, int maxEdge, int[] outDims) {
    try {
      Bitmap sample =
          ImageDecoder.decodeBitmap(
              Images.source(ctx, item),
              (decoder, info, src) -> {
                if (outDims != null && outDims.length >= 2) {
                  outDims[0] = info.getSize().getWidth();
                  outDims[1] = info.getSize().getHeight();
                }
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setMemorySizePolicy(ImageDecoder.MEMORY_POLICY_LOW_RAM);
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                Images.scale(decoder, info.getSize(), maxEdge);
              });
      Images.stripGainmap(sample);
      return sample;
    } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
      return null;
    }
  }

  private static Bitmap decodeSessionSample(Context ctx, Library.Item item, int maxEdge) {
    try (Images.Session session = new Images.Session(ctx, item, maxEdge, 0)) {
      return session.render(0);
    } catch (Exception | OutOfMemoryError ignored) {
      return null;
    }
  }

  private static void probeSessionDimensions(Context ctx, Library.Item item, int[] outDims) {
    try (Images.Session session = new Images.Session(ctx, item, PhotoEdit.MAX_EXPORT_EDGE, 1)) {
      int w = session.info.optInt("output_width");
      int h = session.info.optInt("output_height");
      if (w > 0 && h > 0) {
        outDims[0] = w;
        outDims[1] = h;
      }
    } catch (Exception | OutOfMemoryError ignored) {
    }
  }

  private static void probeBitmapFactoryDimensions(Context ctx, Uri uri, int[] outDims) {
    ContentResolver resolver = ctx.getContentResolver();
    try (InputStream in = resolver.openInputStream(uri)) {
      if (in == null) return;
      BitmapFactory.Options opts = new BitmapFactory.Options();
      opts.inJustDecodeBounds = true;
      BitmapFactory.decodeStream(in, null, opts);
      int w = opts.outWidth;
      int h = opts.outHeight;
      if (w <= 0 || h <= 0) return;
      boolean swap = false;
      try (InputStream exifIn = resolver.openInputStream(uri)) {
        if (exifIn != null) {
          ExifInterface exif = new ExifInterface(exifIn);
          int orientation =
              exif.getAttributeInt(
                  ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
          swap =
              orientation == ExifInterface.ORIENTATION_ROTATE_90
                  || orientation == ExifInterface.ORIENTATION_ROTATE_270
                  || orientation == ExifInterface.ORIENTATION_TRANSPOSE
                  || orientation == ExifInterface.ORIENTATION_TRANSVERSE;
        }
      } catch (IOException | RuntimeException ignored) {
      }
      outDims[0] = swap ? h : w;
      outDims[1] = swap ? w : h;
    } catch (IOException | RuntimeException ignored) {
    }
  }

  private static Bitmap buildFilterThumbnail(Bitmap src, int size) {
    if (src == null || src.isRecycled() || src.getWidth() <= 0 || src.getHeight() <= 0) {
      return null;
    }
    int s = Math.max(48, Math.min(128, size));
    Bitmap safeSrc = src;
    boolean copiedHw = false;
    if (src.getConfig() == Bitmap.Config.HARDWARE) {
      safeSrc = src.copy(Bitmap.Config.ARGB_8888, false);
      if (safeSrc == null) return null;
      copiedHw = true;
    }
    try {
      Bitmap thumb = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
      Canvas c = new Canvas(thumb);
      float scale = Math.max((float) s / safeSrc.getWidth(), (float) s / safeSrc.getHeight());
      Matrix m = new Matrix();
      m.setScale(scale, scale);
      m.postTranslate(
          (s - safeSrc.getWidth() * scale) * 0.5f,
          (s - safeSrc.getHeight() * scale) * 0.5f);
      c.drawBitmap(safeSrc, m, new Paint(Paint.FILTER_BITMAP_FLAG));
      return thumb;
    } finally {
      if (copiedHw) safeSrc.recycle();
    }
  }

  private static float[] analyzeAutoEnhance(Bitmap sample) {
    if (sample == null || sample.isRecycled()) return new float[] {0f, 0f, 0f, 0f};
    int w = sample.getWidth(), h = sample.getHeight();
    int total = w * h;
    if (total <= 0) return new float[] {0f, 0f, 0f, 0f};
    int[] pixels = new int[total];
    sample.getPixels(pixels, 0, w, 0, 0, w, h);
    int[] hist = new int[256];
    for (int px : pixels) {
      int r = (px >> 16) & 0xFF;
      int g = (px >> 8) & 0xFF;
      int b = px & 0xFF;
      int y = Math.min(255, Math.max(0, (int) (0.2126f * r + 0.7152f * g + 0.0722f * b)));
      hist[y]++;
    }
    return PhotoEdit.computeAutoEnhance(hist, total);
  }

  private LinearLayout buildCropPanel() {
    LinearLayout panel = Ui.column(a);
    Ui.pad(panel, 12, 2, 12, 2);

    LinearLayout strRow = Ui.row(a);
    strRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(strRow, 4, 0, 4, 2);
    straightenLabel = Ui.label(a, a.getString(R.string.editor_straighten), 12, inkColor);
    straightenLabel.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    strRow.addView(straightenLabel, -2, -2);

    straightenBar = new SeekBar(a);
    straightenBar.setMin(-450);
    straightenBar.setMax(450);
    straightenBar.setProgress(0);
    straightenBar.setProgressTintList(ColorStateList.valueOf(primaryColor));
    straightenBar.setThumbTintList(ColorStateList.valueOf(primaryColor));
    var strLp = new LinearLayout.LayoutParams(0, -2, 1f);
    strLp.setMargins(a.dp(6), 0, a.dp(6), 0);
    strRow.addView(straightenBar, strLp);

    straightenValue = Ui.label(a, "", 12, mutedColor);
    straightenValue.setGravity(Gravity.END);
    straightenValue.setMinWidth(a.dp(46));
    strRow.addView(straightenValue, -2, -2);

    straightenLabel.setOnClickListener(
        v -> {
          if (Math.abs(edit.straightenDegrees) > 0.05f) {
            HistoryState before = captureState();
            edit.straightenDegrees = 0f;
            pushHistory(before);
            syncCropControls();
            onEditMutated();
            a.haptic(straightenLabel, HapticFeedbackConstants.CLOCK_TICK);
          }
        });
    straightenBar.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          @Override
          public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
            float deg = progress / 10f;
            updateStraightenReadout(deg);
            if (fromUser) {
              edit.straightenDegrees = deg;
              canvasView.pulseRefreshLock();
              updateToolbarButtons();
              canvasView.invalidate();
            }
          }

          @Override
          public void onStartTrackingTouch(SeekBar seekBar) {
            draggingSlider = true;
            sliderStartSnapshot = captureState();
            canvasView.setStraightenGrid(true, false);
            canvasView.updateRefreshLock();
          }

          @Override
          public void onStopTrackingTouch(SeekBar seekBar) {
            canvasView.setStraightenGrid(false, true);
            draggingSlider = false;
            canvasView.updateRefreshLock();
            if (sliderStartSnapshot != null) {
              pushHistory(sliderStartSnapshot);
              sliderStartSnapshot = null;
              updateToolbarButtons();
            }
          }
        });
    panel.addView(strRow, -1, a.dp(34));

    HorizontalScrollView actionScroll = new HorizontalScrollView(a);
    actionScroll.setHorizontalScrollBarEnabled(false);
    DisplayRefresh.requestHighFrameRate(actionScroll);
    LinearLayout actionRow = Ui.row(a);
    actionRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(actionRow, 0, 4, 0, 4);

    TextView rotateChip = makeIconChip(R.drawable.ic_rotate, a.getString(R.string.editor_rotate));
    rotateChip.setOnClickListener(
        v -> {
          HistoryState before = captureState();
          edit.rotate90();
          if (isFlippableAspect(selectedAspectIdx)) {
            aspectPortrait = !aspectPortrait;
          }
          pushHistory(before);
          canvasView.animateRotateFrom(-90f);
          canvasView.animateCropToEdit();
          syncCropControls();
          onEditMutated();
          a.haptic(rotateChip, HapticFeedbackConstants.CLOCK_TICK);
        });
    actionRow.addView(rotateChip, chipLayoutParams());

    TextView flipHChip = makeIconChip(R.drawable.ic_flip, a.getString(R.string.editor_flip_h));
    flipHChip.setOnClickListener(
        v -> {
          HistoryState before = captureState();
          edit.toggleFlipHorizontal();
          pushHistory(before);
          canvasView.animateFlipHorizontal();
          canvasView.animateCropToEdit();
          syncCropControls();
          onEditMutated();
          a.haptic(flipHChip, HapticFeedbackConstants.CLOCK_TICK);
        });
    actionRow.addView(flipHChip, chipLayoutParams());

    TextView flipVChip = makeChip(a.getString(R.string.editor_flip_v), false);
    flipVChip.setOnClickListener(
        v -> {
          HistoryState before = captureState();
          edit.toggleFlipVertical();
          pushHistory(before);
          canvasView.animateFlipVertical();
          canvasView.animateCropToEdit();
          syncCropControls();
          onEditMutated();
          a.haptic(flipVChip, HapticFeedbackConstants.CLOCK_TICK);
        });
    actionRow.addView(flipVChip, chipLayoutParams());

    String[] aspectLabels = {"Free", "Original", "1:1", "4:5", "4:3", "3:2", "16:9"};
    for (int i = 0; i < aspectLabels.length; i++) {
      final int idx = i;
      TextView chip = makeChip(aspectLabels[i], i == 0);
      chip.setOnClickListener(
          v -> {
            HistoryState before = captureState();
            if (selectedAspectIdx == idx && isFlippableAspect(idx)) {
              aspectPortrait = !aspectPortrait;
            } else {
              selectedAspectIdx = idx;
              aspectPortrait = false;
            }
            if (selectedAspectIdx > 0) {
              reapplyAspectLock();
              pushHistory(before);
              canvasView.animateCropToEdit();
              onEditMutated();
            }
            syncAspectChips();
            a.haptic(chip, HapticFeedbackConstants.CLOCK_TICK);
          });
      aspectChips.add(chip);
      actionRow.addView(chip, chipLayoutParams());
    }
    actionScroll.addView(actionRow, -2, -2);
    panel.addView(actionScroll, -1, -2);
    return panel;
  }

  private static boolean isFlippableAspect(int idx) {
    return idx >= 3;
  }

  private String aspectLabelFor(int idx) {
    return switch (idx) {
      case 0 -> "Free";
      case 1 -> "Original";
      case 2 -> "1:1";
      case 3 -> aspectPortrait ? "5:4" : "4:5";
      case 4 -> aspectPortrait ? "3:4" : "4:3";
      case 5 -> aspectPortrait ? "2:3" : "3:2";
      case 6 -> aspectPortrait ? "9:16" : "16:9";
      default -> "Free";
    };
  }

  private float activeAspectRatio() {
    float base =
        switch (selectedAspectIdx) {
          case 0 -> 0f;
          case 1 -> originalOrientedAspect();
          case 2 -> 1f;
          case 3 -> 4f / 5f;
          case 4 -> 4f / 3f;
          case 5 -> 3f / 2f;
          case 6 -> 16f / 9f;
          default -> 0f;
        };
    if (base <= 0f) return 0f;
    return aspectPortrait && isFlippableAspect(selectedAspectIdx) ? 1f / base : base;
  }

  private void reapplyAspectLock() {
    float target = activeAspectRatio();
    if (target <= 0f) return;
    float orientedAspect = originalOrientedAspect();
    float[] rect = PhotoEdit.fitAspectCrop(orientedAspect, target);
    edit.cropLeft = rect[0];
    edit.cropTop = rect[1];
    edit.cropRight = rect[2];
    edit.cropBottom = rect[3];
  }

  private LinearLayout buildAdjustPanel() {
    LinearLayout panel = Ui.column(a);
    Ui.pad(panel, 12, 2, 12, 4);

    LinearLayout activeRow = Ui.row(a);
    activeRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(activeRow, 4, 0, 4, 4);
    adjustActiveLabel = Ui.label(a, ADJUST_LABELS[0], 13, inkColor);
    adjustActiveLabel.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    adjustActiveLabel.setMinWidth(a.dp(76));
    activeRow.addView(adjustActiveLabel, -2, -2);

    adjustActiveBar = new SeekBar(a);
    adjustActiveBar.setMin(-100);
    adjustActiveBar.setMax(100);
    adjustActiveBar.setProgress(0);
    adjustActiveBar.setProgressTintList(ColorStateList.valueOf(primaryColor));
    adjustActiveBar.setThumbTintList(ColorStateList.valueOf(primaryColor));
    var barLp = new LinearLayout.LayoutParams(0, -2, 1f);
    barLp.setMargins(a.dp(6), 0, a.dp(6), 0);
    activeRow.addView(adjustActiveBar, barLp);

    adjustActiveValue = Ui.label(a, "", 12, mutedColor);
    adjustActiveValue.setGravity(Gravity.END);
    adjustActiveValue.setMinWidth(a.dp(38));
    activeRow.addView(adjustActiveValue, -2, -2);

    adjustActiveLabel.setOnClickListener(
        v -> {
          if (Math.abs(getAdjustValue(activeAdjustTool)) > 0.002f) {
            HistoryState before = captureState();
            setAdjustValue(activeAdjustTool, 0f);
            autoApplied = false;
            pendingAutoApply = false;
            pushHistory(before);
            syncAdjustControls();
            canvasView.invalidateFilterOnly();
            updateToolbarButtons();
            a.haptic(adjustActiveLabel, HapticFeedbackConstants.CLOCK_TICK);
          }
        });

    adjustActiveBar.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          @Override
          public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
            updateAdjustReadout(progress);
            if (fromUser) {
              setAdjustValue(activeAdjustTool, progress / 100f);
              autoApplied = false;
              pendingAutoApply = false;
              canvasView.pulseRefreshLock();
              syncAdjustToolChips();
              canvasView.invalidateFilterOnly();
              updateToolbarButtons();
            }
          }

          @Override
          public void onStartTrackingTouch(SeekBar seekBar) {
            draggingSlider = true;
            sliderStartSnapshot = captureState();
            canvasView.updateRefreshLock();
          }

          @Override
          public void onStopTrackingTouch(SeekBar seekBar) {
            draggingSlider = false;
            canvasView.updateRefreshLock();
            if (sliderStartSnapshot != null) {
              pushHistory(sliderStartSnapshot);
              sliderStartSnapshot = null;
              updateToolbarButtons();
            }
          }
        });
    panel.addView(activeRow, -1, a.dp(38));

    HorizontalScrollView toolScroll = new HorizontalScrollView(a);
    toolScroll.setHorizontalScrollBarEnabled(false);
    DisplayRefresh.requestHighFrameRate(toolScroll);
    LinearLayout toolRow = Ui.row(a);
    toolRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(toolRow, 0, 4, 0, 4);

    autoChip = makeIconChip(R.drawable.ic_auto_fix, a.getString(R.string.editor_auto));
    autoChip.setOnClickListener(
        v -> {
          if (!autoEnhanceReady) {
            pendingAutoApply = !pendingAutoApply;
            a.haptic(autoChip, HapticFeedbackConstants.CLOCK_TICK);
            return;
          }
          toggleAutoEnhance();
          a.haptic(autoChip, HapticFeedbackConstants.CLOCK_TICK);
        });
    toolRow.addView(autoChip, chipLayoutParams());

    for (int i = 0; i < ADJUST_LABELS.length; i++) {
      final int idx = i;
      TextView chip = makeChip(ADJUST_LABELS[i], i == 0);
      chip.setOnClickListener(
          v -> {
            activeAdjustTool = idx;
            syncAdjustControls();
            a.haptic(chip, HapticFeedbackConstants.CLOCK_TICK);
          });
      adjustToolChips.add(chip);
      toolRow.addView(chip, chipLayoutParams());
    }
    toolScroll.addView(toolRow, -2, -2);
    panel.addView(toolScroll, -1, -2);
    return panel;
  }

  private LinearLayout buildFilterPanel() {
    LinearLayout panel = Ui.column(a);
    Ui.pad(panel, 12, 2, 12, 4);

    filterStrengthRow = Ui.row(a);
    filterStrengthRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(filterStrengthRow, 4, 0, 4, 2);
    filterStrengthLabel = Ui.label(a, a.getString(R.string.editor_strength), 12, inkColor);
    filterStrengthLabel.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    filterStrengthRow.addView(filterStrengthLabel, -2, -2);

    filterStrengthBar = new SeekBar(a);
    filterStrengthBar.setMin(0);
    filterStrengthBar.setMax(100);
    filterStrengthBar.setProgress(100);
    filterStrengthBar.setProgressTintList(ColorStateList.valueOf(primaryColor));
    filterStrengthBar.setThumbTintList(ColorStateList.valueOf(primaryColor));
    var fLp = new LinearLayout.LayoutParams(0, -2, 1f);
    fLp.setMargins(a.dp(6), 0, a.dp(6), 0);
    filterStrengthRow.addView(filterStrengthBar, fLp);

    filterStrengthValue = Ui.label(a, "", 12, mutedColor);
    filterStrengthValue.setGravity(Gravity.END);
    filterStrengthValue.setMinWidth(a.dp(42));
    filterStrengthRow.addView(filterStrengthValue, -2, -2);

    filterStrengthBar.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          @Override
          public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
            filterStrengthValue.setText(a.getString(R.string.editor_value_pct, progress));
            if (fromUser) {
              edit.filterStrength = progress / 100f;
              canvasView.pulseRefreshLock();
              canvasView.invalidateFilterOnly();
              updateToolbarButtons();
            }
          }

          @Override
          public void onStartTrackingTouch(SeekBar seekBar) {
            draggingSlider = true;
            sliderStartSnapshot = captureState();
            canvasView.updateRefreshLock();
          }

          @Override
          public void onStopTrackingTouch(SeekBar seekBar) {
            draggingSlider = false;
            canvasView.updateRefreshLock();
            if (sliderStartSnapshot != null) {
              pushHistory(sliderStartSnapshot);
              sliderStartSnapshot = null;
              updateToolbarButtons();
            }
          }
        });
    panel.addView(filterStrengthRow, -1, a.dp(32));

    HorizontalScrollView scroll = new HorizontalScrollView(a);
    scroll.setHorizontalScrollBarEnabled(false);
    DisplayRefresh.requestHighFrameRate(scroll);
    LinearLayout row = Ui.row(a);
    Ui.pad(row, 0, 2, 0, 2);
    int cardSize = a.dp(54);
    int borderPad = a.dp(2);

    for (PhotoEdit.Filter f : PhotoEdit.Filter.values()) {
      LinearLayout card = Ui.column(a);
      card.setGravity(Gravity.CENTER_HORIZONTAL);
      Ui.pad(card, 3, 2, 3, 2);

      FrameLayout borderWrap = new FrameLayout(a);
      borderWrap.setPadding(borderPad, borderPad, borderPad, borderPad);
      filterCardBorders.add(borderWrap);

      ImageView thumb = new ImageView(a);
      thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
      if (filterThumb != null && !filterThumb.isRecycled()) {
        thumb.setImageBitmap(filterThumb);
      } else {
        thumb.setBackgroundColor(tileColor);
      }
      if (f != PhotoEdit.Filter.ORIGINAL) {
        thumb.setColorFilter(
            new ColorMatrixColorFilter(new ColorMatrix(PhotoEdit.filterMatrixValues(f, 1f))));
      }
      thumb.setClipToOutline(true);
      thumb.setOutlineProvider(
          new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View v, android.graphics.Outline outline) {
              outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), a.dp(8));
            }
          });
      filterThumbViews.add(thumb);
      borderWrap.addView(thumb, cardSize, cardSize);
      card.addView(borderWrap, -2, -2);

      TextView label = Ui.label(a, f.label, 11, inkColor);
      label.setGravity(Gravity.CENTER);
      Ui.pad(label, 0, 4, 0, 0);
      filterLabels.add(label);
      card.addView(label, -2, -2);

      card.setOnClickListener(
          v -> {
            if (edit.filter != f) {
              HistoryState before = captureState();
              edit.filter = f;
              if (f != PhotoEdit.Filter.ORIGINAL && edit.filterStrength < 0.05f) {
                edit.filterStrength = 1f;
              }
              pushHistory(before);
              syncFilterControls();
              canvasView.invalidateFilterOnly();
              updateToolbarButtons();
              a.haptic(card, HapticFeedbackConstants.CLOCK_TICK);
            }
          });
      var cardLp = new LinearLayout.LayoutParams(-2, -2);
      cardLp.setMarginEnd(a.dp(6));
      row.addView(card, cardLp);
    }
    scroll.addView(row, -2, -2);
    panel.addView(scroll, -1, -2);
    return panel;
  }

  private TextView makeChip(String text, boolean selected) {
    TextView chip = Ui.label(a, text, 12, selected ? onPrimaryColor : inkColor);
    chip.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    chip.setGravity(Gravity.CENTER);
    Ui.pad(chip, 13, 7, 13, 7);
    chip.setMinHeight(a.dp(34));
    chip.setBackground(Ui.shape(selected ? primaryColor : tileColor, a.dp(17)));
    return chip;
  }

  private TextView makeIconChip(int iconRes, String text) {
    TextView chip = makeChip(text, false);
    var drawable = androidx.core.content.ContextCompat.getDrawable(a, iconRes);
    if (drawable != null) {
      int size = a.dp(16);
      drawable = drawable.mutate();
      drawable.setBounds(0, 0, size, size);
      drawable.setTint(inkColor);
      chip.setCompoundDrawablesRelative(drawable, null, null, null);
      chip.setCompoundDrawablePadding(a.dp(5));
    }
    return chip;
  }

  private LinearLayout.LayoutParams chipLayoutParams() {
    var lp = new LinearLayout.LayoutParams(-2, -2);
    lp.setMarginEnd(a.dp(7));
    return lp;
  }

  private void styleChip(TextView chip, boolean selected, boolean dirty) {
    chip.setTextColor(selected ? onPrimaryColor : inkColor);
    if (selected) {
      chip.setBackground(Ui.shape(primaryColor, a.dp(17)));
    } else if (dirty) {
      GradientDrawable bg = new GradientDrawable();
      bg.setColor(tileColor);
      bg.setCornerRadius(a.dp(17));
      bg.setStroke(a.dp(1.5f), primaryColor);
      chip.setBackground(bg);
    } else {
      chip.setBackground(Ui.shape(tileColor, a.dp(17)));
    }
    var compound = chip.getCompoundDrawablesRelative()[0];
    if (compound != null) compound.setTint(selected ? onPrimaryColor : inkColor);
  }

  private void toggleAutoEnhance() {
    HistoryState before = captureState();
    if (autoApplied) {
      edit.exposure = 0f;
      edit.brightness = 0f;
      edit.contrast = 0f;
      edit.saturation = 0f;
      autoApplied = false;
    } else {
      edit.exposure = autoEnhanceParams[0];
      edit.brightness = autoEnhanceParams[1];
      edit.contrast = autoEnhanceParams[2];
      edit.saturation = autoEnhanceParams[3];
      autoApplied = true;
    }
    pushHistory(before);
    syncAdjustControls();
    canvasView.invalidateFilterOnly();
    updateToolbarButtons();
  }

  private void selectTab(int tab) {
    int prevTab = activeTab;
    activeTab = tab;
    if (tab != TAB_CROP) {
      canvasView.cancelActiveCropDrag();
    }
    LinearLayout[] panels = {cropPanel, adjustPanel, filterPanel};
    int dur = a.settings.duration(170);
    boolean startedPanelAnim = false;
    for (int i = 0; i < 3; i++) {
      boolean active = i == tab;
      LinearLayout panel = panels[i];
      panel.animate().setListener(null).setUpdateListener(null).cancel();
      if (active) {
        panel.setVisibility(View.VISIBLE);
        if (prevTab != tab && dur > 0) {
          startedPanelAnim = true;
          tabAnimating = true;
          updateChromeRefreshLock();
          float dir = tab > prevTab ? 1f : -1f;
          panel.setAlpha(0f);
          panel.setTranslationX(dir * a.dp(14));
          panel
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
                      panel.animate().setListener(null).setUpdateListener(null);
                      tabAnimating = false;
                      updateChromeRefreshLock();
                    }
                  })
              .start();
        } else {
          panel.setAlpha(1f);
          panel.setTranslationX(0f);
        }
      } else {
        panel.setAlpha(1f);
        panel.setTranslationX(0f);
        panel.setVisibility(View.GONE);
      }
      modeTabs[i].setTextColor(active ? onPrimaryColor : inkColor);
      modeTabs[i].setBackground(Ui.shape(active ? primaryColor : tileColor, a.dp(20)));
    }
    if (!startedPanelAnim) {
      tabAnimating = false;
      updateChromeRefreshLock();
    }
    canvasView.setCropModeAnimated(tab == TAB_CROP, prevTab != tab);
    if (tab == TAB_CROP) canvasView.resetInspectZoomAnimated();
    updateDimsBadge();
  }

  private float originalOrientedAspect() {
    if (preview == null || preview.getWidth() <= 0 || preview.getHeight() <= 0) return 1f;
    boolean swapped = edit.rotationDegrees % 180 != 0;
    float w = swapped ? preview.getHeight() : preview.getWidth();
    float h = swapped ? preview.getWidth() : preview.getHeight();
    return h > 0f ? w / h : 1f;
  }

  private float getAdjustValue(int index) {
    return switch (index) {
      case 0 -> edit.exposure;
      case 1 -> edit.brightness;
      case 2 -> edit.contrast;
      case 3 -> edit.saturation;
      case 4 -> edit.warmth;
      case 5 -> edit.tint;
      case 6 -> edit.fade;
      case 7 -> edit.vignette;
      default -> 0f;
    };
  }

  private void setAdjustValue(int index, float val) {
    switch (index) {
      case 0 -> edit.exposure = val;
      case 1 -> edit.brightness = val;
      case 2 -> edit.contrast = val;
      case 3 -> edit.saturation = val;
      case 4 -> edit.warmth = val;
      case 5 -> edit.tint = val;
      case 6 -> edit.fade = val;
      case 7 -> edit.vignette = val;
    }
  }

  private static boolean isUnidirectionalTool(int index) {
    return index == 6 || index == 7; // Fade, Vignette
  }

  private void updateAdjustReadout(int progress) {
    adjustActiveValue.setText(
        a.getString(
            progress > 0 ? R.string.editor_value_signed : R.string.editor_value_int, progress));
  }

  private void updateStraightenReadout(float deg) {
    if (Math.abs(deg) < 0.05f) deg = 0f;
    straightenValue.setText(
        a.getString(
            deg > 0.05f ? R.string.editor_value_deg_signed : R.string.editor_value_deg, deg));
  }

  private void updateDimsBadge() {
    int baseW =
        sourceExportWidth > 0
            ? sourceExportWidth
            : (preview != null && !preview.isRecycled() ? preview.getWidth() : 0);
    int baseH =
        sourceExportHeight > 0
            ? sourceExportHeight
            : (preview != null && !preview.isRecycled() ? preview.getHeight() : 0);
    if (activeTab != TAB_CROP || baseW <= 0 || baseH <= 0) {
      dimsBadge.setVisibility(View.GONE);
      return;
    }
    boolean swapped = edit.rotationDegrees % 180 != 0;
    int ow = swapped ? baseH : baseW;
    int oh = swapped ? baseW : baseH;
    int cw = Math.max(1, Math.round((edit.cropRight - edit.cropLeft) * ow));
    int ch = Math.max(1, Math.round((edit.cropBottom - edit.cropTop) * oh));
    dimsBadge.setText(a.getString(R.string.editor_dims_format, cw, ch));
    dimsBadge.setVisibility(View.VISIBLE);
  }

  private void onEditMutated() {
    updateDimsBadge();
    updateToolbarButtons();
    canvasView.invalidate();
  }

  private void updateToolbarButtons() {
    boolean dirty = edit.hasEdits();
    boolean busy = saving || draggingSlider;
    resetButton.setEnabled(dirty && !saving);
    resetButton.setAlpha(dirty && !saving ? 1f : 0.42f);
    saveButton.setEnabled(dirty && !saving);
    saveButton.setAlpha(dirty && !saving ? 1f : 0.42f);
    compareButton.setVisibility(dirty && !saving ? View.VISIBLE : View.GONE);

    boolean canUndo = !undoStack.isEmpty() && !busy;
    undoButton.setEnabled(canUndo);
    undoButton.setAlpha(canUndo ? 1f : 0.35f);
    boolean canRedo = !redoStack.isEmpty() && !busy;
    redoButton.setEnabled(canRedo);
    redoButton.setAlpha(canRedo ? 1f : 0.35f);
  }

  private void syncAspectChips() {
    for (int i = 0; i < aspectChips.size(); i++) {
      TextView chip = aspectChips.get(i);
      chip.setText(aspectLabelFor(i));
      styleChip(chip, i == selectedAspectIdx, false);
    }
  }

  private void syncCropControls() {
    int p = Math.round(edit.straightenDegrees * 10f);
    straightenBar.setProgress(p);
    updateStraightenReadout(edit.straightenDegrees);
    syncAspectChips();
    updateDimsBadge();
  }

  private void syncAdjustToolChips() {
    if (autoChip != null) styleChip(autoChip, autoApplied, false);
    for (int i = 0; i < adjustToolChips.size(); i++) {
      boolean selected = i == activeAdjustTool;
      boolean modified = Math.abs(getAdjustValue(i)) > 0.002f;
      styleChip(adjustToolChips.get(i), selected, modified);
    }
  }

  private void syncAdjustControls() {
    adjustActiveLabel.setText(ADJUST_LABELS[activeAdjustTool]);
    int min = isUnidirectionalTool(activeAdjustTool) ? 0 : -100;
    int val = Math.round(getAdjustValue(activeAdjustTool) * 100f);
    adjustActiveBar.setMin(min);
    adjustActiveBar.setMax(100);
    adjustActiveBar.setProgress(Math.max(min, Math.min(100, val)));
    updateAdjustReadout(val);
    syncAdjustToolChips();
  }

  private void syncFilterControls() {
    PhotoEdit.Filter[] values = PhotoEdit.Filter.values();
    boolean hasFilter = edit.filter != PhotoEdit.Filter.ORIGINAL;
    float targetAlpha = hasFilter ? 1f : 0f;
    int dur = a.settings.duration(140);
    filterStrengthRow.animate().cancel();
    if (dur > 0) {
      if (hasFilter) filterStrengthRow.setVisibility(View.VISIBLE);
      filterStrengthRow
          .animate()
          .alpha(targetAlpha)
          .setDuration(dur)
          .setInterpolator(Motion.DECELERATE)
          .withEndAction(
              () -> {
                if (edit.filter == PhotoEdit.Filter.ORIGINAL) {
                  filterStrengthRow.setVisibility(View.INVISIBLE);
                }
              })
          .start();
    } else {
      filterStrengthRow.setAlpha(targetAlpha);
      filterStrengthRow.setVisibility(hasFilter ? View.VISIBLE : View.INVISIBLE);
    }
    int pct = Math.round(edit.filterStrength * 100f);
    filterStrengthBar.setProgress(pct);
    filterStrengthValue.setText(a.getString(R.string.editor_value_pct, pct));
    for (int i = 0; i < values.length; i++) {
      boolean selected = values[i] == edit.filter;
      View border = filterCardBorders.get(i);
      if (selected) {
        GradientDrawable ring = new GradientDrawable();
        ring.setColor(0x00000000);
        ring.setCornerRadius(a.dp(10));
        ring.setStroke(a.dp(2), primaryColor);
        border.setBackground(ring);
      } else {
        border.setBackground(null);
      }
      TextView label = filterLabels.get(i);
      label.setTextColor(selected ? primaryColor : inkColor);
      label.setTypeface(
          selected
              ? android.graphics.Typeface.DEFAULT_BOLD
              : android.graphics.Typeface.DEFAULT);
    }
  }

  private void syncAllControls() {
    syncCropControls();
    syncAdjustControls();
    syncFilterControls();
    updateToolbarButtons();
    canvasView.invalidateFilterOnly();
  }

  private void saveCopy() {
    if (saving || closed || !edit.hasEdits() || a.ioExecutor.isShutdown()) return;
    saving = true;
    saveButton.setText(R.string.editor_saving);
    updateToolbarButtons();
    PhotoEdit snapshot = edit.copy();
    final Context appCtx = a.getApplicationContext();
    try {
      a.ioExecutor.execute(
          () -> {
            Bitmap full = null;
            Bitmap rendered = null;
            boolean ownsFull = false;
            ContentResolver resolver = appCtx.getContentResolver();
            Uri pendingUri = null;
            try {
              SaveSource source = decodeSourceForSave(appCtx);
              byte[] jxlExif = source != null ? source.jxlExif() : null;
              if (source != null && source.bitmap() != null) {
                full = source.bitmap();
                ownsFull = true;
              } else if (preview != null && !preview.isRecycled()) {
                full = preview;
              } else {
                throw new IOException("No image data available");
              }
              rendered = PhotoEdit.renderEditedBitmap(full, snapshot);
              if (rendered == null) throw new IOException("Render failed");
              String displayName =
                  PhotoEdit.editedFileName(item.name(), System.currentTimeMillis() / 1000L);
              ContentValues values = new ContentValues();
              values.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
              values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
              values.put(
                  MediaStore.Images.Media.RELATIVE_PATH,
                  Environment.DIRECTORY_PICTURES + "/Rosper");
              values.put(MediaStore.Images.Media.IS_PENDING, 1);
              pendingUri =
                  resolver.insert(
                      MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                      values);
              if (pendingUri == null) throw new IOException("MediaStore insert returned null");
              try (OutputStream out = resolver.openOutputStream(pendingUri)) {
                if (out == null || !rendered.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                  throw new IOException("Failed to write edited JPEG");
                }
              }
              copyExifMetadata(
                  appCtx,
                  resolver,
                  item,
                  jxlExif,
                  pendingUri,
                  rendered.getWidth(),
                  rendered.getHeight());
              ContentValues ready = new ContentValues(1);
              ready.put(MediaStore.Images.Media.IS_PENDING, 0);
              resolver.update(pendingUri, ready, null, null);
              Uri finalUri = pendingUri;
              main.post(
                  () -> {
                    saving = false;
                    if (closed || forceClosed || a.isDestroyed()) return;
                    closed = true;
                    canvasView.stopAllAnimations();
                    animateOut(() -> onSaved.accept(finalUri));
                  });
            } catch (Exception | OutOfMemoryError e) {
              if (pendingUri != null) {
                try {
                  resolver.delete(pendingUri, null, null);
                } catch (RuntimeException ignored) {
                }
              }
              main.post(
                  () -> {
                    saving = false;
                    if (closed || forceClosed || a.isDestroyed()) return;
                    saveButton.setText(R.string.editor_save_copy);
                    updateToolbarButtons();
                    a.toast(
                        String.format(
                            Locale.ROOT,
                            "Couldn’t save copy%s",
                            e.getMessage() != null ? ": " + e.getMessage() : ""));
                  });
            } finally {
              if (rendered != null) rendered.recycle();
              if (ownsFull && full != null) full.recycle();
            }
          });
    } catch (RejectedExecutionException ignored) {
      saving = false;
      saveButton.setText(R.string.editor_save_copy);
      updateToolbarButtons();
    }
  }

  private static InputStream openExifInputStream(
      Context ctx, ContentResolver resolver, Uri uri) throws IOException {
    Uri original = Library.originalContentUri(ctx, uri);
    if (!Objects.equals(original, uri)) {
      try {
        InputStream in = resolver.openInputStream(original);
        if (in != null) return in;
      } catch (SecurityException
          | UnsupportedOperationException
          | IllegalArgumentException ignored) {
        // Fall back to standard URI when provider rejects requireOriginal.
      }
    }
    return resolver.openInputStream(uri);
  }

  private static void copyExifMetadata(
      Context ctx,
      ContentResolver resolver,
      Library.Item sourceItem,
      byte[] preloadedJxlExif,
      Uri destUri,
      int outW,
      int outH) {
    String[] tags = {
      ExifInterface.TAG_DATETIME,
      ExifInterface.TAG_DATETIME_ORIGINAL,
      ExifInterface.TAG_DATETIME_DIGITIZED,
      ExifInterface.TAG_OFFSET_TIME,
      ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
      ExifInterface.TAG_MAKE,
      ExifInterface.TAG_MODEL,
      ExifInterface.TAG_LENS_MAKE,
      ExifInterface.TAG_LENS_MODEL,
      ExifInterface.TAG_EXPOSURE_TIME,
      ExifInterface.TAG_F_NUMBER,
      ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
      ExifInterface.TAG_FOCAL_LENGTH,
      ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
      ExifInterface.TAG_GPS_LATITUDE,
      ExifInterface.TAG_GPS_LATITUDE_REF,
      ExifInterface.TAG_GPS_LONGITUDE,
      ExifInterface.TAG_GPS_LONGITUDE_REF,
      ExifInterface.TAG_GPS_ALTITUDE,
      ExifInterface.TAG_GPS_ALTITUDE_REF
    };
    ExifInterface srcExif = null;
    try {
      if (sourceItem.jxl()) {
        byte[] tiff = preloadedJxlExif;
        if (tiff == null) {
          try (Images.Session session = new Images.Session(ctx, sourceItem, 64, -1)) {
            tiff = session.exifBytes();
          } catch (Exception | OutOfMemoryError ignored) {
          }
        }
        if (tiff != null && tiff.length > 0) {
          srcExif = new ExifInterface(new ByteArrayInputStream(tiff));
        }
      } else {
        try (InputStream in = openExifInputStream(ctx, resolver, sourceItem.uri())) {
          if (in != null) srcExif = new ExifInterface(in);
        }
      }
    } catch (IOException | RuntimeException ignored) {
    }
    try (ParcelFileDescriptor outFd = resolver.openFileDescriptor(destUri, "rw")) {
      if (outFd == null) return;
      ExifInterface dstExif = new ExifInterface(outFd.getFileDescriptor());
      if (srcExif != null) {
        for (String tag : tags) {
          String val = srcExif.getAttribute(tag);
          if (val != null) dstExif.setAttribute(tag, val);
        }
      }
      dstExif.setAttribute(
          ExifInterface.TAG_ORIENTATION, String.valueOf(ExifInterface.ORIENTATION_NORMAL));
      dstExif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, String.valueOf(outW));
      dstExif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, String.valueOf(outH));
      dstExif.setAttribute(ExifInterface.TAG_SOFTWARE, "Rosper");
      dstExif.saveAttributes();
    } catch (IOException | RuntimeException ignored) {
    }
  }

  private SaveSource decodeSourceForSave(Context ctx) {
    if (!item.jxl()) {
      try {
        Bitmap decoded =
            ImageDecoder.decodeBitmap(
                Images.source(ctx, item),
                (decoder, info, src) -> {
                  decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                  int w = info.getSize().getWidth();
                  int h = info.getSize().getHeight();
                  int[] capped =
                      PhotoEdit.exportSourceDimensions(w, h, PhotoEdit.MAX_EXPORT_EDGE);
                  if (capped[0] != w || capped[1] != h) {
                    decoder.setTargetSize(capped[0], capped[1]);
                  }
                });
        if (decoded != null) return new SaveSource(decoded, null);
      } catch (IOException | IllegalArgumentException | OutOfMemoryError ignored) {
      }
    }
    if (item.cameraRaw()) {
      try {
        Bitmap raw = Images.rawPreview(ctx, item, PhotoEdit.MAX_EXPORT_EDGE);
        if (raw != null) return new SaveSource(raw, null);
      } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
      }
    }
    try (Images.Session session = new Images.Session(ctx, item, PhotoEdit.MAX_EXPORT_EDGE, 1)) {
      byte[] jxlExif = null;
      if (item.jxl()) {
        try {
          jxlExif = session.exifBytes();
        } catch (IOException | RuntimeException ignored) {
        }
      }
      return new SaveSource(session.render(0), jxlExif);
    } catch (Exception | OutOfMemoryError ignored) {
      return null;
    }
  }

  void requestClose() {
    if (saving || closed) return;
    if (!edit.hasEdits()) {
      closeNow();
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
                  closeNow();
                })
            .setOnDismissListener(
                d -> {
                  if (discardDialog == d) discardDialog = null;
                })
            .show();
  }

  void forceClose() {
    forceClosed = true;
    closed = true;
    canvasView.stopAllAnimations();
    if (discardDialog != null && discardDialog.isShowing()) discardDialog.dismiss();
    discardDialog = null;
    toolbar.animate().setListener(null).setUpdateListener(null).cancel();
    bottomDock.animate().setListener(null).setUpdateListener(null).cancel();
    canvasView.animate().setListener(null).setUpdateListener(null).cancel();
    beforeBadge.animate().setListener(null).setUpdateListener(null).cancel();
    filterStrengthRow.animate().setListener(null).setUpdateListener(null).cancel();
    for (LinearLayout panel : new LinearLayout[] {cropPanel, adjustPanel, filterPanel}) {
      panel.animate().setListener(null).setUpdateListener(null).cancel();
    }
    view.animate().setListener(null).setUpdateListener(null).cancel();
    releaseAllRefreshLocks();
    disposeThumbnails();
  }

  private void closeNow() {
    if (closed) return;
    closed = true;
    canvasView.stopAllAnimations();
    animateOut(onClose);
  }

  /** Interactive preview canvas with unified nanosecond ValueAnimator engine. */
  @SuppressLint("ViewConstructor")
  private final class EditorCanvas extends View {
    private final Paint imagePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint vignettePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scrimPaint = new Paint();
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fineGridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix drawMatrix = new Matrix();
    private final RectF displayRect = new RectF();
    private final RectF cropScreen = new RectF();
    private final RectF vigRect = new RectF();
    private final ColorMatrix colorMatrix = new ColorMatrix();
    private ColorMatrixColorFilter activeFilter;
    private Shader cachedVigShader;
    private float cachedVigLevel = -1f, cachedVigL, cachedVigT, cachedVigR, cachedVigB;

    private final float cornerHitRadius, edgeHitRadius, padPx, handleLen, midBarLen;
    private int activeHandle = HANDLE_NONE;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private float lastTouchX, lastTouchY;
    private float orientedScreenW, orientedScreenH;
    private HistoryState cropStartSnapshot;

    private final GestureDetector inspectDetector;
    private ValueAnimator animDriver;
    private boolean draggingCrop, draggingInspect, canvasLockHeld;

    // 1. Discrete 90-degree rotation
    private boolean rotAnimating;
    private long rotAnimStartNanos;
    private int rotAnimDurationMs;
    private float rotStartDeg, visualRotOffset;

    // 2. Smooth horizontal / vertical flip scale [-1..1]
    private boolean flipXAnimating, flipYAnimating;
    private long flipXStartNanos, flipYStartNanos;
    private int flipXDurMs, flipYDurMs;
    private float flipXFrom = 1f, visualFlipX = 1f;
    private float flipYFrom = 1f, visualFlipY = 1f;

    // 3. Crop rect animation
    private boolean cropRectAnimating;
    private long cropRectStartNanos;
    private int cropRectDurMs;
    private float fromCropL = 0f, fromCropT = 0f, fromCropR = 1f, fromCropB = 1f;
    private float visCropL = 0f, visCropT = 0f, visCropR = 1f, visCropB = 1f;

    // 4. Crop <-> Preview zoom-and-overlay blend (1 = Crop view, 0 = Preview view)
    private boolean cropModeAnimating;
    private long cropModeStartNanos;
    private int cropModeDurMs;
    private float cropViewFrom = 1f, cropViewTarget = 1f, cropViewBlend = 1f;

    // 5. Inspect zoom & pan in Adjust / Filter tabs
    private boolean inspectAnimating;
    private long inspectStartNanos;
    private int inspectDurMs;
    private float inspectZoomFrom = 1f,
        inspectZoomTarget = 1f,
        inspectZoom = 1f,
        inspectPanXFrom,
        inspectPanXTarget,
        inspectPanX,
        inspectPanYFrom,
        inspectPanYTarget,
        inspectPanY;

    // 6. Straighten 9x9 alignment grid fade
    private boolean fineGridAnimating;
    private long fineGridStartNanos;
    private int fineGridDurMs;
    private float fineGridFrom, fineGridTarget, fineGridAlpha;

    EditorCanvas(MainActivity c) {
      super(c);
      scrimPaint.setColor(0x99000000);
      borderPaint.setColor(0xFFFFFFFF);
      borderPaint.setStyle(Paint.Style.STROKE);
      borderPaint.setStrokeWidth(c.dp(1.5f));
      gridPaint.setColor(0x66FFFFFF);
      gridPaint.setStyle(Paint.Style.STROKE);
      gridPaint.setStrokeWidth(Math.max(1f, c.dp(1)));
      fineGridPaint.setColor(0x55FFFFFF);
      fineGridPaint.setStyle(Paint.Style.STROKE);
      fineGridPaint.setStrokeWidth(Math.max(1f, c.dp(0.75f)));
      handlePaint.setColor(0xFFFFFFFF);
      handlePaint.setStyle(Paint.Style.STROKE);
      handlePaint.setStrokeCap(Paint.Cap.ROUND);
      handlePaint.setStrokeWidth(c.dp(3.5f));
      handleLen = c.dp(18);
      midBarLen = c.dp(20);
      cornerHitRadius = c.dp(28);
      edgeHitRadius = c.dp(22);
      padPx = c.dp(16);
      inspectDetector =
          new GestureDetector(
              c,
              new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDown(MotionEvent e) {
                  return true;
                }

                @Override
                public boolean onDoubleTap(MotionEvent e) {
                  if (inspectZoomTarget > 1.05f || inspectZoom > 1.05f) {
                    animateInspectTo(1f, 0f, 0f);
                  } else {
                    float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
                    float targetX = (cx - e.getX()) * 1.5f;
                    float targetY = (cy - e.getY()) * 1.5f;
                    float maxPanX = Math.max(0f, displayRect.width() * 0.5f * 1.5f);
                    float maxPanY = Math.max(0f, displayRect.height() * 0.5f * 1.5f);
                    targetX = Math.max(-maxPanX, Math.min(maxPanX, targetX));
                    targetY = Math.max(-maxPanY, Math.min(maxPanY, targetY));
                    animateInspectTo(2.5f, targetX, targetY);
                  }
                  c.haptic(EditorCanvas.this, HapticFeedbackConstants.CLOCK_TICK);
                  return true;
                }

                @Override
                public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                  if (inspectZoom > 1.05f) {
                    inspectAnimating = false;
                    inspectZoomTarget = inspectZoom;
                    if (!draggingInspect) {
                      draggingInspect = true;
                      ensureAnimDriver();
                    }
                    inspectPanX -= dx;
                    inspectPanY -= dy;
                    clampInspectPan();
                    inspectPanXTarget = inspectPanX;
                    inspectPanYTarget = inspectPanY;
                    pulseRefreshLock();
                    invalidate();
                    return true;
                  }
                  return false;
                }
              });
      invalidateFilterOnly();
    }

    private boolean hasActiveCanvasAnimations() {
      return rotAnimating
          || flipXAnimating
          || flipYAnimating
          || cropRectAnimating
          || cropModeAnimating
          || inspectAnimating
          || fineGridAnimating;
    }

    void updateRefreshLock() {
      boolean active =
          !forceClosed
              && (hasActiveCanvasAnimations() || draggingCrop || draggingInspect || draggingSlider);
      if (active && (!canvasLockHeld || !a.motionRefreshLock.hasHolder(canvasLockToken))) {
        canvasLockHeld = true;
        a.motionRefreshLock.acquire(canvasLockToken, motionAnchor());
      } else if (!active && canvasLockHeld) {
        canvasLockHeld = false;
        a.motionRefreshLock.release(canvasLockToken);
      }
    }

    void pulseRefreshLock() {
      if (canvasLockHeld && !forceClosed) {
        View anchor = motionAnchor();
        if (!a.motionRefreshLock.hasHolder(canvasLockToken)) {
          a.motionRefreshLock.acquire(canvasLockToken, anchor);
        }
        a.motionRefreshLock.pulse(canvasLockToken, anchor);
      }
    }

    void releaseRefreshLock() {
      draggingCrop = false;
      draggingInspect = false;
      canvasLockHeld = false;
      a.motionRefreshLock.release(canvasLockToken);
    }

    void cancelActiveCropDrag() {
      if (activeHandle == HANDLE_NONE && !draggingCrop) return;
      activeHandle = HANDLE_NONE;
      activePointerId = MotionEvent.INVALID_POINTER_ID;
      draggingCrop = false;
      if (cropStartSnapshot != null) {
        pushHistory(cropStartSnapshot);
        cropStartSnapshot = null;
        updateToolbarButtons();
      }
      updateRefreshLock();
    }

    private void stopAnimDriver() {
      if (animDriver != null) {
        ValueAnimator driver = animDriver;
        animDriver = null;
        driver.removeAllUpdateListeners();
        driver.removeAllListeners();
        driver.cancel();
      }
    }

    private void ensureAnimDriver() {
      if (!hasActiveCanvasAnimations()) {
        stopAnimDriver();
        updateRefreshLock();
        return;
      }
      updateRefreshLock();
      if (animDriver != null && animDriver.isRunning()) {
        return;
      }
      stopAnimDriver();
      ValueAnimator driver = ValueAnimator.ofFloat(0f, 1f);
      driver.setDuration(1000L);
      driver.setRepeatCount(ValueAnimator.INFINITE);
      driver.setInterpolator(null);
      driver.addUpdateListener(
          v -> {
            if (animDriver == driver) {
              stepAnimations(System.nanoTime());
            }
          });
      driver.addListener(
          new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
              if (animDriver != driver) return;
              animDriver = null;
              finishAllActiveCanvasAnimations();
            }
          });
      animDriver = driver;
      driver.start();
    }

    private void finishAllActiveCanvasAnimations() {
      rotAnimating = false;
      visualRotOffset = 0f;
      flipXAnimating = false;
      visualFlipX = 1f;
      flipYAnimating = false;
      visualFlipY = 1f;
      cropRectAnimating = false;
      visCropL = edit.cropLeft;
      visCropT = edit.cropTop;
      visCropR = edit.cropRight;
      visCropB = edit.cropBottom;
      cropModeAnimating = false;
      cropViewBlend = cropViewTarget;
      inspectAnimating = false;
      inspectZoom = inspectZoomTarget;
      inspectPanX = inspectPanXTarget;
      inspectPanY = inspectPanYTarget;
      fineGridAnimating = false;
      fineGridAlpha = fineGridTarget;
      invalidate();
      updateRefreshLock();
    }

    private void stepAnimations(long frameTimeNanos) {
      boolean anyActive = false;

      if (rotAnimating) {
        float elapsed = Math.max(0f, (frameTimeNanos - rotAnimStartNanos) * 1e-6f);
        float frac = rotAnimDurationMs > 0 ? Math.min(1f, elapsed / rotAnimDurationMs) : 1f;
        if (frac >= 1f) {
          rotAnimating = false;
          visualRotOffset = 0f;
        } else {
          visualRotOffset = rotStartDeg * (1f - Motion.EMPHASIZED.getInterpolation(frac));
          anyActive = true;
        }
      }

      if (flipXAnimating) {
        float elapsed = Math.max(0f, (frameTimeNanos - flipXStartNanos) * 1e-6f);
        float frac = flipXDurMs > 0 ? Math.min(1f, elapsed / flipXDurMs) : 1f;
        if (frac >= 1f) {
          flipXAnimating = false;
          visualFlipX = 1f;
        } else {
          float eased = Motion.EMPHASIZED.getInterpolation(frac);
          visualFlipX = flipXFrom + (1f - flipXFrom) * eased;
          anyActive = true;
        }
      }

      if (flipYAnimating) {
        float elapsed = Math.max(0f, (frameTimeNanos - flipYStartNanos) * 1e-6f);
        float frac = flipYDurMs > 0 ? Math.min(1f, elapsed / flipYDurMs) : 1f;
        if (frac >= 1f) {
          flipYAnimating = false;
          visualFlipY = 1f;
        } else {
          float eased = Motion.EMPHASIZED.getInterpolation(frac);
          visualFlipY = flipYFrom + (1f - flipYFrom) * eased;
          anyActive = true;
        }
      }

      if (cropRectAnimating) {
        float elapsed = Math.max(0f, (frameTimeNanos - cropRectStartNanos) * 1e-6f);
        float frac = cropRectDurMs > 0 ? Math.min(1f, elapsed / cropRectDurMs) : 1f;
        if (frac >= 1f) {
          cropRectAnimating = false;
          visCropL = edit.cropLeft;
          visCropT = edit.cropTop;
          visCropR = edit.cropRight;
          visCropB = edit.cropBottom;
        } else {
          float e = Motion.EMPHASIZED.getInterpolation(frac);
          visCropL = fromCropL + (edit.cropLeft - fromCropL) * e;
          visCropT = fromCropT + (edit.cropTop - fromCropT) * e;
          visCropR = fromCropR + (edit.cropRight - fromCropR) * e;
          visCropB = fromCropB + (edit.cropBottom - fromCropB) * e;
          anyActive = true;
        }
      }

      if (cropModeAnimating) {
        float elapsed = Math.max(0f, (frameTimeNanos - cropModeStartNanos) * 1e-6f);
        float frac = cropModeDurMs > 0 ? Math.min(1f, elapsed / cropModeDurMs) : 1f;
        if (frac >= 1f) {
          cropModeAnimating = false;
          cropViewBlend = cropViewTarget;
        } else {
          cropViewBlend =
              cropViewFrom
                  + (cropViewTarget - cropViewFrom) * Motion.EMPHASIZED.getInterpolation(frac);
          anyActive = true;
        }
      }

      if (inspectAnimating) {
        float elapsed = Math.max(0f, (frameTimeNanos - inspectStartNanos) * 1e-6f);
        float frac = inspectDurMs > 0 ? Math.min(1f, elapsed / inspectDurMs) : 1f;
        if (frac >= 1f) {
          inspectAnimating = false;
          inspectZoom = inspectZoomTarget;
          inspectPanX = inspectPanXTarget;
          inspectPanY = inspectPanYTarget;
        } else {
          float e = Motion.EMPHASIZED.getInterpolation(frac);
          inspectZoom = inspectZoomFrom + (inspectZoomTarget - inspectZoomFrom) * e;
          inspectPanX = inspectPanXFrom + (inspectPanXTarget - inspectPanXFrom) * e;
          inspectPanY = inspectPanYFrom + (inspectPanYTarget - inspectPanYFrom) * e;
          anyActive = true;
        }
      }

      if (fineGridAnimating) {
        float elapsed = Math.max(0f, (frameTimeNanos - fineGridStartNanos) * 1e-6f);
        float frac = fineGridDurMs > 0 ? Math.min(1f, elapsed / fineGridDurMs) : 1f;
        if (frac >= 1f) {
          fineGridAnimating = false;
          fineGridAlpha = fineGridTarget;
        } else {
          fineGridAlpha =
              fineGridFrom
                  + (fineGridTarget - fineGridFrom) * Motion.DECELERATE.getInterpolation(frac);
          anyActive = true;
        }
      }

      invalidate();
      if (anyActive) {
        pulseRefreshLock();
      } else {
        stopAnimDriver();
        updateRefreshLock();
      }
    }

    void resetInspectZoomAnimated() {
      draggingInspect = false;
      if (inspectZoomTarget == 1f
          && inspectZoom == 1f
          && inspectPanX == 0f
          && inspectPanY == 0f) {
        updateRefreshLock();
        return;
      }
      animateInspectTo(1f, 0f, 0f);
    }

    private void animateInspectTo(float targetZoom, float targetPanX, float targetPanY) {
      int dur = a.settings.duration(230);
      if (dur <= 0) {
        inspectAnimating = false;
        inspectZoom = inspectZoomTarget = targetZoom;
        inspectPanX = inspectPanXTarget = targetPanX;
        inspectPanY = inspectPanYTarget = targetPanY;
        ensureAnimDriver();
        invalidate();
        return;
      }
      inspectZoomFrom = inspectZoom;
      inspectZoomTarget = targetZoom;
      inspectPanXFrom = inspectPanX;
      inspectPanXTarget = targetPanX;
      inspectPanYFrom = inspectPanY;
      inspectPanYTarget = targetPanY;
      inspectDurMs = dur;
      inspectStartNanos = System.nanoTime();
      inspectAnimating = true;
      ensureAnimDriver();
    }

    void setCropModeAnimated(boolean isCrop, boolean animate) {
      float target = isCrop ? 1f : 0f;
      int dur = animate ? a.settings.duration(230) : 0;
      if (dur <= 0 || Math.abs(cropViewBlend - target) < 0.001f) {
        cropModeAnimating = false;
        cropViewBlend = cropViewFrom = cropViewTarget = target;
        ensureAnimDriver();
        invalidate();
        return;
      }
      cropViewFrom = cropViewBlend;
      cropViewTarget = target;
      cropModeDurMs = dur;
      cropModeStartNanos = System.nanoTime();
      cropModeAnimating = true;
      ensureAnimDriver();
    }

    void animateCropToEdit() {
      int dur = a.settings.duration(200);
      if (dur <= 0) {
        snapCropToEdit();
        ensureAnimDriver();
        invalidate();
        return;
      }
      fromCropL = visCropL;
      fromCropT = visCropT;
      fromCropR = visCropR;
      fromCropB = visCropB;
      cropRectDurMs = dur;
      cropRectStartNanos = System.nanoTime();
      cropRectAnimating = true;
      ensureAnimDriver();
    }

    void snapCropToEdit() {
      cropRectAnimating = false;
      visCropL = edit.cropLeft;
      visCropT = edit.cropTop;
      visCropR = edit.cropRight;
      visCropB = edit.cropBottom;
    }

    void setStraightenGrid(boolean fine, boolean postDragRelease) {
      float target = fine ? 1f : 0f;
      int dur = a.settings.duration(140);
      if (dur <= 0 || Math.abs(fineGridAlpha - target) < 0.001f) {
        fineGridAnimating = false;
        fineGridAlpha = fineGridTarget = target;
        ensureAnimDriver();
        invalidate();
        return;
      }
      fineGridFrom = fineGridAlpha;
      fineGridTarget = target;
      fineGridDurMs = dur;
      fineGridStartNanos = System.nanoTime();
      fineGridAnimating = true;
      ensureAnimDriver();
      if (postDragRelease && fineGridAnimating && !forceClosed) {
        a.motionRefreshLock.startFling(canvasLockToken, motionAnchor());
      }
    }

    void animateRotateFrom(float deltaDeg) {
      int dur = a.settings.duration(200);
      if (dur <= 0) {
        rotAnimating = false;
        visualRotOffset = 0f;
        ensureAnimDriver();
        invalidate();
        return;
      }
      rotStartDeg = visualRotOffset + deltaDeg;
      visualRotOffset = rotStartDeg;
      rotAnimDurationMs = dur;
      rotAnimStartNanos = System.nanoTime();
      rotAnimating = true;
      ensureAnimDriver();
      invalidate();
    }

    void animateFlipHorizontal() {
      int dur = a.settings.duration(220);
      if (dur <= 0) {
        flipXAnimating = false;
        visualFlipX = 1f;
        ensureAnimDriver();
        invalidate();
        return;
      }
      flipXFrom = -visualFlipX;
      visualFlipX = flipXFrom;
      flipXDurMs = dur;
      flipXStartNanos = System.nanoTime();
      flipXAnimating = true;
      ensureAnimDriver();
    }

    void animateFlipVertical() {
      int dur = a.settings.duration(220);
      if (dur <= 0) {
        flipYAnimating = false;
        visualFlipY = 1f;
        ensureAnimDriver();
        invalidate();
        return;
      }
      flipYFrom = -visualFlipY;
      visualFlipY = flipYFrom;
      flipYDurMs = dur;
      flipYStartNanos = System.nanoTime();
      flipYAnimating = true;
      ensureAnimDriver();
    }

    void stopAllAnimations() {
      stopAnimDriver();
      rotAnimating = false;
      visualRotOffset = 0f;
      flipXAnimating = false;
      visualFlipX = 1f;
      flipYAnimating = false;
      visualFlipY = 1f;
      cropRectAnimating = false;
      visCropL = edit.cropLeft;
      visCropT = edit.cropTop;
      visCropR = edit.cropRight;
      visCropB = edit.cropBottom;
      cropModeAnimating = false;
      cropViewBlend = cropViewTarget = activeTab == TAB_CROP ? 1f : 0f;
      inspectAnimating = false;
      fineGridAnimating = false;
      activeHandle = HANDLE_NONE;
      activePointerId = MotionEvent.INVALID_POINTER_ID;
      draggingCrop = false;
      draggingInspect = false;
      releaseRefreshLock();
    }

    @Override
    protected void onDetachedFromWindow() {
      stopAllAnimations();
      releaseAllRefreshLocks();
      super.onDetachedFromWindow();
    }

    void invalidateFilterOnly() {
      if (showingBefore || !edit.hasColorEdits()) {
        activeFilter = null;
      } else {
        colorMatrix.set(edit.buildColorMatrixValues());
        activeFilter = new ColorMatrixColorFilter(colorMatrix);
      }
      imagePaint.setColorFilter(activeFilter);
      invalidate();
    }

    private void clampInspectPan() {
      float maxPanX = Math.max(0f, displayRect.width() * 0.5f * (inspectZoom - 1f));
      float maxPanY = Math.max(0f, displayRect.height() * 0.5f * (inspectZoom - 1f));
      inspectPanX = Math.max(-maxPanX, Math.min(maxPanX, inspectPanX));
      inspectPanY = Math.max(-maxPanY, Math.min(maxPanY, inspectPanY));
    }

    @Override
    protected void onDraw(Canvas canvas) {
      if (preview == null || preview.isRecycled()) return;
      int vw = getWidth(), vh = getHeight();
      if (vw <= 0 || vh <= 0) return;
      int sw = preview.getWidth(), sh = preview.getHeight();
      if (sw <= 0 || sh <= 0) return;

      if (showingBefore) {
        float availW = Math.max(1f, vw - padPx * 2f);
        float availH = Math.max(1f, vh - padPx * 2f);
        float scale = Math.min(availW / sw, availH / sh);
        float drawW = sw * scale;
        float drawH = sh * scale;
        displayRect.set(
            (vw - drawW) * 0.5f, (vh - drawH) * 0.5f, (vw + drawW) * 0.5f, (vh + drawH) * 0.5f);
        drawMatrix.reset();
        drawMatrix.postScale(scale, scale);
        drawMatrix.postTranslate(displayRect.left, displayRect.top);
        imagePaint.setColorFilter(null);
        canvas.drawBitmap(preview, drawMatrix, imagePaint);
        return;
      }

      imagePaint.setColorFilter(activeFilter);
      int rot = edit.rotationDegrees;
      boolean swapped = rot % 180 != 0;
      int orientedW = swapped ? sh : sw;
      int orientedH = swapped ? sw : sh;

      float blend = Math.max(0f, Math.min(1f, cropViewBlend));
      float frameL = visCropL * (1f - blend);
      float frameT = visCropT * (1f - blend);
      float frameR = 1f - (1f - visCropR) * (1f - blend);
      float frameB = 1f - (1f - visCropB) * (1f - blend);
      float frameW = Math.max(0.01f, frameR - frameL);
      float frameH = Math.max(0.01f, frameB - frameT);

      float availW = Math.max(1f, vw - padPx * 2f);
      float availH = Math.max(1f, vh - padPx * 2f);
      float targetW = frameW * orientedW;
      float targetH = frameH * orientedH;
      float scale = Math.min(availW / targetW, availH / targetH);
      float drawW = targetW * scale;
      float drawH = targetH * scale;
      float dLeft = (vw - drawW) * 0.5f;
      float dTop = (vh - drawH) * 0.5f;
      displayRect.set(dLeft, dTop, dLeft + drawW, dTop + drawH);
      orientedScreenW = orientedW * scale;
      orientedScreenH = orientedH * scale;

      float fx = (edit.flipHorizontal ? -1f : 1f) * (Math.abs(visualFlipX) < 0.002f ? 0.002f : visualFlipX);
      float fy = (edit.flipVertical ? -1f : 1f) * (Math.abs(visualFlipY) < 0.002f ? 0.002f : visualFlipY);
      float strScale =
          Math.abs(edit.straightenDegrees) > 0.01f
              ? PhotoEdit.straightenScale(orientedW, orientedH, edit.straightenDegrees)
              : 1f;

      drawMatrix.reset();
      drawMatrix.postTranslate(-sw * 0.5f, -sh * 0.5f);
      if (rot != 0) drawMatrix.postRotate(rot);
      drawMatrix.postScale(fx * strScale, fy * strScale);
      // Apply visualRotOffset in screen space after postScale(fx, fy) so rotate animations on
      // flipped photos spin smoothly 90 deg CW without snapping.
      float postRot = edit.straightenDegrees + visualRotOffset;
      if (Math.abs(postRot) > 0.01f) {
        drawMatrix.postRotate(postRot);
      }
      drawMatrix.postTranslate(orientedW * 0.5f - frameL * orientedW, orientedH * 0.5f - frameT * orientedH);
      drawMatrix.postScale(scale, scale);
      drawMatrix.postTranslate(dLeft, dTop);

      float cl = dLeft + ((visCropL - frameL) / frameW) * drawW;
      float ct = dTop + ((visCropT - frameT) / frameH) * drawH;
      float cr = dLeft + ((visCropR - frameL) / frameW) * drawW;
      float cb = dTop + ((visCropB - frameT) / frameH) * drawH;
      cropScreen.set(cl, ct, cr, cb);

      int save = canvas.save();
      if (inspectZoom > 1.005f) {
        canvas.translate(inspectPanX, inspectPanY);
        canvas.scale(inspectZoom, inspectZoom, vw * 0.5f, vh * 0.5f);
      }
      canvas.clipRect(displayRect);
      canvas.drawBitmap(preview, drawMatrix, imagePaint);
      drawVignetteIfNeeded(canvas, blend > 0.005f ? cropScreen : displayRect);
      canvas.restoreToCount(save);

      if (blend > 0.005f) {
        drawCropOverlay(canvas, cl, ct, cr, cb, blend);
      }
    }

    private void drawVignetteIfNeeded(Canvas canvas, RectF bounds) {
      if (!edit.hasVignette() || bounds.isEmpty()) return;
      if (cachedVigShader == null
          || Math.abs(edit.vignette - cachedVigLevel) > 0.002f
          || Math.abs(bounds.left - cachedVigL) > 0.5f
          || Math.abs(bounds.top - cachedVigT) > 0.5f
          || Math.abs(bounds.right - cachedVigR) > 0.5f
          || Math.abs(bounds.bottom - cachedVigB) > 0.5f) {
        vigRect.set(bounds);
        cachedVigShader = PhotoEdit.buildVignetteShader(vigRect, edit.vignette);
        cachedVigLevel = edit.vignette;
        cachedVigL = bounds.left;
        cachedVigT = bounds.top;
        cachedVigR = bounds.right;
        cachedVigB = bounds.bottom;
        vignettePaint.setShader(cachedVigShader);
      }
      canvas.drawRect(bounds, vignettePaint);
    }

    private void drawCropOverlay(
        Canvas canvas, float cl, float ct, float cr, float cb, float alphaScale) {
      int aScrim = Math.round(0x99 * alphaScale);
      if (aScrim > 0) {
        scrimPaint.setAlpha(aScrim);
        canvas.drawRect(displayRect.left, displayRect.top, displayRect.right, ct, scrimPaint);
        canvas.drawRect(displayRect.left, cb, displayRect.right, displayRect.bottom, scrimPaint);
        canvas.drawRect(displayRect.left, ct, cl, cb, scrimPaint);
        canvas.drawRect(cr, ct, displayRect.right, cb, scrimPaint);
      }

      float w = cr - cl;
      float h = cb - ct;
      int thirdAlpha = Math.round(0x66 * alphaScale * (1f - fineGridAlpha * 0.4f));
      if (thirdAlpha > 0) {
        gridPaint.setAlpha(thirdAlpha);
        for (int i = 1; i < 3; i++) {
          float frac = i / 3f;
          canvas.drawLine(cl + w * frac, ct, cl + w * frac, cb, gridPaint);
          canvas.drawLine(cl, ct + h * frac, cr, ct + h * frac, gridPaint);
        }
      }
      int fineAlpha = Math.round(0x55 * alphaScale * fineGridAlpha);
      if (fineAlpha > 2) {
        fineGridPaint.setAlpha(fineAlpha);
        for (int i = 1; i < 9; i++) {
          if (i % 3 == 0) continue;
          float frac = i / 9f;
          canvas.drawLine(cl + w * frac, ct, cl + w * frac, cb, fineGridPaint);
          canvas.drawLine(cl, ct + h * frac, cr, ct + h * frac, fineGridPaint);
        }
      }

      int strokeAlpha = Math.round(255f * alphaScale);
      borderPaint.setAlpha(strokeAlpha);
      canvas.drawRect(cropScreen, borderPaint);

      handlePaint.setAlpha(strokeAlpha);
      float len = Math.min(handleLen, Math.min(w, h) * 0.4f);
      canvas.drawLine(cl, ct, cl + len, ct, handlePaint);
      canvas.drawLine(cl, ct, cl, ct + len, handlePaint);
      canvas.drawLine(cr - len, ct, cr, ct, handlePaint);
      canvas.drawLine(cr, ct, cr, ct + len, handlePaint);
      canvas.drawLine(cl, cb - len, cl, cb, handlePaint);
      canvas.drawLine(cl, cb, cl + len, cb, handlePaint);
      canvas.drawLine(cr - len, cb, cr, cb, handlePaint);
      canvas.drawLine(cr, cb - len, cr, cb, handlePaint);

      float halfBarW = Math.min(midBarLen * 0.5f, w * 0.18f);
      float halfBarH = Math.min(midBarLen * 0.5f, h * 0.18f);
      float cx = (cl + cr) * 0.5f;
      float cy = (ct + cb) * 0.5f;
      if (halfBarW >= 4f) {
        canvas.drawLine(cx - halfBarW, ct, cx + halfBarW, ct, handlePaint);
        canvas.drawLine(cx - halfBarW, cb, cx + halfBarW, cb, handlePaint);
      }
      if (halfBarH >= 4f) {
        canvas.drawLine(cl, cy - halfBarH, cl, cy + halfBarH, handlePaint);
        canvas.drawLine(cr, cy - halfBarH, cr, cy + halfBarH, handlePaint);
      }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
      if (preview == null || preview.isRecycled()) return false;
      if (activeTab != TAB_CROP) {
        boolean handled = inspectDetector.onTouchEvent(event);
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
          if (draggingInspect) {
            draggingInspect = false;
            updateRefreshLock();
          }
        }
        return handled;
      }

      if (displayRect.isEmpty()) return false;
      switch (event.getActionMasked()) {
        case MotionEvent.ACTION_DOWN -> {
          float x = event.getX(0);
          float y = event.getY(0);
          activeHandle = hitHandle(x, y);
          lastTouchX = x;
          lastTouchY = y;
          if (activeHandle != HANDLE_NONE) {
            activePointerId = event.getPointerId(0);
            draggingCrop = true;
            snapCropToEdit();
            cropStartSnapshot = captureState();
            ensureAnimDriver();
          } else {
            activePointerId = MotionEvent.INVALID_POINTER_ID;
          }
          return activeHandle != HANDLE_NONE;
        }
        case MotionEvent.ACTION_POINTER_DOWN -> {
          return activeHandle != HANDLE_NONE;
        }
        case MotionEvent.ACTION_MOVE -> {
          if (activeHandle == HANDLE_NONE || activePointerId == MotionEvent.INVALID_POINTER_ID) {
            return false;
          }
          int idx = event.findPointerIndex(activePointerId);
          if (idx < 0) return true;
          float x = event.getX(idx);
          float y = event.getY(idx);
          float spanW = orientedScreenW > 1f ? orientedScreenW : displayRect.width();
          float spanH = orientedScreenH > 1f ? orientedScreenH : displayRect.height();
          float dx = (x - lastTouchX) / Math.max(1f, spanW);
          float dy = (y - lastTouchY) / Math.max(1f, spanH);
          lastTouchX = x;
          lastTouchY = y;
          dragCrop(activeHandle, dx, dy);
          snapCropToEdit();
          pulseRefreshLock();
          onEditMutated();
          return true;
        }
        case MotionEvent.ACTION_POINTER_UP -> {
          if (activeHandle == HANDLE_NONE || activePointerId == MotionEvent.INVALID_POINTER_ID) {
            return false;
          }
          int pointerIndex = event.getActionIndex();
          int pointerId = event.getPointerId(pointerIndex);
          if (pointerId == activePointerId) {
            int newIndex = pointerIndex == 0 ? 1 : 0;
            if (newIndex < event.getPointerCount()) {
              activePointerId = event.getPointerId(newIndex);
              lastTouchX = event.getX(newIndex);
              lastTouchY = event.getY(newIndex);
            } else {
              activePointerId = MotionEvent.INVALID_POINTER_ID;
            }
          }
          return true;
        }
        case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          activeHandle = HANDLE_NONE;
          activePointerId = MotionEvent.INVALID_POINTER_ID;
          draggingCrop = false;
          updateRefreshLock();
          if (cropStartSnapshot != null) {
            pushHistory(cropStartSnapshot);
            cropStartSnapshot = null;
            updateToolbarButtons();
          }
          return true;
        }
        default -> {
          return false;
        }
      }
    }

    private int hitHandle(float x, float y) {
      if (cropScreen.isEmpty()) return HANDLE_NONE;
      float cl = cropScreen.left;
      float ct = cropScreen.top;
      float cr = cropScreen.right;
      float cb = cropScreen.bottom;
      float cSq = cornerHitRadius * cornerHitRadius;
      if (distSq(x, y, cl, ct) <= cSq) return HANDLE_TL;
      if (distSq(x, y, cr, ct) <= cSq) return HANDLE_TR;
      if (distSq(x, y, cl, cb) <= cSq) return HANDLE_BL;
      if (distSq(x, y, cr, cb) <= cSq) return HANDLE_BR;
      float cx = (cl + cr) * 0.5f;
      float cy = (ct + cb) * 0.5f;
      if (Math.abs(x - cx) <= Math.max(edgeHitRadius, (cr - cl) * 0.25f) && Math.abs(y - ct) <= edgeHitRadius)
        return HANDLE_TOP;
      if (Math.abs(x - cx) <= Math.max(edgeHitRadius, (cr - cl) * 0.25f) && Math.abs(y - cb) <= edgeHitRadius)
        return HANDLE_BOTTOM;
      if (Math.abs(y - cy) <= Math.max(edgeHitRadius, (cb - ct) * 0.25f) && Math.abs(x - cl) <= edgeHitRadius)
        return HANDLE_LEFT;
      if (Math.abs(y - cy) <= Math.max(edgeHitRadius, (cb - ct) * 0.25f) && Math.abs(x - cr) <= edgeHitRadius)
        return HANDLE_RIGHT;
      if (x >= cl && x <= cr && y >= ct && y <= cb) return HANDLE_MOVE;
      return HANDLE_NONE;
    }

    private float distSq(float x1, float y1, float x2, float y2) {
      float dx = x1 - x2, dy = y1 - y2;
      return dx * dx + dy * dy;
    }

    private void dragCrop(int handle, float dx, float dy) {
      float[] next =
          PhotoEdit.dragCropRect(
              edit.cropLeft,
              edit.cropTop,
              edit.cropRight,
              edit.cropBottom,
              handle,
              dx,
              dy,
              originalOrientedAspect(),
              activeAspectRatio(),
              PhotoEdit.MIN_CROP_SIZE);
      edit.cropLeft = next[0];
      edit.cropTop = next[1];
      edit.cropRight = next[2];
      edit.cropBottom = next[3];
    }
  }
}
