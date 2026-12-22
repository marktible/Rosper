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
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.core.content.ContextCompat;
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
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * Non-destructive Material 3 studio photo editor supporting 8-handle crop, straighten,
 * rotate/flip, adjustments, filters with strength, freehand markup, undo/redo, hold-to-compare,
 * inspect zoom, and EXIF-preserving copy export.
 */
final class PhotoEditor {
  private static final int TAB_CROP = 0;
  private static final int TAB_ADJUST = 1;
  private static final int TAB_FILTER = 2;
  private static final int TAB_MARKUP = 3;
  private static final int TAB_COUNT = 4;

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

  private record SaveResult(Bitmap bitmap, byte[] jxlExif) {}

  private static final int MAX_HISTORY = 32;
  private static final String[] ADJUST_LABELS = {
    "Exposure", "Brightness", "Contrast", "Saturation", "Warmth", "Tint", "Fade", "Vignette"
  };
  private static final int[] MARKUP_COLORS = {
    0xFFFFFFFF,
    0xFF1F1A17,
    0xFFC86A3B,
    0xFFE05252,
    0xFFE8A838,
    0xFF4E9A6F,
    0xFF4A8FE7,
    0xFF8B6CE0
  };
  private static final float MIN_BRUSH_DP = 3f;
  private static final float MAX_BRUSH_DP = 24f;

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

  private final int surfaceColor,
      previewBgColor,
      dockColor,
      tabTrackColor,
      outlineVariantColor,
      tileColor,
      selectedColor,
      inkColor,
      mutedColor,
      primaryColor,
      onPrimaryColor;
  private final Typeface mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL);
  private final Typeface regularTypeface = Typeface.create("sans-serif", Typeface.NORMAL);

  private final LinearLayout toolbar, bottomDock, cropPanel, adjustPanel, filterPanel, markupPanel;
  private final FrameLayout panelContainer, modeBarWrap;
  private final View tabIndicator;
  private final ImageButton closeButton, undoButton, redoButton, compareButton;
  private final MaterialButton resetButton, saveButton;
  private final TextView beforeBadge, dimsBadge, zoomBadge;
  private final LinearLayout savingPill;
  private final EditorCanvas canvasView;
  private final ExecutorService detailExec =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "rosper-editor-detail");
            t.setDaemon(true);
            return t;
          });
  private final TextView[] modeTabs = new TextView[TAB_COUNT];
  private final List<TextView> aspectChips = new ArrayList<>();
  private final List<LinearLayout> filterCards = new ArrayList<>();
  private final List<ImageView> filterThumbViews = new ArrayList<>();
  private final List<FrameLayout> filterCardBorders = new ArrayList<>();
  private final List<TextView> filterLabels = new ArrayList<>();
  private final List<TextView> adjustToolChips = new ArrayList<>();
  private final List<View> adjustToolDots = new ArrayList<>();
  private final List<FrameLayout> markupSwatchViews = new ArrayList<>();
  private HorizontalScrollView filterScroll;

  private TextView autoChip,
      straightenLabel,
      straightenValue,
      adjustActiveLabel,
      adjustActiveValue,
      filterStrengthLabel,
      filterStrengthValue,
      markupClearButton;
  private View markupBrushDot;
  private StudioSlider straightenBar, adjustActiveBar, filterStrengthBar, markupSizeBar;
  private LinearLayout filterStrengthRow;

  private Bitmap filterThumb;
  private float[] autoEnhanceParams = new float[] {0f, 0f, 0f, 0f};
  private boolean autoEnhanceReady, pendingAutoApply;
  private volatile int trueSourceWidth, trueSourceHeight;
  private int activeTab = TAB_CROP;
  private int activeAdjustTool = 0;
  private int selectedAspectIdx = 0; // 0=Free, 1=Original, 2=1:1, 3=4:5, 4=4:3, 5=3:2, 6=16:9
  private boolean aspectPortrait;
  private int markupColorIndex = 2; // Terracotta default
  private int markupSizeProgress = 28; // 0..100
  private boolean showingBefore, autoApplied, saving;
  private volatile boolean closed;
  private boolean forceClosed;
  private boolean entryAnimating, exitAnimating, tabAnimating, chromeLockHeld;
  private boolean draggingSlider;
  private int tabAnimGen;
  private float tabIndicatorPos = 0f;
  private ValueAnimator tabIndicatorAnim;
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
      this.trueSourceWidth = initialPreview.getWidth();
      this.trueSourceHeight = initialPreview.getHeight();
    }

    surfaceColor = a.color(R.color.surface);
    previewBgColor = a.color(R.color.surface_container_low);
    dockColor = a.color(R.color.surface_container);
    tabTrackColor = a.color(R.color.surface_container_high);
    outlineVariantColor = a.color(R.color.outline_variant);
    tileColor = a.color(R.color.tile);
    selectedColor = a.color(R.color.selected);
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

    // ── Studio Top Bar ───────────────────────────────────────────────────────────────────────────
    toolbar = Ui.row(a);
    toolbar.setBackgroundColor(surfaceColor);
    toolbar.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(toolbar, 6, 4, 10, 4);

    closeButton =
        Ui.icon(a, R.drawable.ic_clear, "Close editor", inkColor, this::requestClose);
    closeButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
    toolbar.addView(closeButton, a.dp(40), a.dp(40));

    toolbar.addView(new View(a), Ui.weight());

    undoButton =
        Ui.icon(a, R.drawable.ic_undo, a.getString(R.string.editor_undo), inkColor, this::undo);
    toolbar.addView(undoButton, a.dp(38), a.dp(38));

    redoButton =
        Ui.icon(a, R.drawable.ic_redo, a.getString(R.string.editor_redo), inkColor, this::redo);
    var redoLp = new LinearLayout.LayoutParams(a.dp(38), a.dp(38));
    redoLp.setMarginEnd(a.dp(2));
    toolbar.addView(redoButton, redoLp);

    compareButton = new ImageButton(a);
    compareButton.setImageDrawable(new CompareIconDrawable(inkColor, a.dp(20)));
    compareButton.setContentDescription(a.getString(R.string.editor_compare));
    compareButton.setTooltipText("Hold to compare original");
    compareButton.setBackground(Ui.shape(Color.TRANSPARENT, a.dp(19)));
    compareButton.setOnTouchListener(
        (v, ev) -> {
          if (!compareButton.isEnabled()) return false;
          int action = ev.getActionMasked();
          if (action == MotionEvent.ACTION_DOWN) {
            compareButton.setBackground(Ui.shape(selectedColor, a.dp(19)));
            compareButton.setPressed(true);
            setShowingBefore(true);
            a.haptic(compareButton, HapticFeedbackConstants.CLOCK_TICK);
            return true;
          } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            compareButton.setBackground(Ui.shape(Color.TRANSPARENT, a.dp(19)));
            compareButton.setPressed(false);
            setShowingBefore(false);
            return true;
          }
          return true;
        });
    var compareLp = new LinearLayout.LayoutParams(a.dp(38), a.dp(38));
    compareLp.setMarginEnd(a.dp(4));
    toolbar.addView(compareButton, compareLp);

    resetButton =
        new MaterialButton(
            a, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
    resetButton.setText(R.string.editor_reset);
    resetButton.setAllCaps(false);
    resetButton.setSingleLine(true);
    resetButton.setTextSize(12);
    resetButton.setTypeface(mediumTypeface);
    resetButton.setCornerRadius(a.dp(18));
    resetButton.setInsetTop(0);
    resetButton.setInsetBottom(0);
    resetButton.setMinimumWidth(0);
    resetButton.setMinWidth(0);
    resetButton.setMinimumHeight(0);
    resetButton.setMinHeight(0);
    resetButton.setPadding(a.dp(10), 0, a.dp(10), 0);
    resetButton.setStrokeColor(ColorStateList.valueOf(outlineVariantColor));
    resetButton.setStrokeWidth(a.dp(1));
    resetButton.setTextColor(inkColor);
    resetButton.setOnClickListener(v -> resetAllEdits());
    var resetLp = new LinearLayout.LayoutParams(-2, a.dp(34));
    resetLp.setMargins(a.dp(2), 0, a.dp(6), 0);
    toolbar.addView(resetButton, resetLp);

    saveButton = Ui.button(a, a.getString(R.string.editor_save_copy), this::saveCopy);
    saveButton.setSingleLine(true);
    saveButton.setEllipsize(TextUtils.TruncateAt.END);
    saveButton.setTextSize(12);
    saveButton.setTypeface(mediumTypeface);
    saveButton.setCornerRadius(a.dp(18));
    saveButton.setInsetTop(0);
    saveButton.setInsetBottom(0);
    saveButton.setMinimumWidth(0);
    saveButton.setMinWidth(0);
    saveButton.setMinimumHeight(0);
    saveButton.setMinHeight(0);
    saveButton.setPadding(a.dp(14), 0, a.dp(14), 0);
    saveButton.setBackgroundTintList(ColorStateList.valueOf(primaryColor));
    saveButton.setTextColor(onPrimaryColor);
    toolbar.addView(saveButton, -2, a.dp(34));
    rootCol.addView(toolbar, -1, a.dp(56));

    // ── Preview Stage ────────────────────────────────────────────────────────────────────────────
    FrameLayout previewWrap = new FrameLayout(a);
    previewWrap.setBackgroundColor(previewBgColor);
    canvasView = new EditorCanvas(a);
    DisplayRefresh.requestHighFrameRate(canvasView);
    previewWrap.addView(canvasView, -1, -1);

    beforeBadge = Ui.label(a, a.getString(R.string.editor_original), 12, 0xFFFFFFFF);
    beforeBadge.setTypeface(mediumTypeface);
    GradientDrawable beforeBg = Ui.shape(0xCC1E1814, a.dp(14));
    beforeBg.setStroke(Math.max(1, a.dp(0.75f)), 0x33FFFFFF);
    beforeBadge.setBackground(beforeBg);
    Ui.pad(beforeBadge, 14, 6, 14, 6);
    beforeBadge.setVisibility(View.GONE);
    beforeBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    var badgeLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    badgeLp.topMargin = a.dp(12);
    previewWrap.addView(beforeBadge, badgeLp);

    savingPill = Ui.row(a);
    savingPill.setGravity(Gravity.CENTER_VERTICAL);
    GradientDrawable savePillBg = Ui.shape(0xD91E1814, a.dp(16));
    savePillBg.setStroke(Math.max(1, a.dp(0.75f)), 0x33FFFFFF);
    savingPill.setBackground(savePillBg);
    Ui.pad(savingPill, 12, 6, 14, 6);
    savingPill.setVisibility(View.GONE);
    savingPill.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    ProgressBar spinner = new ProgressBar(a, null, android.R.attr.progressBarStyleSmall);
    spinner.setIndeterminateTintList(ColorStateList.valueOf(0xFFFFFFFF));
    var spinLp = new LinearLayout.LayoutParams(a.dp(14), a.dp(14));
    spinLp.setMarginEnd(a.dp(8));
    savingPill.addView(spinner, spinLp);
    TextView savingText = Ui.label(a, "Saving copy…", 12, 0xFFFFFFFF);
    savingText.setTypeface(mediumTypeface);
    savingPill.addView(savingText, -2, -2);
    var savePillLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    savePillLp.topMargin = a.dp(12);
    previewWrap.addView(savingPill, savePillLp);

    dimsBadge = Ui.label(a, "", 11, 0xFFFFFFFF);
    dimsBadge.setTypeface(mediumTypeface);
    dimsBadge.setFontFeatureSettings("tnum");
    GradientDrawable dimsBg = Ui.shape(0xA61E1814, a.dp(12));
    dimsBg.setStroke(Math.max(1, a.dp(0.75f)), 0x26FFFFFF);
    dimsBadge.setBackground(dimsBg);
    Ui.pad(dimsBadge, 10, 4, 10, 4);
    dimsBadge.setVisibility(View.GONE);
    dimsBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    var dimsLp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
    dimsLp.bottomMargin = a.dp(10);
    previewWrap.addView(dimsBadge, dimsLp);

    zoomBadge = Ui.label(a, "", 11, 0xFFFFFFFF);
    zoomBadge.setTypeface(mediumTypeface);
    zoomBadge.setFontFeatureSettings("tnum");
    GradientDrawable zoomBg = Ui.shape(0xC01E1814, a.dp(12));
    zoomBg.setStroke(Math.max(1, a.dp(0.75f)), 0x33FFFFFF);
    zoomBadge.setBackground(zoomBg);
    Ui.pad(zoomBadge, 11, 5, 11, 5);
    zoomBadge.setVisibility(View.GONE);
    zoomBadge.setOnClickListener(
        v -> {
          if (canvasView.currentZoom() > 1.05f) {
            canvasView.resetInspectZoomAnimated();
          } else {
            canvasView.zoomToCoverAnimated();
          }
          a.haptic(zoomBadge, HapticFeedbackConstants.CLOCK_TICK);
        });
    var zoomLp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
    zoomLp.setMarginEnd(a.dp(12));
    zoomLp.bottomMargin = a.dp(10);
    previewWrap.addView(zoomBadge, zoomLp);

    rootCol.addView(previewWrap, new LinearLayout.LayoutParams(-1, 0, 1f));

    // ── Bottom Studio Dock ───────────────────────────────────────────────────────────────────────
    bottomDock = Ui.column(a);
    GradientDrawable dockBg = new GradientDrawable();
    dockBg.setColor(dockColor);
    float dockRadius = a.dp(24);
    dockBg.setCornerRadii(new float[] {dockRadius, dockRadius, dockRadius, dockRadius, 0, 0, 0, 0});
    dockBg.setStroke(Math.max(1, a.dp(0.75f)), Color.argb(90, Color.red(outlineVariantColor),
        Color.green(outlineVariantColor), Color.blue(outlineVariantColor)));
    bottomDock.setBackground(dockBg);
    Ui.pad(bottomDock, 0, 8, 0, 10);
    rootCol.addView(bottomDock, -1, -2);

    panelContainer = new FrameLayout(a);
    panelContainer.setMinimumHeight(a.dp(100));
    cropPanel = buildCropPanel();
    adjustPanel = buildAdjustPanel();
    filterPanel = buildFilterPanel();
    markupPanel = buildMarkupPanel();
    panelContainer.addView(cropPanel, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL));
    panelContainer.addView(adjustPanel, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL));
    panelContainer.addView(filterPanel, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL));
    panelContainer.addView(markupPanel, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL));
    bottomDock.addView(panelContainer, -1, -2);

    // ── Segmented Mode Pill Bar ──────────────────────────────────────────────────────────────────
    final int tabBarHeight = a.dp(44);
    final int barPad = a.dp(4);
    final int tabPillHeight = tabBarHeight - barPad * 2;

    modeBarWrap = new FrameLayout(a);
    GradientDrawable trackBg = Ui.shape(tabTrackColor, tabBarHeight / 2);
    modeBarWrap.setBackground(trackBg);
    modeBarWrap.setPadding(barPad, barPad, barPad, barPad);

    tabIndicator = new View(a);
    tabIndicator.setBackground(Ui.shape(primaryColor, tabPillHeight / 2));
    modeBarWrap.addView(
        tabIndicator,
        new FrameLayout.LayoutParams(0, tabPillHeight, Gravity.START | Gravity.CENTER_VERTICAL));

    LinearLayout modeRow = Ui.row(a);
    modeRow.setGravity(Gravity.CENTER);
    String[] tabLabels = {
      a.getString(R.string.editor_crop),
      a.getString(R.string.editor_adjust),
      "Filters",
      "Markup"
    };
    for (int i = 0; i < TAB_COUNT; i++) {
      final int tabIndex = i;
      TextView tab = Ui.label(a, tabLabels[i], 13, inkColor);
      tab.setTypeface(mediumTypeface);
      tab.setGravity(Gravity.CENTER);
      tab.setSingleLine(true);
      tab.setOnClickListener(
          v -> {
            if (activeTab != tabIndex) {
              selectTab(tabIndex);
              a.haptic(tab, HapticFeedbackConstants.CLOCK_TICK);
            }
          });
      modeTabs[i] = tab;
      modeRow.addView(tab, new LinearLayout.LayoutParams(0, tabPillHeight, 1f));
    }
    modeBarWrap.addView(
        modeRow, new FrameLayout.LayoutParams(-1, tabPillHeight, Gravity.CENTER_VERTICAL));
    modeBarWrap.addOnLayoutChangeListener(
        (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
          if (right - left != oldRight - oldLeft) {
            positionTabIndicator(tabIndicatorPos);
          }
        });
    var modeWrapLp = new LinearLayout.LayoutParams(-1, tabBarHeight);
    modeWrapLp.setMargins(a.dp(16), a.dp(8), a.dp(16), a.dp(2));
    bottomDock.addView(modeBarWrap, modeWrapLp);

    syncAllControls();
    selectTab(TAB_CROP);
    animateIn();
    loadEditorAssetsAsync();
  }

  void insets(Insets safeArea) {
    view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom);
  }

  private void positionTabIndicator(float indexPos) {
    int innerW = modeBarWrap.getWidth() - modeBarWrap.getPaddingLeft() - modeBarWrap.getPaddingRight();
    if (innerW <= 0) return;
    int tabW = innerW / TAB_COUNT;
    var lp = (FrameLayout.LayoutParams) tabIndicator.getLayoutParams();
    if (lp.width != tabW) {
      lp.width = tabW;
      tabIndicator.setLayoutParams(lp);
    }
    tabIndicator.setTranslationX(indexPos * tabW);
  }

  private void animateTabIndicatorTo(int targetTab) {
    cancelTabIndicatorAnim();
    int dur = a.settings.duration(220);
    if (dur <= 0 || modeBarWrap.getWidth() <= 0) {
      tabIndicatorPos = targetTab;
      positionTabIndicator(targetTab);
      return;
    }
    final float start = tabIndicatorPos;
    final float end = targetTab;
    ValueAnimator anim = ValueAnimator.ofFloat(start, end);
    anim.setDuration(dur);
    anim.setInterpolator(Motion.EMPHASIZED_DECELERATE);
    anim.addUpdateListener(
        v -> {
          tabIndicatorPos = (float) v.getAnimatedValue();
          positionTabIndicator(tabIndicatorPos);
          pulseChromeRefreshLock();
        });
    anim.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationEnd(Animator animation) {
            if (tabIndicatorAnim == anim) {
              tabIndicatorAnim = null;
            }
          }
        });
    tabIndicatorAnim = anim;
    anim.start();
  }

  private void cancelTabIndicatorAnim() {
    if (tabIndicatorAnim != null) {
      ValueAnimator anim = tabIndicatorAnim;
      tabIndicatorAnim = null;
      anim.removeAllUpdateListeners();
      anim.removeAllListeners();
      anim.cancel();
    }
  }

  private void setShowingBefore(boolean before) {
    if (showingBefore == before) return;
    showingBefore = before;
    beforeBadge.animate().cancel();
    int dur = a.settings.duration(130);
    if (dur <= 0) {
      beforeBadge.setAlpha(before ? 1f : 0f);
      beforeBadge.setScaleX(1f);
      beforeBadge.setScaleY(1f);
      beforeBadge.setVisibility(before ? View.VISIBLE : View.GONE);
    } else if (before) {
      beforeBadge.setAlpha(0f);
      beforeBadge.setScaleX(0.92f);
      beforeBadge.setScaleY(0.92f);
      beforeBadge.setVisibility(View.VISIBLE);
      beforeBadge
          .animate()
          .alpha(1f)
          .scaleX(1f)
          .scaleY(1f)
          .setDuration(dur)
          .setInterpolator(Motion.DECELERATE)
          .start();
    } else {
      beforeBadge
          .animate()
          .alpha(0f)
          .scaleX(0.94f)
          .scaleY(0.94f)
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

  private void setSavingIndicatorVisible(boolean visible) {
    savingPill.animate().cancel();
    int dur = a.settings.duration(150);
    if (dur <= 0) {
      savingPill.setAlpha(visible ? 1f : 0f);
      savingPill.setVisibility(visible ? View.VISIBLE : View.GONE);
    } else if (visible) {
      savingPill.setAlpha(0f);
      savingPill.setTranslationY(-a.dp(8));
      savingPill.setVisibility(View.VISIBLE);
      savingPill
          .animate()
          .alpha(1f)
          .translationY(0f)
          .setDuration(dur)
          .setInterpolator(Motion.DECELERATE)
          .start();
    } else {
      savingPill
          .animate()
          .alpha(0f)
          .translationY(-a.dp(6))
          .setDuration(dur)
          .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
          .withEndAction(
              () -> {
                if (!saving) savingPill.setVisibility(View.GONE);
              })
          .start();
    }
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
    cancelTabIndicatorAnim();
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
    cancelTabIndicatorAnim();
    for (LinearLayout panel : allPanels()) {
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

  private LinearLayout[] allPanels() {
    return new LinearLayout[] {cropPanel, adjustPanel, filterPanel, markupPanel};
  }

  private void disposeThumbnails() {
    canvasView.disposeDetailResources();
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
    final int thumbPx = a.dp(60);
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
                if (sample == null && AvifDecoder.isHeifFamily(sourceItem.mime(), sourceItem.name())) {
                  sample = AvifDecoder.decodeFullSoftware(appCtx, sourceItem, 128, probedDims);
                  ownsSample = sample != null;
                }
              } else {
                probeBitmapFactoryDimensions(appCtx, sourceItem.uri(), probedDims);
                if (probedDims[0] <= 0 && AvifDecoder.isHeifFamily(sourceItem.mime(), sourceItem.name())) {
                  android.util.Size sz = AvifDecoder.probeSize(appCtx, sourceItem.uri());
                  if (sz != null && sz.getWidth() > 0 && sz.getHeight() > 0) {
                    probedDims[0] = sz.getWidth();
                    probedDims[1] = sz.getHeight();
                  }
                }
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
            final Bitmap finalThumb = readyThumb;
            final float[] finalAuto = readyAuto;
            final int probedW = probedDims[0];
            final int probedH = probedDims[1];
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
                  if (probedW > 0 && probedH > 0) {
                    trueSourceWidth = probedW;
                    trueSourceHeight = probedH;
                    canvasView.onTrueDimensionsReady();
                    updateDimsBadge(false);
                    updateZoomBadge();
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
    try (Images.Session session = new Images.Session(ctx, item, 64, 1)) {
      int w = session.sourceWidth();
      int h = session.sourceHeight();
      if (w <= 0 || h <= 0) {
        w = session.info.optInt("width", session.info.optInt("output_width"));
        h = session.info.optInt("height", session.info.optInt("output_height"));
      }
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
          (s - safeSrc.getWidth() * scale) * 0.5f, (s - safeSrc.getHeight() * scale) * 0.5f);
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

  private TextView makeValuePill(String initial, int minWidthDp) {
    TextView pill = Ui.label(a, initial, 11, mutedColor);
    pill.setTypeface(mediumTypeface);
    pill.setFontFeatureSettings("tnum");
    pill.setGravity(Gravity.CENTER);
    pill.setMinWidth(a.dp(minWidthDp));
    Ui.pad(pill, 8, 4, 8, 4);
    pill.setBackground(Ui.shape(tabTrackColor, a.dp(10)));
    return pill;
  }

  private void styleValuePill(TextView pill, boolean active) {
    pill.setTextColor(active ? primaryColor : mutedColor);
    pill.setBackground(Ui.shape(active ? selectedColor : tabTrackColor, a.dp(10)));
  }

  private LinearLayout buildCropPanel() {
    LinearLayout panel = Ui.column(a);
    Ui.pad(panel, 12, 2, 12, 2);

    LinearLayout strRow = Ui.row(a);
    strRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(strRow, 4, 0, 4, 4);
    straightenLabel = Ui.label(a, a.getString(R.string.editor_straighten), 12, inkColor);
    straightenLabel.setTypeface(mediumTypeface);
    straightenLabel.setMinWidth(a.dp(66));
    strRow.addView(straightenLabel, -2, -2);

    straightenBar = new StudioSlider(a, -450, 450, 0, true);
    straightenBar.setContentDescription(a.getString(R.string.editor_straighten));
    var strLp = new LinearLayout.LayoutParams(0, a.dp(34), 1f);
    strLp.setMargins(a.dp(6), 0, a.dp(6), 0);
    strRow.addView(straightenBar, strLp);

    straightenValue = makeValuePill("0.0°", 50);
    strRow.addView(straightenValue, -2, -2);

    Runnable resetStraighten =
        () -> {
          if (Math.abs(edit.straightenDegrees) > 0.05f) {
            HistoryState before = captureState();
            edit.straightenDegrees = 0f;
            pushHistory(before);
            syncCropControls();
            onEditMutated();
            a.haptic(straightenValue, HapticFeedbackConstants.CLOCK_TICK);
          }
        };
    straightenLabel.setOnClickListener(v -> resetStraighten.run());
    straightenValue.setOnClickListener(v -> resetStraighten.run());
    straightenBar.setListener(
        new StudioSlider.Listener() {
          @Override
          public void onStart() {
            draggingSlider = true;
            sliderStartSnapshot = captureState();
            canvasView.setStraightenGrid(true, false);
            canvasView.setRuleOfThirds(true, false);
            canvasView.updateRefreshLock();
          }

          @Override
          public void onChanged(int progress, boolean fromUser, boolean crossedZero) {
            float deg = progress / 10f;
            updateStraightenReadout(deg);
            if (fromUser) {
              edit.straightenDegrees = deg;
              if (crossedZero) {
                a.haptic(straightenBar, HapticFeedbackConstants.CLOCK_TICK);
              }
              canvasView.pulseRefreshLock();
              updateToolbarButtons();
              canvasView.invalidate();
            }
          }

          @Override
          public void onStop() {
            canvasView.setStraightenGrid(false, true);
            canvasView.setRuleOfThirds(false, true);
            draggingSlider = false;
            canvasView.updateRefreshLock();
            if (sliderStartSnapshot != null) {
              pushHistory(sliderStartSnapshot);
              sliderStartSnapshot = null;
              updateToolbarButtons();
            }
          }

          @Override
          public void onDoubleTapReset() {
            resetStraighten.run();
          }
        });
    panel.addView(strRow, -1, a.dp(38));

    HorizontalScrollView actionScroll = new HorizontalScrollView(a);
    actionScroll.setHorizontalScrollBarEnabled(false);
    DisplayRefresh.requestHighFrameRate(actionScroll);
    LinearLayout actionRow = Ui.row(a);
    actionRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(actionRow, 2, 4, 2, 4);

    TextView rotateChip = makeIconChip(R.drawable.ic_rotate, a.getString(R.string.editor_rotate), false);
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

    TextView flipHChip = makeIconChip(R.drawable.ic_flip, a.getString(R.string.editor_flip_h), false);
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

    TextView flipVChip = makeIconChip(R.drawable.ic_flip, a.getString(R.string.editor_flip_v), true);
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

    View divider = new View(a);
    divider.setBackgroundColor(outlineVariantColor);
    var divLp = new LinearLayout.LayoutParams(Math.max(1, a.dp(1)), a.dp(20));
    divLp.setMargins(a.dp(2), 0, a.dp(9), 0);
    actionRow.addView(divider, divLp);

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
    Ui.pad(panel, 12, 2, 12, 2);

    LinearLayout activeRow = Ui.row(a);
    activeRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(activeRow, 4, 0, 4, 4);
    adjustActiveLabel = Ui.label(a, ADJUST_LABELS[0], 13, inkColor);
    adjustActiveLabel.setTypeface(mediumTypeface);
    adjustActiveLabel.setMinWidth(a.dp(74));
    activeRow.addView(adjustActiveLabel, -2, -2);

    adjustActiveBar = new StudioSlider(a, -100, 100, 0, true);
    adjustActiveBar.setContentDescription(ADJUST_LABELS[0]);
    var barLp = new LinearLayout.LayoutParams(0, a.dp(34), 1f);
    barLp.setMargins(a.dp(6), 0, a.dp(6), 0);
    activeRow.addView(adjustActiveBar, barLp);

    adjustActiveValue = makeValuePill("0", 44);
    activeRow.addView(adjustActiveValue, -2, -2);

    Runnable resetActiveAdjust =
        () -> {
          if (Math.abs(getAdjustValue(activeAdjustTool)) > 0.002f) {
            HistoryState before = captureState();
            setAdjustValue(activeAdjustTool, 0f);
            autoApplied = false;
            pendingAutoApply = false;
            pushHistory(before);
            syncAdjustControls();
            canvasView.invalidateFilterOnly();
            updateToolbarButtons();
            a.haptic(adjustActiveValue, HapticFeedbackConstants.CLOCK_TICK);
          }
        };
    adjustActiveLabel.setOnClickListener(v -> resetActiveAdjust.run());
    adjustActiveValue.setOnClickListener(v -> resetActiveAdjust.run());

    adjustActiveBar.setListener(
        new StudioSlider.Listener() {
          @Override
          public void onStart() {
            draggingSlider = true;
            sliderStartSnapshot = captureState();
            canvasView.updateRefreshLock();
          }

          @Override
          public void onChanged(int progress, boolean fromUser, boolean crossedZero) {
            updateAdjustReadout(progress);
            if (fromUser) {
              setAdjustValue(activeAdjustTool, progress / 100f);
              autoApplied = false;
              pendingAutoApply = false;
              if (crossedZero) {
                a.haptic(adjustActiveBar, HapticFeedbackConstants.CLOCK_TICK);
              }
              canvasView.pulseRefreshLock();
              syncAdjustToolChips();
              canvasView.invalidateFilterOnly();
              updateToolbarButtons();
            }
          }

          @Override
          public void onStop() {
            draggingSlider = false;
            canvasView.updateRefreshLock();
            if (sliderStartSnapshot != null) {
              pushHistory(sliderStartSnapshot);
              sliderStartSnapshot = null;
              updateToolbarButtons();
            }
          }

          @Override
          public void onDoubleTapReset() {
            resetActiveAdjust.run();
          }
        });
    panel.addView(activeRow, -1, a.dp(38));

    HorizontalScrollView toolScroll = new HorizontalScrollView(a);
    toolScroll.setHorizontalScrollBarEnabled(false);
    DisplayRefresh.requestHighFrameRate(toolScroll);
    LinearLayout toolRow = Ui.row(a);
    toolRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(toolRow, 2, 4, 2, 4);

    autoChip = makeIconChip(R.drawable.ic_auto_fix, a.getString(R.string.editor_auto), false);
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
      FrameLayout chipWrap = new FrameLayout(a);
      TextView chip = makeChip(ADJUST_LABELS[i], i == 0);
      chipWrap.addView(chip, -2, -2);

      View dot = new View(a);
      dot.setBackground(Ui.shape(primaryColor, a.dp(3)));
      dot.setVisibility(View.GONE);
      var dotLp = new FrameLayout.LayoutParams(a.dp(5), a.dp(5), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
      dotLp.bottomMargin = a.dp(3);
      chipWrap.addView(dot, dotLp);

      chip.setOnClickListener(
          v -> {
            activeAdjustTool = idx;
            syncAdjustControls();
            a.haptic(chip, HapticFeedbackConstants.CLOCK_TICK);
          });
      adjustToolChips.add(chip);
      adjustToolDots.add(dot);
      toolRow.addView(chipWrap, chipLayoutParams());
    }
    toolScroll.addView(toolRow, -2, -2);
    panel.addView(toolScroll, -1, -2);
    return panel;
  }

  private LinearLayout buildFilterPanel() {
    LinearLayout panel = Ui.column(a);
    Ui.pad(panel, 12, 0, 12, 0);

    filterStrengthRow = Ui.row(a);
    filterStrengthRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(filterStrengthRow, 4, 0, 4, 0);
    filterStrengthLabel = Ui.label(a, a.getString(R.string.editor_strength), 12, inkColor);
    filterStrengthLabel.setTypeface(mediumTypeface);
    filterStrengthLabel.setMinWidth(a.dp(58));
    filterStrengthRow.addView(filterStrengthLabel, -2, -2);

    filterStrengthBar = new StudioSlider(a, 0, 100, 100, false);
    filterStrengthBar.setContentDescription(a.getString(R.string.editor_strength));
    var fLp = new LinearLayout.LayoutParams(0, a.dp(30), 1f);
    fLp.setMargins(a.dp(6), 0, a.dp(6), 0);
    filterStrengthRow.addView(filterStrengthBar, fLp);

    filterStrengthValue = makeValuePill("100%", 46);
    filterStrengthRow.addView(filterStrengthValue, -2, -2);

    Runnable resetStrength =
        () -> {
          if (edit.filter != PhotoEdit.Filter.ORIGINAL && edit.filterStrength < 0.998f) {
            HistoryState before = captureState();
            edit.filterStrength = 1f;
            pushHistory(before);
            syncFilterControls();
            canvasView.invalidateFilterOnly();
            updateToolbarButtons();
            a.haptic(filterStrengthValue, HapticFeedbackConstants.CLOCK_TICK);
          }
        };
    filterStrengthLabel.setOnClickListener(v -> resetStrength.run());
    filterStrengthValue.setOnClickListener(v -> resetStrength.run());
    filterStrengthBar.setListener(
        new StudioSlider.Listener() {
          @Override
          public void onStart() {
            draggingSlider = true;
            sliderStartSnapshot = captureState();
            canvasView.updateRefreshLock();
          }

          @Override
          public void onChanged(int progress, boolean fromUser, boolean crossedZero) {
            filterStrengthValue.setText(a.getString(R.string.editor_value_pct, progress));
            styleValuePill(filterStrengthValue, edit.filter != PhotoEdit.Filter.ORIGINAL && progress < 100);
            if (fromUser) {
              edit.filterStrength = progress / 100f;
              canvasView.pulseRefreshLock();
              canvasView.invalidateFilterOnly();
              updateToolbarButtons();
            }
          }

          @Override
          public void onStop() {
            draggingSlider = false;
            canvasView.updateRefreshLock();
            if (sliderStartSnapshot != null) {
              pushHistory(sliderStartSnapshot);
              sliderStartSnapshot = null;
              updateToolbarButtons();
            }
          }

          @Override
          public void onDoubleTapReset() {
            resetStrength.run();
          }
        });
    panel.addView(filterStrengthRow, -1, a.dp(32));

    filterScroll = new HorizontalScrollView(a);
    filterScroll.setHorizontalScrollBarEnabled(false);
    DisplayRefresh.requestHighFrameRate(filterScroll);
    LinearLayout row = Ui.row(a);
    Ui.pad(row, 2, 2, 2, 0);
    int cardSize = a.dp(50);
    int borderPad = a.dp(2);

    for (PhotoEdit.Filter f : PhotoEdit.Filter.values()) {
      LinearLayout card = Ui.column(a);
      card.setGravity(Gravity.CENTER_HORIZONTAL);
      Ui.pad(card, 2, 1, 2, 1);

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
          new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, android.graphics.Outline outline) {
              outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), a.dp(10));
            }
          });
      filterThumbViews.add(thumb);
      borderWrap.addView(thumb, cardSize, cardSize);
      card.addView(borderWrap, -2, -2);

      TextView label = Ui.label(a, f.label, 11, inkColor);
      label.setTypeface(regularTypeface);
      label.setGravity(Gravity.CENTER);
      Ui.pad(label, 0, 3, 0, 0);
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
              pulseCardSelection(card);
              scrollFilterCardIntoView(card);
              canvasView.invalidateFilterOnly();
              updateToolbarButtons();
              a.haptic(card, HapticFeedbackConstants.CLOCK_TICK);
            }
          });
      filterCards.add(card);
      var cardLp = new LinearLayout.LayoutParams(-2, -2);
      cardLp.setMarginEnd(a.dp(6));
      row.addView(card, cardLp);
    }
    filterScroll.addView(row, -2, -2);
    panel.addView(filterScroll, -1, -2);
    return panel;
  }

  private LinearLayout buildMarkupPanel() {
    LinearLayout panel = Ui.column(a);
    Ui.pad(panel, 12, 2, 12, 2);

    LinearLayout topRow = Ui.row(a);
    topRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(topRow, 4, 0, 4, 4);

    TextView sizeLabel = Ui.label(a, "Brush", 12, inkColor);
    sizeLabel.setTypeface(mediumTypeface);
    sizeLabel.setMinWidth(a.dp(44));
    topRow.addView(sizeLabel, -2, -2);

    markupSizeBar = new StudioSlider(a, 0, 100, markupSizeProgress, false);
    markupSizeBar.setContentDescription("Brush size");
    var sizeLp = new LinearLayout.LayoutParams(0, a.dp(34), 1f);
    sizeLp.setMargins(a.dp(6), 0, a.dp(8), 0);
    topRow.addView(markupSizeBar, sizeLp);

    FrameLayout dotWrap = new FrameLayout(a);
    markupBrushDot = new View(a);
    dotWrap.addView(markupBrushDot, new FrameLayout.LayoutParams(a.dp(10), a.dp(10), Gravity.CENTER));
    var dotWrapLp = new LinearLayout.LayoutParams(a.dp(28), a.dp(28));
    dotWrapLp.setMarginEnd(a.dp(8));
    topRow.addView(dotWrap, dotWrapLp);

    markupClearButton = makeChip("Clear", false);
    markupClearButton.setOnClickListener(
        v -> {
          if (!edit.hasMarkup() || saving || closed) return;
          HistoryState before = captureState();
          edit.strokes.clear();
          pushHistory(before);
          syncMarkupControls();
          updateToolbarButtons();
          canvasView.invalidate();
          a.haptic(markupClearButton, HapticFeedbackConstants.CLOCK_TICK);
        });
    topRow.addView(markupClearButton, -2, a.dp(32));

    markupSizeBar.setListener(
        new StudioSlider.Listener() {
          @Override
          public void onStart() {
            draggingSlider = true;
            canvasView.updateRefreshLock();
          }

          @Override
          public void onChanged(int progress, boolean fromUser, boolean crossedZero) {
            markupSizeProgress = progress;
            updateMarkupBrushDot();
          }

          @Override
          public void onStop() {
            draggingSlider = false;
            canvasView.updateRefreshLock();
          }

          @Override
          public void onDoubleTapReset() {
            markupSizeProgress = 28;
            markupSizeBar.setProgress(28);
            updateMarkupBrushDot();
            a.haptic(markupSizeBar, HapticFeedbackConstants.CLOCK_TICK);
          }
        });
    panel.addView(topRow, -1, a.dp(38));

    HorizontalScrollView swatchScroll = new HorizontalScrollView(a);
    swatchScroll.setHorizontalScrollBarEnabled(false);
    DisplayRefresh.requestHighFrameRate(swatchScroll);
    LinearLayout swatchRow = Ui.row(a);
    swatchRow.setGravity(Gravity.CENTER_VERTICAL);
    Ui.pad(swatchRow, 4, 4, 4, 4);

    int ringSize = a.dp(36);
    int innerSize = a.dp(26);
    for (int i = 0; i < MARKUP_COLORS.length; i++) {
      final int idx = i;
      int swatchColor = MARKUP_COLORS[i];
      FrameLayout ring = new FrameLayout(a);
      View dot = new View(a);
      GradientDrawable dotBg = Ui.shape(swatchColor, innerSize / 2);
      if (swatchColor == 0xFFFFFFFF || swatchColor == 0xFF1F1A17) {
        dotBg.setStroke(Math.max(1, a.dp(1)), outlineVariantColor);
      }
      dot.setBackground(dotBg);
      ring.addView(dot, new FrameLayout.LayoutParams(innerSize, innerSize, Gravity.CENTER));
      ring.setOnClickListener(
          v -> {
            if (markupColorIndex != idx) {
              markupColorIndex = idx;
              syncMarkupControls();
              pulseCardSelection(ring);
              a.haptic(ring, HapticFeedbackConstants.CLOCK_TICK);
            }
          });
      markupSwatchViews.add(ring);
      var lp = new LinearLayout.LayoutParams(ringSize, ringSize);
      lp.setMarginEnd(a.dp(8));
      swatchRow.addView(ring, lp);
    }
    swatchScroll.addView(swatchRow, -2, -2);
    panel.addView(swatchScroll, -1, -2);
    return panel;
  }

  private float brushDiameterPx() {
    float t = Math.max(0f, Math.min(1f, markupSizeProgress / 100f));
    return a.dp(MIN_BRUSH_DP + (MAX_BRUSH_DP - MIN_BRUSH_DP) * t);
  }

  private void updateMarkupBrushDot() {
    if (markupBrushDot == null) return;
    int color = MARKUP_COLORS[markupColorIndex];
    int px = Math.max(a.dp(3), Math.min(a.dp(24), Math.round(brushDiameterPx())));
    var lp = (FrameLayout.LayoutParams) markupBrushDot.getLayoutParams();
    lp.width = px;
    lp.height = px;
    markupBrushDot.setLayoutParams(lp);
    GradientDrawable bg = Ui.shape(color, px / 2);
    if (color == 0xFFFFFFFF || color == 0xFF1F1A17) {
      bg.setStroke(Math.max(1, a.dp(1)), outlineVariantColor);
    }
    markupBrushDot.setBackground(bg);
  }

  private void pulseCardSelection(View target) {
    int dur = a.settings.duration(220);
    if (dur <= 0) return;
    target.animate().cancel();
    target.setScaleX(0.92f);
    target.setScaleY(0.92f);
    target
        .animate()
        .scaleX(1f)
        .scaleY(1f)
        .setDuration(dur)
        .setInterpolator(Motion.SPRING_POP)
        .start();
  }

  private void scrollFilterCardIntoView(View card) {
    if (filterScroll == null || filterScroll.getWidth() <= 0) return;
    int targetX = card.getLeft() - (filterScroll.getWidth() - card.getWidth()) / 2;
    filterScroll.smoothScrollTo(Math.max(0, targetX), 0);
  }

  private TextView makeChip(String text, boolean selected) {
    TextView chip = Ui.label(a, text, 12, selected ? onPrimaryColor : inkColor);
    chip.setTypeface(mediumTypeface);
    chip.setGravity(Gravity.CENTER);
    Ui.pad(chip, 13, 7, 13, 7);
    chip.setMinHeight(a.dp(34));
    chip.setBackground(Ui.shape(selected ? primaryColor : tileColor, a.dp(17)));
    return chip;
  }

  private TextView makeIconChip(int iconRes, String text, boolean rotate90) {
    TextView chip = makeChip(text, false);
    var drawable = ContextCompat.getDrawable(a, iconRes);
    if (drawable != null) {
      Drawable icon = drawable.mutate();
      int size = a.dp(16);
      if (rotate90) {
        icon = new RotatedIconDrawable(icon, 90f, size);
      }
      icon.setBounds(0, 0, size, size);
      icon.setTint(inkColor);
      chip.setCompoundDrawablesRelative(icon, null, null, null);
      chip.setCompoundDrawablePadding(a.dp(5));
    }
    return chip;
  }

  private LinearLayout.LayoutParams chipLayoutParams() {
    var lp = new LinearLayout.LayoutParams(-2, -2);
    lp.setMarginEnd(a.dp(7));
    return lp;
  }

  private void styleChip(TextView chip, boolean selected) {
    chip.setTextColor(selected ? onPrimaryColor : inkColor);
    chip.setBackground(Ui.shape(selected ? primaryColor : tileColor, a.dp(17)));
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
    if (prevTab == TAB_CROP && tab != TAB_CROP) {
      canvasView.cancelActiveCropDrag();
    }
    if (prevTab == TAB_MARKUP && tab != TAB_MARKUP) {
      canvasView.cancelActiveStroke();
    }

    LinearLayout[] panels = allPanels();
    int dur = a.settings.duration(180);
    int gen = ++tabAnimGen;
    boolean animate = prevTab != tab && dur > 0;

    for (int i = 0; i < TAB_COUNT; i++) {
      boolean active = i == tab;
      modeTabs[i].setTextColor(active ? onPrimaryColor : inkColor);
      LinearLayout panel = panels[i];
      panel.animate().setListener(null).setUpdateListener(null).cancel();

      if (active) {
        panel.setVisibility(View.VISIBLE);
        if (animate) {
          float dir = tab > prevTab ? 1f : -1f;
          panel.setAlpha(0f);
          panel.setTranslationX(dir * a.dp(18));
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
                      if (tabAnimGen == gen) {
                        tabAnimating = false;
                        updateChromeRefreshLock();
                      }
                    }
                  })
              .start();
        } else {
          panel.setAlpha(1f);
          panel.setTranslationX(0f);
        }
      } else if (animate && i == prevTab) {
        final int panelIdx = i;
        float dir = tab > prevTab ? -1f : 1f;
        panel
            .animate()
            .alpha(0f)
            .translationX(dir * a.dp(14))
            .setDuration(Math.max(80, dur * 3 / 4))
            .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
            .setListener(
                new AnimatorListenerAdapter() {
                  @Override
                  public void onAnimationEnd(Animator animation) {
                    panel.animate().setListener(null).setUpdateListener(null);
                    if (activeTab != panelIdx) {
                      panel.setVisibility(View.GONE);
                      panel.setAlpha(1f);
                      panel.setTranslationX(0f);
                    }
                  }
                })
            .start();
      } else {
        panel.setAlpha(1f);
        panel.setTranslationX(0f);
        panel.setVisibility(View.GONE);
      }
    }

    if (animate) {
      tabAnimating = true;
      updateChromeRefreshLock();
      animateTabIndicatorTo(tab);
    } else {
      tabAnimating = false;
      updateChromeRefreshLock();
      cancelTabIndicatorAnim();
      tabIndicatorPos = tab;
      positionTabIndicator(tab);
    }

    canvasView.setCropModeAnimated(tab == TAB_CROP, prevTab != tab);
    if ((tab == TAB_CROP || prevTab == TAB_CROP) && edit.hasCropOrOrientationEdits()) {
      canvasView.resetInspectZoomAnimated();
    } else {
      canvasView.clampZoomAndRefresh();
    }
    updateDimsBadge(prevTab != tab);
    updateZoomBadge();
  }

  private float originalOrientedAspect() {
    int baseW =
        trueSourceWidth > 0
            ? trueSourceWidth
            : (preview != null && !preview.isRecycled() ? preview.getWidth() : 0);
    int baseH =
        trueSourceHeight > 0
            ? trueSourceHeight
            : (preview != null && !preview.isRecycled() ? preview.getHeight() : 0);
    if (baseW <= 0 || baseH <= 0) return 1f;
    boolean swapped = edit.rotationDegrees % 180 != 0;
    float w = swapped ? baseH : baseW;
    float h = swapped ? baseW : baseH;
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
    styleValuePill(adjustActiveValue, progress != 0);
  }

  private void updateStraightenReadout(float deg) {
    if (Math.abs(deg) < 0.05f) deg = 0f;
    straightenValue.setText(
        a.getString(
            deg > 0.05f ? R.string.editor_value_deg_signed : R.string.editor_value_deg, deg));
    styleValuePill(straightenValue, Math.abs(deg) > 0.05f);
  }

  private void updateDimsBadge(boolean animate) {
    int baseW =
        trueSourceWidth > 0
            ? trueSourceWidth
            : (preview != null && !preview.isRecycled() ? preview.getWidth() : 0);
    int baseH =
        trueSourceHeight > 0
            ? trueSourceHeight
            : (preview != null && !preview.isRecycled() ? preview.getHeight() : 0);
    boolean show = activeTab == TAB_CROP && baseW > 0 && baseH > 0;
    if (show) {
      long maxPixels =
          PhotoEdit.maxExportPixelsForHeap(
              Runtime.getRuntime().maxMemory(), !edit.hasCropOrOrientationEdits());
      int[] outDims =
          PhotoEdit.computeExportOutputDimensions(
              baseW, baseH, edit, PhotoEdit.MAX_EXPORT_DIMENSION, maxPixels);
      dimsBadge.setText(a.getString(R.string.editor_dims_format, outDims[0], outDims[1]));
    }
    int dur = animate ? a.settings.duration(140) : 0;
    dimsBadge.animate().cancel();
    if (dur <= 0) {
      dimsBadge.setAlpha(show ? 1f : 0f);
      dimsBadge.setVisibility(show ? View.VISIBLE : View.GONE);
    } else if (show) {
      if (dimsBadge.getVisibility() != View.VISIBLE) {
        dimsBadge.setAlpha(0f);
        dimsBadge.setVisibility(View.VISIBLE);
      }
      dimsBadge.animate().alpha(1f).setDuration(dur).setInterpolator(Motion.DECELERATE).start();
    } else {
      dimsBadge
          .animate()
          .alpha(0f)
          .setDuration(dur)
          .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
          .withEndAction(
              () -> {
                if (activeTab != TAB_CROP) dimsBadge.setVisibility(View.GONE);
              })
          .start();
    }
  }

  private void updateZoomBadge() {
    if (zoomBadge == null || canvasView == null) return;
    float z = canvasView.currentZoom();
    float cover = canvasView.coverZoom();
    if (z > 1.05f) {
      zoomBadge.setText(String.format(Locale.ROOT, "%.1f× · Fit", z));
      zoomBadge.setContentDescription("Reset zoom to fit");
      zoomBadge.setVisibility(View.VISIBLE);
    } else if (cover > 1.5f) {
      zoomBadge.setText("Zoom in");
      zoomBadge.setContentDescription("Zoom in to edit detail");
      zoomBadge.setVisibility(View.VISIBLE);
    } else {
      zoomBadge.setVisibility(View.GONE);
    }
  }

  private void onEditMutated() {
    updateDimsBadge(false);
    updateZoomBadge();
    updateToolbarButtons();
    canvasView.invalidate();
  }

  private void updateToolbarButtons() {
    boolean dirty = edit.hasEdits();
    boolean busy = saving || draggingSlider;

    resetButton.setEnabled(dirty && !saving);
    resetButton.setAlpha(dirty && !saving ? 1f : 0.36f);

    saveButton.setEnabled(dirty && !saving);
    saveButton.setAlpha(saving ? 0.72f : (dirty ? 1f : 0.38f));

    boolean canCompare = dirty && !saving;
    compareButton.setEnabled(canCompare);
    compareButton.setAlpha(canCompare ? 1f : 0.30f);

    boolean canUndo = !undoStack.isEmpty() && !busy;
    undoButton.setEnabled(canUndo);
    undoButton.setAlpha(canUndo ? 1f : 0.30f);

    boolean canRedo = !redoStack.isEmpty() && !busy;
    redoButton.setEnabled(canRedo);
    redoButton.setAlpha(canRedo ? 1f : 0.30f);

    if (markupClearButton != null) {
      boolean hasMarkup = edit.hasMarkup() && !saving;
      markupClearButton.setEnabled(hasMarkup);
      markupClearButton.setAlpha(hasMarkup ? 1f : 0.36f);
    }
  }

  private void syncAspectChips() {
    for (int i = 0; i < aspectChips.size(); i++) {
      TextView chip = aspectChips.get(i);
      chip.setText(aspectLabelFor(i));
      styleChip(chip, i == selectedAspectIdx);
    }
  }

  private void syncCropControls() {
    int p = Math.round(edit.straightenDegrees * 10f);
    straightenBar.setProgress(p);
    updateStraightenReadout(edit.straightenDegrees);
    syncAspectChips();
    updateDimsBadge(false);
  }

  private void syncAdjustToolChips() {
    if (autoChip != null) styleChip(autoChip, autoApplied);
    for (int i = 0; i < adjustToolChips.size(); i++) {
      boolean selected = i == activeAdjustTool;
      boolean modified = Math.abs(getAdjustValue(i)) > 0.002f;
      styleChip(adjustToolChips.get(i), selected);
      View dot = adjustToolDots.get(i);
      dot.setVisibility(modified ? View.VISIBLE : View.GONE);
      if (modified) {
        dot.setBackground(Ui.shape(selected ? onPrimaryColor : primaryColor, a.dp(3)));
      }
    }
  }

  private void syncAdjustControls() {
    adjustActiveLabel.setText(ADJUST_LABELS[activeAdjustTool]);
    adjustActiveBar.setContentDescription(ADJUST_LABELS[activeAdjustTool]);
    boolean uni = isUnidirectionalTool(activeAdjustTool);
    int min = uni ? 0 : -100;
    int val = Math.round(getAdjustValue(activeAdjustTool) * 100f);
    adjustActiveBar.setRange(min, 100, !uni);
    adjustActiveBar.setProgress(Math.max(min, Math.min(100, val)));
    updateAdjustReadout(val);
    syncAdjustToolChips();
  }

  private void syncFilterControls() {
    PhotoEdit.Filter[] values = PhotoEdit.Filter.values();
    boolean hasFilter = edit.filter != PhotoEdit.Filter.ORIGINAL;
    float targetAlpha = hasFilter ? 1f : 0f;
    int dur = a.settings.duration(150);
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
    styleValuePill(filterStrengthValue, hasFilter && pct < 100);
    for (int i = 0; i < values.length; i++) {
      boolean selected = values[i] == edit.filter;
      View border = filterCardBorders.get(i);
      if (selected) {
        GradientDrawable ring = new GradientDrawable();
        ring.setColor(0x00000000);
        ring.setCornerRadius(a.dp(12));
        ring.setStroke(a.dp(2), primaryColor);
        border.setBackground(ring);
      } else {
        GradientDrawable ring = new GradientDrawable();
        ring.setColor(0x00000000);
        ring.setCornerRadius(a.dp(12));
        ring.setStroke(Math.max(1, a.dp(0.75f)), Color.argb(60, Color.red(outlineVariantColor),
            Color.green(outlineVariantColor), Color.blue(outlineVariantColor)));
        border.setBackground(ring);
      }
      TextView label = filterLabels.get(i);
      label.setTextColor(selected ? primaryColor : inkColor);
      label.setTypeface(selected ? mediumTypeface : regularTypeface);
    }
  }

  private void syncMarkupControls() {
    for (int i = 0; i < markupSwatchViews.size(); i++) {
      boolean selected = i == markupColorIndex;
      FrameLayout ring = markupSwatchViews.get(i);
      if (selected) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.TRANSPARENT);
        bg.setCornerRadius(a.dp(18));
        bg.setStroke(a.dp(2), primaryColor);
        ring.setBackground(bg);
      } else {
        ring.setBackground(null);
      }
    }
    updateMarkupBrushDot();
    if (markupClearButton != null) {
      boolean hasMarkup = edit.hasMarkup() && !saving;
      markupClearButton.setEnabled(hasMarkup);
      markupClearButton.setAlpha(hasMarkup ? 1f : 0.36f);
    }
  }

  private void syncAllControls() {
    syncCropControls();
    syncAdjustControls();
    syncFilterControls();
    syncMarkupControls();
    updateToolbarButtons();
    canvasView.invalidateFilterOnly();
  }

  private void saveCopy() {
    if (saving || closed || !edit.hasEdits() || a.ioExecutor.isShutdown()) return;
    saving = true;
    saveButton.setText(R.string.editor_saving);
    setSavingIndicatorVisible(true);
    updateToolbarButtons();
    PhotoEdit snapshot = edit.copy();
    final Context appCtx = a.getApplicationContext();
    try {
      a.ioExecutor.execute(
          () -> {
            Bitmap rendered = null;
            ContentResolver resolver = appCtx.getContentResolver();
            Uri pendingUri = null;
            try {
              SaveResult result = decodeAndRenderForSave(appCtx, snapshot);
              byte[] jxlExif = result != null ? result.jxlExif() : null;
              rendered = result != null ? result.bitmap() : null;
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
                    setSavingIndicatorVisible(false);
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
                    setSavingIndicatorVisible(false);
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
              if (rendered != null && !rendered.isRecycled()) rendered.recycle();
            }
          });
    } catch (RejectedExecutionException ignored) {
      saving = false;
      setSavingIndicatorVisible(false);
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

  @SuppressWarnings("deprecation")
  private static BitmapRegionDecoder openRegionDecoderForUri(Context ctx, Uri uri)
      throws IOException {
    ContentResolver resolver = ctx.getContentResolver();
    if (Build.VERSION.SDK_INT >= 31) {
      try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "r")) {
        if (pfd != null) return BitmapRegionDecoder.newInstance(pfd);
      }
    }
    try (InputStream in = resolver.openInputStream(uri)) {
      if (in != null) return BitmapRegionDecoder.newInstance(in, false);
    }
    return null;
  }

  private static int readExifOrientation(Context ctx, Uri uri) {
    try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
      if (in != null) {
        return new ExifInterface(in)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
      }
    } catch (IOException | RuntimeException ignored) {
    }
    return ExifInterface.ORIENTATION_NORMAL;
  }

  private SaveResult decodeAndRenderForSave(Context ctx, PhotoEdit snapshot) throws IOException {
    int rawW = trueSourceWidth;
    int rawH = trueSourceHeight;
    if (rawW <= 0 || rawH <= 0) {
      int[] probed = {0, 0};
      if (item.jxl()) {
        probeSessionDimensions(ctx, item, probed);
      } else {
        probeBitmapFactoryDimensions(ctx, item.uri(), probed);
        if (probed[0] <= 0 && AvifDecoder.isHeifFamily(item.mime(), item.name())) {
          android.util.Size sz = AvifDecoder.probeSize(ctx, item.uri());
          if (sz != null && sz.getWidth() > 0 && sz.getHeight() > 0) {
            probed[0] = sz.getWidth();
            probed[1] = sz.getHeight();
          }
        }
        if (probed[0] <= 0 && !item.cameraRaw()) {
          probeSessionDimensions(ctx, item, probed);
        }
      }
      if (probed[0] > 0 && probed[1] > 0) {
        rawW = probed[0];
        rawH = probed[1];
      }
    }
    boolean singleBuffer = !snapshot.hasCropOrOrientationEdits();
    long maxPixels =
        PhotoEdit.maxExportPixelsForHeap(Runtime.getRuntime().maxMemory(), singleBuffer);
    int[] targetDims =
        rawW > 0 && rawH > 0
            ? PhotoEdit.computeExportOutputDimensions(
                rawW, rawH, snapshot, PhotoEdit.MAX_EXPORT_DIMENSION, maxPixels)
            : new int[] {0, 0};
    boolean useRegionPath =
        !item.cameraRaw()
            && rawW > 0
            && rawH > 0
            && (snapshot.hasCropOrOrientationEdits() || (long) rawW * rawH > maxPixels);

    byte[] jxlExif = null;
    OutOfMemoryError lastOom = null;
    float[] scales = {1f, 0.75f, 0.55f, 0.40f};
    for (float scale : scales) {
      Bitmap intermediate = null;
      Bitmap rendered = null;
      try {
        int outW = targetDims[0] > 0 ? Math.max(1, Math.round(targetDims[0] * scale)) : 0;
        int outH = targetDims[1] > 0 ? Math.max(1, Math.round(targetDims[1] * scale)) : 0;

        // 1) Region-cropped hi-res path (keeps native detail on tall/large photos!)
        if (useRegionPath && outW > 0 && outH > 0) {
          int[] reg = PhotoEdit.computeSourceRegionForCrop(rawW, rawH, snapshot, 4);
          Rect regionInRaw = new Rect(reg[0], reg[1], reg[2], reg[3]);
          boolean swapped = (snapshot.rotationDegrees % 180) != 0;
          float orientedW = swapped ? rawH : rawW;
          float orientedH = swapped ? rawW : rawH;
          float cropW = Math.max(1f, (snapshot.cropRight - snapshot.cropLeft) * orientedW);
          float cropH = Math.max(1f, (snapshot.cropBottom - snapshot.cropTop) * orientedH);
          float outScale = Math.max(outW / cropW, outH / cropH);
          int reqW =
              Math.max(
                  1, Math.min(PhotoEdit.MAX_EXPORT_DIMENSION, Math.round(regionInRaw.width() * outScale)));
          int reqH =
              Math.max(
                  1,
                  Math.min(PhotoEdit.MAX_EXPORT_DIMENSION, Math.round(regionInRaw.height() * outScale)));
          if (item.jxl()) {
            try (Images.Session session = new Images.Session(ctx, item, 256, 1)) {
              if (jxlExif == null) {
                try {
                  jxlExif = session.exifBytes();
                } catch (IOException | RuntimeException ignored) {
                }
              }
              intermediate =
                  session.detail(regionInRaw, reqW, reqH, PhotoEdit.MAX_EXPORT_DIMENSION);
            } catch (Exception ignored) {
              intermediate = null;
            }
          } else {
            BitmapRegionDecoder decoder = null;
            try {
              int orientation = readExifOrientation(ctx, item.uri());
              decoder = openRegionDecoderForUri(ctx, item.uri());
              if (decoder != null) {
                int decRawW = decoder.getWidth();
                int decRawH = decoder.getHeight();
                boolean orientSwapped = orientation >= 5 && orientation <= 8;
                int orientW = orientSwapped ? decRawH : decRawW;
                int orientH = orientSwapped ? decRawW : decRawH;
                if (orientW == rawW && orientH == rawH) {
                  Rect rawArea =
                      Images.mapOrientedRectToRaw(regionInRaw, decRawW, decRawH, orientation);
                  if (!rawArea.isEmpty()) {
                    int sample =
                        Images.detailRegionSampleSize(
                            rawArea.width(),
                            rawArea.height(),
                            outScale,
                            PhotoEdit.MAX_EXPORT_DIMENSION);
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = sample;
                    opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    Bitmap rawChunk = decoder.decodeRegion(rawArea, opts);
                    if (rawChunk != null) {
                      intermediate =
                          orientation > 1
                              ? Images.applyExifOrientation(rawChunk, orientation)
                              : rawChunk;
                    }
                  }
                }
              }
            } catch (Exception ignored) {
              intermediate = null;
            } finally {
              if (decoder != null) decoder.recycle();
            }
          }
          if (intermediate != null) {
            rendered =
                PhotoEdit.renderEditedRegionBitmap(
                    intermediate, rawW, rawH, regionInRaw, snapshot, outW, outH);
            if (rendered != null) {
              return new SaveResult(rendered, jxlExif);
            }
          }
        }

        // 2) Full-image pixel-budget path (supports single-buffer in-place filtering!)
        long scaledBudget = Math.max(4_000_000L, Math.round(maxPixels * scale * scale));
        int[] srcDims =
            rawW > 0 && rawH > 0
                ? PhotoEdit.exportSourceDimensionsForBudget(
                    rawW, rawH, PhotoEdit.MAX_EXPORT_DIMENSION, scaledBudget)
                : new int[] {0, 0};
        if (!item.jxl()) {
          final int targetW = srcDims[0];
          final int targetH = srcDims[1];
          try {
            intermediate =
                ImageDecoder.decodeBitmap(
                    Images.source(ctx, item),
                    (decoder, info, src) -> {
                      decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                      if (singleBuffer) decoder.setMutableRequired(true);
                      int w = info.getSize().getWidth();
                      int h = info.getSize().getHeight();
                      int[] capped =
                          PhotoEdit.exportSourceDimensionsForBudget(
                              w, h, PhotoEdit.MAX_EXPORT_DIMENSION, scaledBudget);
                      if (targetW > 0 && targetH > 0 && (targetW < w || targetH < h)) {
                        decoder.setTargetSize(targetW, targetH);
                      } else if (capped[0] != w || capped[1] != h) {
                        decoder.setTargetSize(capped[0], capped[1]);
                      }
                    });
          } catch (IOException | IllegalArgumentException ignored) {
            intermediate = null;
          }
          if (intermediate != null) {
            if (singleBuffer && intermediate.isMutable()) {
              rendered = PhotoEdit.renderEditedBitmapInPlace(intermediate, snapshot);
              if (rendered == intermediate) {
                intermediate = null; // Ownership transferred to SaveResult
                return new SaveResult(rendered, jxlExif);
              }
            } else {
              rendered = PhotoEdit.renderEditedBitmap(intermediate, snapshot);
            }
            if (rendered != null) return new SaveResult(rendered, jxlExif);
          }
          if (intermediate == null && AvifDecoder.isHeifFamily(item.mime(), item.name())) {
            int maxAvifEdge =
                srcDims[0] > 0 && srcDims[1] > 0
                    ? Math.max(srcDims[0], srcDims[1])
                    : PhotoEdit.MAX_EXPORT_EDGE;
            intermediate = AvifDecoder.decodeFullSoftware(ctx, item, maxAvifEdge, null);
            if (intermediate != null) {
              rendered = PhotoEdit.renderEditedBitmap(intermediate, snapshot);
              if (rendered != null) return new SaveResult(rendered, jxlExif);
            }
          }
        }
        if (item.cameraRaw()) {
          int rawEdge =
              srcDims[0] > 0 && srcDims[1] > 0
                  ? Math.max(srcDims[0], srcDims[1])
                  : PhotoEdit.MAX_EXPORT_EDGE;
          try {
            intermediate = Images.rawPreview(ctx, item, rawEdge);
          } catch (IOException | RuntimeException ignored) {
            intermediate = null;
          }
          if (intermediate != null) {
            rendered = PhotoEdit.renderEditedBitmap(intermediate, snapshot);
            if (rendered != null) return new SaveResult(rendered, jxlExif);
          }
        }
        int sessionEdge =
            srcDims[0] > 0 && srcDims[1] > 0
                ? Math.max(srcDims[0], srcDims[1])
                : PhotoEdit.MAX_EXPORT_EDGE;
        try (Images.Session session = new Images.Session(ctx, item, sessionEdge, 1)) {
          if (item.jxl() && jxlExif == null) {
            try {
              jxlExif = session.exifBytes();
            } catch (IOException | RuntimeException ignored) {
            }
          }
          intermediate = session.render(0);
        } catch (Exception ignored) {
          intermediate = null;
        }
        if (intermediate != null) {
          rendered = PhotoEdit.renderEditedBitmap(intermediate, snapshot);
          if (rendered != null) return new SaveResult(rendered, jxlExif);
        }
        break; // Non-OOM failure; fall back to preview below.
      } catch (OutOfMemoryError oom) {
        lastOom = oom;
        if (rendered != null && rendered != intermediate && !rendered.isRecycled()) {
          rendered.recycle();
        }
        rendered = null;
        if (intermediate != null && !intermediate.isRecycled()) {
          intermediate.recycle();
        }
        intermediate = null;
        System.gc();
      } finally {
        if (intermediate != null && !intermediate.isRecycled()) {
          intermediate.recycle();
        }
      }
    }
    if (preview != null && !preview.isRecycled()) {
      Bitmap rendered = PhotoEdit.renderEditedBitmap(preview, snapshot);
      if (rendered != null) return new SaveResult(rendered, jxlExif);
    }
    if (lastOom != null) throw lastOom;
    throw new IOException("No image data available");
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
    cancelTabIndicatorAnim();
    toolbar.animate().setListener(null).setUpdateListener(null).cancel();
    bottomDock.animate().setListener(null).setUpdateListener(null).cancel();
    canvasView.animate().setListener(null).setUpdateListener(null).cancel();
    beforeBadge.animate().setListener(null).setUpdateListener(null).cancel();
    savingPill.animate().setListener(null).setUpdateListener(null).cancel();
    dimsBadge.animate().setListener(null).setUpdateListener(null).cancel();
    zoomBadge.animate().setListener(null).setUpdateListener(null).cancel();
    filterStrengthRow.animate().setListener(null).setUpdateListener(null).cancel();
    for (LinearLayout card : filterCards) card.animate().cancel();
    for (FrameLayout swatch : markupSwatchViews) swatch.animate().cancel();
    for (LinearLayout panel : allPanels()) {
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

  /** Programmatic crisp before/after split icon for hold-to-compare in the top bar. */
  private static final class CompareIconDrawable extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int size;

    CompareIconDrawable(int color, int size) {
      this.size = size;
      paint.setColor(color);
    }

    @Override
    public int getIntrinsicWidth() {
      return size;
    }

    @Override
    public int getIntrinsicHeight() {
      return size;
    }

    @Override
    public void draw(Canvas canvas) {
      Rect b = getBounds();
      float cx = b.exactCenterX();
      float cy = b.exactCenterY();
      float half = Math.min(b.width(), b.height()) * 0.36f;
      float r = half * 0.28f;
      float stroke = Math.max(1.5f, half * 0.20f);

      paint.setStyle(Paint.Style.STROKE);
      paint.setStrokeWidth(stroke);
      RectF frame = new RectF(cx - half, cy - half, cx + half, cy + half);
      canvas.drawRoundRect(frame, r, r, paint);

      paint.setStyle(Paint.Style.FILL);
      canvas.save();
      canvas.clipRect(cx, cy - half, cx + half, cy + half);
      canvas.drawRoundRect(frame, r, r, paint);
      canvas.restore();

      // Center vertical divider extending slightly past frame
      paint.setStyle(Paint.Style.STROKE);
      paint.setStrokeWidth(stroke);
      paint.setStrokeCap(Paint.Cap.ROUND);
      canvas.drawLine(cx, cy - half * 1.28f, cx, cy + half * 1.28f, paint);
    }

    @Override
    public void setAlpha(int alpha) {
      paint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
      paint.setColorFilter(colorFilter);
    }

    @Override
    public int getOpacity() {
      return PixelFormat.TRANSLUCENT;
    }
  }

  /** Lightweight rotated wrapper so Flip V shares ic_flip rotated 90° cleanly. */
  private static final class RotatedIconDrawable extends Drawable {
    private final Drawable inner;
    private final float degrees;
    private final int size;

    RotatedIconDrawable(Drawable inner, float degrees, int size) {
      this.inner = inner;
      this.degrees = degrees;
      this.size = size;
    }

    @Override
    public int getIntrinsicWidth() {
      return size;
    }

    @Override
    public int getIntrinsicHeight() {
      return size;
    }

    @Override
    public void setBounds(int left, int top, int right, int bottom) {
      super.setBounds(left, top, right, bottom);
      inner.setBounds(left, top, right, bottom);
    }

    @Override
    public void draw(Canvas canvas) {
      Rect b = getBounds();
      canvas.save();
      canvas.rotate(degrees, b.exactCenterX(), b.exactCenterY());
      inner.draw(canvas);
      canvas.restore();
    }

    @Override
    public void setTint(int tintColor) {
      inner.setTint(tintColor);
    }

    @Override
    public void setAlpha(int alpha) {
      inner.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
      inner.setColorFilter(colorFilter);
    }

    @Override
    public int getOpacity() {
      return PixelFormat.TRANSLUCENT;
    }
  }

  /**
   * Custom Material 3 studio slider supporting center-origin bipolar fill, zero-crossing haptics,
   * animated thumb enlargement on drag, and double-tap reset.
   */
  @SuppressLint("ViewConstructor")
  private final class StudioSlider extends View {
    interface Listener {
      void onStart();

      void onChanged(int progress, boolean fromUser, boolean crossedZero);

      void onStop();

      void onDoubleTapReset();
    }

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint activePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final GestureDetector tapDetector;

    private int min;
    private int max;
    private int progress;
    private boolean bipolar;
    private boolean dragging;
    private boolean suppressDragAfterDoubleTap;
    private float thumbScale = 1f;
    private ValueAnimator thumbAnim;
    private Listener listener;

    private final float padH, trackHalfH, baseThumbR;

    StudioSlider(Context c, int min, int max, int initial, boolean bipolar) {
      super(c);
      this.min = min;
      this.max = max;
      this.progress = Math.max(min, Math.min(max, initial));
      this.bipolar = bipolar;
      this.padH = a.dp(13);
      this.trackHalfH = a.dp(1.75f);
      this.baseThumbR = a.dp(7);
      setFocusable(true);

      trackPaint.setColor(outlineVariantColor);
      activePaint.setColor(primaryColor);
      tickPaint.setColor(mutedColor);
      tickPaint.setAlpha(150);
      tickPaint.setStrokeWidth(Math.max(1.5f, a.dp(1.25f)));
      tickPaint.setStrokeCap(Paint.Cap.ROUND);
      haloPaint.setColor(primaryColor);
      thumbPaint.setColor(primaryColor);

      tapDetector =
          new GestureDetector(
              c,
              new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDoubleTap(MotionEvent e) {
                  suppressDragAfterDoubleTap = true;
                  dragging = false;
                  animateThumbScale(1f);
                  if (listener != null) {
                    listener.onDoubleTapReset();
                  }
                  return true;
                }
              });
    }

    void setListener(Listener listener) {
      this.listener = listener;
    }

    void setRange(int min, int max, boolean bipolar) {
      this.min = min;
      this.max = max;
      this.bipolar = bipolar;
      this.progress = Math.max(min, Math.min(max, progress));
      invalidate();
    }

    void setProgress(int value) {
      int clamped = Math.max(min, Math.min(max, value));
      if (clamped == progress) return;
      progress = clamped;
      invalidate();
    }

    private float fractionFor(int val) {
      if (max <= min) return 0f;
      return (val - min) / (float) (max - min);
    }

    private float xFor(int val) {
      float usable = Math.max(1f, getWidth() - padH * 2f);
      return padH + fractionFor(val) * usable;
    }

    private int valueForX(float x) {
      float usable = Math.max(1f, getWidth() - padH * 2f);
      float frac = Math.max(0f, Math.min(1f, (x - padH) / usable));
      return min + Math.round(frac * (max - min));
    }

    private void animateThumbScale(float target) {
      if (thumbAnim != null) {
        thumbAnim.removeAllUpdateListeners();
        thumbAnim.cancel();
        thumbAnim = null;
      }
      int dur = a.settings.duration(130);
      if (dur <= 0) {
        thumbScale = target;
        invalidate();
        return;
      }
      ValueAnimator anim = ValueAnimator.ofFloat(thumbScale, target);
      anim.setDuration(dur);
      anim.setInterpolator(Motion.DECELERATE);
      anim.addUpdateListener(
          v -> {
            thumbScale = (float) v.getAnimatedValue();
            invalidate();
          });
      thumbAnim = anim;
      anim.start();
    }

    @Override
    protected void onDetachedFromWindow() {
      if (thumbAnim != null) {
        thumbAnim.removeAllUpdateListeners();
        thumbAnim.cancel();
        thumbAnim = null;
      }
      super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
      float w = getWidth();
      float cy = getHeight() * 0.5f;
      float left = padH;
      float right = w - padH;
      if (right <= left) return;

      canvas.drawRoundRect(left, cy - trackHalfH, right, cy + trackHalfH, trackHalfH, trackHalfH, trackPaint);

      float thumbX = xFor(progress);
      float originX = bipolar && min < 0 && max > 0 ? xFor(0) : left;
      float actL = Math.min(originX, thumbX);
      float actR = Math.max(originX, thumbX);
      if (actR - actL > 0.5f) {
        canvas.drawRoundRect(actL, cy - trackHalfH, actR, cy + trackHalfH, trackHalfH, trackHalfH, activePaint);
      }

      if (bipolar && min < 0 && max > 0) {
        canvas.drawLine(originX, cy - a.dp(6), originX, cy + a.dp(6), tickPaint);
      }

      float haloFrac = Math.max(0f, Math.min(1f, (thumbScale - 1f) / 0.30f));
      if (haloFrac > 0.02f) {
        haloPaint.setAlpha(Math.round(52f * haloFrac));
        canvas.drawCircle(thumbX, cy, baseThumbR * 1.95f * (0.85f + 0.15f * haloFrac), haloPaint);
      }

      float r = baseThumbR * thumbScale;
      canvas.drawCircle(thumbX, cy, r, thumbPaint);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
      int action = event.getActionMasked();
      if (action == MotionEvent.ACTION_DOWN) {
        suppressDragAfterDoubleTap = false;
      }
      tapDetector.onTouchEvent(event);
      if (suppressDragAfterDoubleTap) {
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
          suppressDragAfterDoubleTap = false;
        }
        return true;
      }
      switch (action) {
        case MotionEvent.ACTION_DOWN -> {
          if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
          dragging = true;
          animateThumbScale(1.30f);
          if (listener != null) listener.onStart();
          int next = valueForX(event.getX());
          if (next != progress) {
            int prev = progress;
            progress = next;
            boolean crossed = bipolar && PhotoEdit.crossedZero(prev, next);
            invalidate();
            if (listener != null) listener.onChanged(next, true, crossed);
          }
          return true;
        }
        case MotionEvent.ACTION_MOVE -> {
          if (!dragging) return false;
          int next = valueForX(event.getX());
          if (next != progress) {
            int prev = progress;
            progress = next;
            boolean crossed = bipolar && PhotoEdit.crossedZero(prev, next);
            invalidate();
            if (listener != null) listener.onChanged(next, true, crossed);
          }
          return true;
        }
        case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          if (dragging) {
            dragging = false;
            animateThumbScale(1f);
            if (listener != null) listener.onStop();
          }
          return true;
        }
        default -> {
          return false;
        }
      }
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
      super.onInitializeAccessibilityNodeInfo(info);
      info.setClassName(android.widget.SeekBar.class.getName());
      info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(
          AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, min, max, progress));
    }
  }

  /** Interactive preview canvas with unified nanosecond ValueAnimator engine. */
  @SuppressLint("ViewConstructor")
  private final class EditorCanvas extends View {
    private final Paint imagePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint vignettePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scrimPaint = new Paint();
    private final Paint borderShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fineGridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handleShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint liveStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path liveStrokePath = new Path();
    private final Matrix drawMatrix = new Matrix();
    private final Matrix invDrawMatrix = new Matrix();
    private final Matrix detailMatrix = new Matrix();
    private final RectF displayRect = new RectF();
    private final RectF displayScreenRect = new RectF();
    private final RectF cropScreen = new RectF();
    private final RectF cropOverlayRect = new RectF();
    private final RectF vigRect = new RectF();
    private final RectF tmpVisibleRect = new RectF();
    private final ColorMatrix colorMatrix = new ColorMatrix();
    private ColorMatrixColorFilter activeFilter;
    private Shader cachedVigShader;
    private float cachedVigLevel = -1f, cachedVigL, cachedVigT, cachedVigR, cachedVigB;

    private final float cornerHitRadius, edgeHitRadius, padPx, handleLen, midBarLen;
    private int activeHandle = HANDLE_NONE;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private float lastTouchX, lastTouchY;
    private float orientedScreenW, orientedScreenH;
    private float lastFrameL, lastFrameT, lastFrameW = 1f, lastFrameH = 1f;
    private HistoryState cropStartSnapshot;
    private long cropTouchDownMs;
    private float cropTouchStartX, cropTouchStartY;
    private boolean cropMovedFar;

    // Live markup stroke buffer (primitive array to avoid per-move allocations at 120 Hz)
    private boolean drawingStroke;
    private long strokeDownMs;
    private float lastStrokeScreenX, lastStrokeScreenY;
    private HistoryState strokeStartSnapshot;
    private int activeStrokeColor;
    private float activeStrokeWidthFrac;
    private float[] activeStrokePoints = new float[256];
    private int activeStrokeLen;

    private final GestureDetector inspectDetector;
    private final GestureDetector cropTapDetector;
    private final ScaleGestureDetector scaleDetector;
    private boolean pinching;
    private float prevFocusX, prevFocusY;
    private long lastPinchEndMs;
    private boolean draggingCrop, draggingInspect, canvasLockHeld;
    private boolean panGestureOnCrop;

    // Hi-res zoomed detail tile overlay (main-thread bitmap; decoder/session exclusively on detailExec)
    private Bitmap detailTile;
    private final Rect detailSrcRect = new Rect();
    private int detailTileW, detailTileH;
    private int detailGen;
    private volatile boolean detailDisposed;
    private boolean detailPendingImmediate;
    private final Runnable detailDebounceTask = () -> dispatchDetailTileLoad(detailPendingImmediate);
    // Accessed exclusively on detailExec:
    private BitmapRegionDecoder editorRegionDecoder;
    private int editorRegionOrientation = ExifInterface.ORIENTATION_NORMAL;
    private boolean editorRegionFailed;
    private Images.Session editorJxlSession;
    private boolean editorJxlFailed;

    private ValueAnimator animDriver;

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

    // 7. Rule-of-thirds crop overlay fade (fades in smoothly while dragging handles/straightening)
    private boolean thirdsAnimating;
    private long thirdsStartNanos;
    private int thirdsDurMs;
    private float thirdsFrom, thirdsTarget, thirdsAlpha;

    EditorCanvas(MainActivity c) {
      super(c);
      scrimPaint.setColor(0x9E000000);
      borderShadowPaint.setColor(0x44000000);
      borderShadowPaint.setStyle(Paint.Style.STROKE);
      borderShadowPaint.setStrokeWidth(c.dp(2.5f));
      borderPaint.setColor(0xFFFFFFFF);
      borderPaint.setStyle(Paint.Style.STROKE);
      borderPaint.setStrokeWidth(c.dp(1.25f));
      gridPaint.setColor(0xFFFFFFFF);
      gridPaint.setStyle(Paint.Style.STROKE);
      gridPaint.setStrokeWidth(Math.max(1f, c.dp(1)));
      fineGridPaint.setColor(0xFFFFFFFF);
      fineGridPaint.setStyle(Paint.Style.STROKE);
      fineGridPaint.setStrokeWidth(Math.max(1f, c.dp(0.75f)));
      handleShadowPaint.setColor(0x52000000);
      handleShadowPaint.setStyle(Paint.Style.STROKE);
      handleShadowPaint.setStrokeCap(Paint.Cap.ROUND);
      handleShadowPaint.setStrokeWidth(c.dp(5.5f));
      handlePaint.setColor(0xFFFFFFFF);
      handlePaint.setStyle(Paint.Style.STROKE);
      handlePaint.setStrokeCap(Paint.Cap.ROUND);
      handlePaint.setStrokeWidth(c.dp(3.5f));
      liveStrokePaint.setStyle(Paint.Style.STROKE);
      liveStrokePaint.setStrokeCap(Paint.Cap.ROUND);
      liveStrokePaint.setStrokeJoin(Paint.Join.ROUND);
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
                  toggleDoubleTapZoom(e.getX(), e.getY());
                  c.haptic(EditorCanvas.this, HapticFeedbackConstants.CLOCK_TICK);
                  return true;
                }

                @Override
                public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                  if (pinching || SystemClock.uptimeMillis() - lastPinchEndMs < 120) {
                    return false;
                  }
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
                    scheduleDetailTileLoad(false);
                    return true;
                  }
                  return false;
                }
              });
      cropTapDetector =
          new GestureDetector(
              c,
              new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDoubleTap(MotionEvent e) {
                  if (activeHandle != HANDLE_NONE && activeHandle != HANDLE_MOVE) return false;
                  cancelActiveCropDragWithoutHistory();
                  toggleDoubleTapZoom(e.getX(), e.getY());
                  c.haptic(EditorCanvas.this, HapticFeedbackConstants.CLOCK_TICK);
                  return true;
                }
              });
      scaleDetector =
          new ScaleGestureDetector(
              c,
              new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScaleBegin(ScaleGestureDetector detector) {
                  pinching = true;
                  prevFocusX = detector.getFocusX();
                  prevFocusY = detector.getFocusY();
                  inspectAnimating = false;
                  inspectZoomTarget = inspectZoom;
                  inspectPanXTarget = inspectPanX;
                  inspectPanYTarget = inspectPanY;
                  long now = SystemClock.uptimeMillis();
                  if (activeTab == TAB_CROP
                      && activeHandle != HANDLE_NONE
                      && (now - cropTouchDownMs < 160 || !cropMovedFar)) {
                    cancelActiveCropDragWithoutHistory();
                  }
                  if (activeTab == TAB_MARKUP
                      && drawingStroke
                      && (activeStrokeLen <= 12 || now - strokeDownMs < 160)) {
                    discardActiveStroke();
                  }
                  draggingInspect = true;
                  updateRefreshLock();
                  return true;
                }

                @Override
                public boolean onScale(ScaleGestureDetector detector) {
                  float factor = detector.getScaleFactor();
                  if (!Float.isFinite(factor) || factor <= 0f) return false;
                  float prevZoom = Math.max(0.5f, inspectZoom);
                  float nextZoom = Math.max(1f, Math.min(maxZoom(), prevZoom * factor));
                  float ratio = nextZoom / prevZoom;
                  float fx = detector.getFocusX();
                  float fy = detector.getFocusY();
                  float dfx = fx - prevFocusX;
                  float dfy = fy - prevFocusY;
                  prevFocusX = fx;
                  prevFocusY = fy;
                  float cx = getWidth() * 0.5f;
                  float cy = getHeight() * 0.5f;
                  inspectPanX = (fx - cx) - ((fx - cx) - inspectPanX) * ratio + dfx;
                  inspectPanY = (fy - cy) - ((fy - cy) - inspectPanY) * ratio + dfy;
                  inspectZoom = nextZoom;
                  clampInspectPan();
                  inspectZoomTarget = inspectZoom;
                  inspectPanXTarget = inspectPanX;
                  inspectPanYTarget = inspectPanY;
                  pulseRefreshLock();
                  invalidate();
                  updateZoomBadge();
                  scheduleDetailTileLoad(false);
                  return true;
                }

                @Override
                public void onScaleEnd(ScaleGestureDetector detector) {
                  pinching = false;
                  draggingInspect = false;
                  lastPinchEndMs = SystemClock.uptimeMillis();
                  if (inspectZoom < 1.04f) {
                    animateInspectTo(1f, 0f, 0f);
                  } else {
                    clampInspectPan();
                    inspectPanXTarget = inspectPanX;
                    inspectPanYTarget = inspectPanY;
                    scheduleDetailTileLoad(true);
                  }
                  updateRefreshLock();
                  updateZoomBadge();
                }
              });
      scaleDetector.setQuickScaleEnabled(false);
      invalidateFilterOnly();
    }

    float currentZoom() {
      return inspectZoom;
    }

    float coverZoom() {
      if (displayRect.isEmpty() || getWidth() <= 0 || getHeight() <= 0) return 1f;
      float availW = Math.max(1f, getWidth() - padPx * 2f);
      float availH = Math.max(1f, getHeight() - padPx * 2f);
      return Math.max(1f, Math.max(availW / displayRect.width(), availH / displayRect.height()));
    }

    float maxZoom() {
      float cover = coverZoom();
      float srcScale = 1f;
      int tw = trueSourceWidth;
      int th = trueSourceHeight;
      if (tw > 0 && th > 0 && !displayRect.isEmpty()) {
        boolean swapped = (edit.rotationDegrees % 180) != 0;
        float ow = swapped ? th : tw;
        float oh = swapped ? tw : th;
        srcScale = Math.max(ow / Math.max(1f, displayRect.width()), oh / Math.max(1f, displayRect.height()));
      }
      return Math.max(8f, Math.min(64f, Math.max(cover * 3f, srcScale * 2.5f)));
    }

    private float doubleTapZoom() {
      float cover = coverZoom();
      if (cover > 1.35f) {
        return Math.min(maxZoom(), Math.max(2.5f, cover));
      }
      return 2.5f;
    }

    private void toggleDoubleTapZoom(float focusX, float focusY) {
      if (inspectZoomTarget > 1.05f || inspectZoom > 1.05f) {
        animateInspectTo(1f, 0f, 0f);
      } else {
        zoomToPointAnimated(doubleTapZoom(), focusX, focusY);
      }
    }

    void zoomToCoverAnimated() {
      float target = Math.min(maxZoom(), Math.max(2f, coverZoom()));
      animateInspectTo(target, 0f, 0f);
    }

    private void zoomToPointAnimated(float targetZoom, float focusX, float focusY) {
      float z = Math.max(1f, Math.min(maxZoom(), targetZoom));
      float cx = getWidth() * 0.5f;
      float cy = getHeight() * 0.5f;
      float tx = (cx - focusX) * (z - 1f);
      float ty = (cy - focusY) * (z - 1f);
      float[] clamped = computeClampedPan(z, tx, ty);
      animateInspectTo(z, clamped[0], clamped[1]);
    }

    void onTrueDimensionsReady() {
      invalidate();
      updateZoomBadge();
      if (inspectZoom > 1.08f) {
        scheduleDetailTileLoad(true);
      }
    }

    void clampZoomAndRefresh() {
      clampInspectPan();
      inspectPanXTarget = inspectPanX;
      inspectPanYTarget = inspectPanY;
      invalidate();
      if (inspectZoom > 1.08f) {
        scheduleDetailTileLoad(true);
      }
    }

    private void discardActiveStroke() {
      drawingStroke = false;
      activeStrokeLen = 0;
      activeStrokeColor = 0;
      strokeStartSnapshot = null;
      updateRefreshLock();
      invalidate();
    }

    private void cancelActiveCropDragWithoutHistory() {
      if (activeHandle == HANDLE_NONE && !draggingCrop) return;
      if (cropStartSnapshot != null) {
        restoreState(cropStartSnapshot);
        cropStartSnapshot = null;
        snapCropToEdit();
        updateDimsBadge(false);
        updateToolbarButtons();
      }
      activeHandle = HANDLE_NONE;
      activePointerId = MotionEvent.INVALID_POINTER_ID;
      draggingCrop = false;
      cropMovedFar = false;
      setRuleOfThirds(false, true);
      updateRefreshLock();
      invalidate();
    }

    private boolean hasActiveCanvasAnimations() {
      return rotAnimating
          || flipXAnimating
          || flipYAnimating
          || cropRectAnimating
          || cropModeAnimating
          || inspectAnimating
          || fineGridAnimating
          || thirdsAnimating;
    }

    void updateRefreshLock() {
      boolean active =
          !forceClosed
              && (hasActiveCanvasAnimations()
                  || draggingCrop
                  || draggingInspect
                  || draggingSlider
                  || drawingStroke);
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
      drawingStroke = false;
      canvasLockHeld = false;
      a.motionRefreshLock.release(canvasLockToken);
    }

    void cancelActiveCropDrag() {
      if (activeHandle == HANDLE_NONE && !draggingCrop) return;
      activeHandle = HANDLE_NONE;
      activePointerId = MotionEvent.INVALID_POINTER_ID;
      draggingCrop = false;
      setRuleOfThirds(false, true);
      if (cropStartSnapshot != null) {
        pushHistory(cropStartSnapshot);
        cropStartSnapshot = null;
        updateToolbarButtons();
      }
      updateRefreshLock();
    }

    void cancelActiveStroke() {
      if (!drawingStroke) return;
      commitActiveStroke();
    }

    private void appendStrokePoint(float ox, float oy) {
      if (activeStrokeLen + 2 > activeStrokePoints.length) {
        activeStrokePoints = Arrays.copyOf(activeStrokePoints, activeStrokePoints.length * 2);
      }
      activeStrokePoints[activeStrokeLen++] = ox;
      activeStrokePoints[activeStrokeLen++] = oy;
    }

    private void commitActiveStroke() {
      drawingStroke = false;
      if (activeStrokeLen >= 2) {
        float[] pts = Arrays.copyOf(activeStrokePoints, activeStrokeLen);
        edit.strokes.add(new PhotoEdit.Stroke(activeStrokeColor, activeStrokeWidthFrac, pts));
        if (strokeStartSnapshot != null) {
          pushHistory(strokeStartSnapshot);
          strokeStartSnapshot = null;
        }
        syncMarkupControls();
        updateToolbarButtons();
      }
      activeStrokeLen = 0;
      activeStrokeColor = 0;
      updateRefreshLock();
      invalidate();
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
      thirdsAnimating = false;
      thirdsAlpha = thirdsTarget;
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
          updateZoomBadge();
          if (inspectZoom > 1.08f) {
            scheduleDetailTileLoad(true);
          } else {
            clearDetailTile();
          }
        } else {
          float e = Motion.EMPHASIZED.getInterpolation(frac);
          inspectZoom = inspectZoomFrom + (inspectZoomTarget - inspectZoomFrom) * e;
          inspectPanX = inspectPanXFrom + (inspectPanXTarget - inspectPanXFrom) * e;
          inspectPanY = inspectPanYFrom + (inspectPanYTarget - inspectPanYFrom) * e;
          anyActive = true;
          updateZoomBadge();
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

      if (thirdsAnimating) {
        float elapsed = Math.max(0f, (frameTimeNanos - thirdsStartNanos) * 1e-6f);
        float frac = thirdsDurMs > 0 ? Math.min(1f, elapsed / thirdsDurMs) : 1f;
        if (frac >= 1f) {
          thirdsAnimating = false;
          thirdsAlpha = thirdsTarget;
        } else {
          thirdsAlpha =
              thirdsFrom
                  + (thirdsTarget - thirdsFrom) * Motion.DECELERATE.getInterpolation(frac);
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
        updateZoomBadge();
        if (inspectZoom > 1.08f) scheduleDetailTileLoad(true);
        else clearDetailTile();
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
      int dur = a.settings.duration(fine ? 120 : 200);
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

    void setRuleOfThirds(boolean visible, boolean postDragRelease) {
      float target = visible ? 1f : 0f;
      int dur = a.settings.duration(visible ? 110 : 220);
      if (dur <= 0 || Math.abs(thirdsAlpha - target) < 0.001f) {
        thirdsAnimating = false;
        thirdsAlpha = thirdsTarget = target;
        ensureAnimDriver();
        invalidate();
        return;
      }
      thirdsFrom = thirdsAlpha;
      thirdsTarget = target;
      thirdsDurMs = dur;
      thirdsStartNanos = System.nanoTime();
      thirdsAnimating = true;
      ensureAnimDriver();
      if (postDragRelease && thirdsAnimating && !forceClosed) {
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
      fineGridAlpha = fineGridTarget = 0f;
      thirdsAnimating = false;
      thirdsAlpha = thirdsTarget = 0f;
      activeHandle = HANDLE_NONE;
      activePointerId = MotionEvent.INVALID_POINTER_ID;
      draggingCrop = false;
      draggingInspect = false;
      pinching = false;
      panGestureOnCrop = false;
      drawingStroke = false;
      activeStrokeLen = 0;
      activeStrokeColor = 0;
      releaseRefreshLock();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
      super.onSizeChanged(w, h, oldw, oldh);
      if (w > 0 && h > 0) {
        post(PhotoEditor.this::updateZoomBadge);
      }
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

    private float[] computeClampedPan(float zoom, float panX, float panY) {
      int vw = getWidth(), vh = getHeight();
      if (vw <= 0 || vh <= 0 || displayRect.isEmpty()) return new float[] {0f, 0f};
      float availW = Math.max(1f, vw - padPx * 2f);
      float availH = Math.max(1f, vh - padPx * 2f);
      float scaledW = displayRect.width() * zoom;
      float scaledH = displayRect.height() * zoom;
      float margin = activeTab == TAB_CROP ? padPx : 0f;
      float maxPanX = Math.max(0f, (scaledW - availW) * 0.5f + (scaledW > availW ? margin : 0f));
      float maxPanY = Math.max(0f, (scaledH - availH) * 0.5f + (scaledH > availH ? margin : 0f));
      return new float[] {
        Math.max(-maxPanX, Math.min(maxPanX, panX)),
        Math.max(-maxPanY, Math.min(maxPanY, panY))
      };
    }

    private void clampInspectPan() {
      float[] clamped = computeClampedPan(inspectZoom, inspectPanX, inspectPanY);
      inspectPanX = clamped[0];
      inspectPanY = clamped[1];
    }

    private float toScreenX(float x) {
      if (inspectZoom <= 1.005f) return x;
      float cx = getWidth() * 0.5f;
      return cx + (x - cx) * inspectZoom + inspectPanX;
    }

    private float toScreenY(float y) {
      if (inspectZoom <= 1.005f) return y;
      float cy = getHeight() * 0.5f;
      return cy + (y - cy) * inspectZoom + inspectPanY;
    }

    private float fromScreenX(float sx) {
      if (inspectZoom <= 1.005f) return sx;
      float cx = getWidth() * 0.5f;
      return cx + (sx - inspectPanX - cx) / inspectZoom;
    }

    private float fromScreenY(float sy) {
      if (inspectZoom <= 1.005f) return sy;
      float cy = getHeight() * 0.5f;
      return cy + (sy - inspectPanY - cy) / inspectZoom;
    }

    private void clearDetailTile() {
      detailGen++;
      main.removeCallbacks(detailDebounceTask);
      if (detailTile != null && !detailTile.isRecycled()) {
        detailTile.recycle();
      }
      detailTile = null;
      detailSrcRect.setEmpty();
      detailTileW = 0;
      detailTileH = 0;
    }

    void disposeDetailResources() {
      detailDisposed = true;
      clearDetailTile();
      try {
        detailExec.execute(
            () -> {
              if (editorRegionDecoder != null) {
                editorRegionDecoder.recycle();
                editorRegionDecoder = null;
              }
              if (editorJxlSession != null) {
                editorJxlSession.close();
                editorJxlSession = null;
              }
            });
      } catch (RejectedExecutionException ignored) {
      }
      detailExec.shutdown();
    }

    private void scheduleDetailTileLoad(boolean immediate) {
      if (detailDisposed || closed || forceClosed || preview == null || preview.isRecycled()) return;
      if (item.cameraRaw() || inspectZoom <= 1.08f) {
        if (inspectZoom <= 1.05f) clearDetailTile();
        return;
      }
      int tw = trueSourceWidth;
      int th = trueSourceHeight;
      int pw = preview.getWidth();
      int ph = preview.getHeight();
      if (tw <= 0 || th <= 0 || (long) tw * th <= Math.round((double) pw * ph * 1.25)) return;
      main.removeCallbacks(detailDebounceTask);
      detailPendingImmediate = immediate;
      if (immediate) {
        dispatchDetailTileLoad(true);
      } else {
        main.postDelayed(detailDebounceTask, 60L);
      }
    }

    private void dispatchDetailTileLoad(boolean immediate) {
      if (detailDisposed || closed || forceClosed || preview == null || preview.isRecycled()) return;
      int vw = getWidth();
      int vh = getHeight();
      if (vw <= 0 || vh <= 0 || displayRect.isEmpty()) return;
      int tw = trueSourceWidth;
      int th = trueSourceHeight;
      int pw = preview.getWidth();
      int ph = preview.getHeight();
      if (tw <= 0 || th <= 0 || pw <= 0 || ph <= 0) return;
      if (!drawMatrix.invert(invDrawMatrix)) return;

      // Map visible viewport into unzoomed canvas coords, then into preview bitmap coords.
      tmpVisibleRect.set(
          fromScreenX(0f), fromScreenY(0f), fromScreenX(vw), fromScreenY(vh));
      if (!tmpVisibleRect.intersect(displayRect)) return;
      invDrawMatrix.mapRect(tmpVisibleRect);

      float scaleX = (float) tw / pw;
      float scaleY = (float) th / ph;
      float visSrcL = Math.max(0f, tmpVisibleRect.left * scaleX);
      float visSrcT = Math.max(0f, tmpVisibleRect.top * scaleY);
      float visSrcR = Math.min(tw, tmpVisibleRect.right * scaleX);
      float visSrcB = Math.min(th, tmpVisibleRect.bottom * scaleY);
      float visSrcW = visSrcR - visSrcL;
      float visSrcH = visSrcB - visSrcT;
      if (visSrcW < 4f || visSrcH < 4f) return;

      float reqScreenScale = Math.max(vw / Math.max(1f, visSrcW), vh / Math.max(1f, visSrcH));
      float desiredScale = Math.min(1f, reqScreenScale);
      if (detailTile != null
          && !detailTile.isRecycled()
          && !detailSrcRect.isEmpty()
          && detailSrcRect.left <= visSrcL + 2f
          && detailSrcRect.top <= visSrcT + 2f
          && detailSrcRect.right >= visSrcR - 2f
          && detailSrcRect.bottom >= visSrcB - 2f) {
        float tileDensity = (float) detailTileW / Math.max(1, detailSrcRect.width());
        if (tileDensity >= desiredScale * 0.72f) {
          return;
        }
      }

      // Pad visible source rect by 30% so small pans stay crisp.
      float padX = visSrcW * 0.30f;
      float padY = visSrcH * 0.30f;
      int reqL = Math.max(0, (int) Math.floor(visSrcL - padX));
      int reqT = Math.max(0, (int) Math.floor(visSrcT - padY));
      int reqR = Math.min(tw, (int) Math.ceil(visSrcR + padX));
      int reqB = Math.min(th, (int) Math.ceil(visSrcB + padY));
      if (reqR <= reqL || reqB <= reqT) return;
      final Rect reqRect = new Rect(reqL, reqT, reqR, reqB);
      final int reqW = Math.max(1, Math.min(2048, Math.round(reqRect.width() * desiredScale)));
      final int reqH = Math.max(1, Math.min(2048, Math.round(reqRect.height() * desiredScale)));
      final int gen = ++detailGen;
      final Context appCtx = a.getApplicationContext();
      final Library.Item sourceItem = item;
      final int expectedW = tw;
      final int expectedH = th;

      try {
        detailExec.execute(
            () -> {
              if (detailDisposed || closed || gen != detailGen) return;
              Bitmap decoded = null;
              try {
                if (Images.shouldUseDetailStripCache(sourceItem, expectedW, expectedH)) {
                  float reqScale =
                      Math.min((float) reqW / reqRect.width(), (float) reqH / reqRect.height());
                  int sample =
                      Images.detailRegionSampleSize(
                          reqRect.width(), reqRect.height(), reqScale, 2048);
                  boolean waitForBuild =
                      !sourceItem.jxl()
                          && Images.shouldUsePngStripCache(
                              sourceItem.mime(), sourceItem.name(), expectedW, expectedH);
                  decoded =
                      a.images.decodeDetailStripRegion(
                          sourceItem,
                          reqRect,
                          sample,
                          expectedW,
                          expectedH,
                          waitForBuild,
                          () -> detailDisposed || closed || gen != detailGen);
                }
                if (decoded == null && sourceItem.jxl()) {
                  if (editorJxlFailed) return;
                  if (editorJxlSession == null) {
                    editorJxlSession = new Images.Session(appCtx, sourceItem, 256, 1);
                    editorJxlSession.warmDetail();
                  }
                  if (detailDisposed || closed || gen != detailGen) return;
                  decoded = editorJxlSession.detail(reqRect, reqW, reqH, 2048);
                } else if (decoded == null) {
                  if (editorRegionFailed) return;
                  if (editorRegionDecoder == null || editorRegionDecoder.isRecycled()) {
                    editorRegionOrientation = readExifOrientation(appCtx, sourceItem.uri());
                    editorRegionDecoder = openRegionDecoderForUri(appCtx, sourceItem.uri());
                    if (editorRegionDecoder == null) {
                      editorRegionFailed = true;
                      return;
                    }
                  }
                  if (detailDisposed || closed || gen != detailGen) return;
                  int decRawW = editorRegionDecoder.getWidth();
                  int decRawH = editorRegionDecoder.getHeight();
                  boolean orientSwapped =
                      editorRegionOrientation >= 5 && editorRegionOrientation <= 8;
                  int orientW = orientSwapped ? decRawH : decRawW;
                  int orientH = orientSwapped ? decRawW : decRawH;
                  if (orientW != expectedW || orientH != expectedH) {
                    editorRegionFailed = true;
                    return;
                  }
                  Rect rawArea =
                      Images.mapOrientedRectToRaw(
                          reqRect, decRawW, decRawH, editorRegionOrientation);
                  if (rawArea.isEmpty()) return;
                  float reqScale =
                      Math.min((float) reqW / reqRect.width(), (float) reqH / reqRect.height());
                  int sample =
                      Images.detailRegionSampleSize(
                          rawArea.width(), rawArea.height(), reqScale, 2048);
                  BitmapFactory.Options opts = new BitmapFactory.Options();
                  opts.inSampleSize = sample;
                  Bitmap raw = editorRegionDecoder.decodeRegion(rawArea, opts);
                  if (raw != null) {
                    decoded =
                        editorRegionOrientation > 1
                            ? Images.applyExifOrientation(raw, editorRegionOrientation)
                            : raw;
                    Images.stripGainmap(decoded);
                  }
                }
              } catch (Exception | OutOfMemoryError ignored) {
                if (decoded != null && !decoded.isRecycled()) decoded.recycle();
                decoded = null;
                if (sourceItem.jxl()) editorJxlFailed = true;
                else editorRegionFailed = true;
              }
              if (decoded == null) return;
              if (detailDisposed || closed || gen != detailGen) {
                decoded.recycle();
                return;
              }
              final Bitmap readyTile = decoded;
              main.post(
                  () -> {
                    if (detailDisposed || closed || forceClosed || gen != detailGen) {
                      readyTile.recycle();
                      return;
                    }
                    Bitmap old = detailTile;
                    detailTile = readyTile;
                    detailSrcRect.set(reqRect);
                    detailTileW = readyTile.getWidth();
                    detailTileH = readyTile.getHeight();
                    if (old != null && old != readyTile && !old.isRecycled()) {
                      old.recycle();
                    }
                    invalidate();
                  });
            });
      } catch (RejectedExecutionException ignored) {
      }
    }

    private void drawDetailTileIfAvailable(Canvas canvas, int previewW, int previewH) {
      if (detailTile == null
          || detailTile.isRecycled()
          || detailSrcRect.isEmpty()
          || trueSourceWidth <= 0
          || trueSourceHeight <= 0
          || previewW <= 0
          || previewH <= 0
          || inspectZoom <= 1.04f) {
        return;
      }
      float sx = (float) previewW / trueSourceWidth;
      float sy = (float) previewH / trueSourceHeight;
      detailMatrix.reset();
      detailMatrix.postScale(
          (detailSrcRect.width() * sx) / Math.max(1, detailTile.getWidth()),
          (detailSrcRect.height() * sy) / Math.max(1, detailTile.getHeight()));
      detailMatrix.postTranslate(detailSrcRect.left * sx, detailSrcRect.top * sy);
      detailMatrix.postConcat(drawMatrix);
      canvas.drawBitmap(detailTile, detailMatrix, imagePaint);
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
        int saveBefore = canvas.save();
        if (inspectZoom > 1.005f) {
          canvas.translate(inspectPanX, inspectPanY);
          canvas.scale(inspectZoom, inspectZoom, vw * 0.5f, vh * 0.5f);
        }
        canvas.drawBitmap(preview, drawMatrix, imagePaint);
        drawDetailTileIfAvailable(canvas, sw, sh);
        canvas.restoreToCount(saveBefore);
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
      lastFrameL = frameL;
      lastFrameT = frameT;
      lastFrameW = frameW;
      lastFrameH = frameH;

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

      float fx =
          (edit.flipHorizontal ? -1f : 1f) * (Math.abs(visualFlipX) < 0.002f ? 0.002f : visualFlipX);
      float fy =
          (edit.flipVertical ? -1f : 1f) * (Math.abs(visualFlipY) < 0.002f ? 0.002f : visualFlipY);
      float strScale =
          Math.abs(edit.straightenDegrees) > 0.01f
              ? PhotoEdit.straightenScale(orientedW, orientedH, edit.straightenDegrees)
              : 1f;

      drawMatrix.reset();
      drawMatrix.postTranslate(-sw * 0.5f, -sh * 0.5f);
      if (rot != 0) drawMatrix.postRotate(rot);
      drawMatrix.postScale(fx * strScale, fy * strScale);
      float postRot = edit.straightenDegrees + visualRotOffset;
      if (Math.abs(postRot) > 0.01f) {
        drawMatrix.postRotate(postRot);
      }
      drawMatrix.postTranslate(
          orientedW * 0.5f - frameL * orientedW, orientedH * 0.5f - frameT * orientedH);
      drawMatrix.postScale(scale, scale);
      drawMatrix.postTranslate(dLeft, dTop);

      float cl = dLeft + ((visCropL - frameL) / frameW) * drawW;
      float ct = dTop + ((visCropT - frameT) / frameH) * drawH;
      float cr = dLeft + ((visCropR - frameL) / frameW) * drawW;
      float cb = dTop + ((visCropB - frameT) / frameH) * drawH;
      cropScreen.set(cl, ct, cr, cb);

      displayScreenRect.set(
          toScreenX(displayRect.left),
          toScreenY(displayRect.top),
          toScreenX(displayRect.right),
          toScreenY(displayRect.bottom));
      cropOverlayRect.set(
          toScreenX(cl), toScreenY(ct), toScreenX(cr), toScreenY(cb));

      int save = canvas.save();
      if (inspectZoom > 1.005f) {
        canvas.translate(inspectPanX, inspectPanY);
        canvas.scale(inspectZoom, inspectZoom, vw * 0.5f, vh * 0.5f);
      }
      canvas.clipRect(displayRect);
      canvas.drawBitmap(preview, drawMatrix, imagePaint);
      drawDetailTileIfAvailable(canvas, sw, sh);
      drawVignetteIfNeeded(canvas, blend > 0.005f ? cropScreen : displayRect);

      float strokeOffX = dLeft - frameL * orientedScreenW;
      float strokeOffY = dTop - frameT * orientedScreenH;
      float widthRef = Math.min(orientedScreenW, orientedScreenH);
      float minStrokePx = 1f / Math.max(1f, inspectZoom);
      if (edit.hasMarkup()) {
        PhotoEdit.drawStrokesOnCanvas(
            canvas,
            edit.strokes,
            orientedScreenW,
            orientedScreenH,
            strokeOffX,
            strokeOffY,
            widthRef,
            minStrokePx);
      }
      if (drawingStroke && activeStrokeLen >= 2) {
        drawLiveStroke(canvas, strokeOffX, strokeOffY, widthRef, minStrokePx);
      }
      canvas.restoreToCount(save);

      if (blend > 0.005f) {
        drawCropOverlay(
            canvas,
            cropOverlayRect.left,
            cropOverlayRect.top,
            cropOverlayRect.right,
            cropOverlayRect.bottom,
            displayScreenRect,
            blend);
      }
    }

    private void drawLiveStroke(
        Canvas canvas, float offX, float offY, float widthRef, float minStrokePx) {
      liveStrokePaint.setColor(activeStrokeColor);
      liveStrokePaint.setStrokeWidth(
          Math.max(Math.max(0.001f, minStrokePx), activeStrokeWidthFrac * widthRef));
      float x0 = activeStrokePoints[0] * orientedScreenW + offX;
      float y0 = activeStrokePoints[1] * orientedScreenH + offY;
      if (activeStrokeLen == 2) {
        canvas.drawPoint(x0, y0, liveStrokePaint);
        return;
      }
      liveStrokePath.rewind();
      liveStrokePath.moveTo(x0, y0);
      float prevX = x0;
      float prevY = y0;
      for (int i = 2; i + 1 < activeStrokeLen; i += 2) {
        float x = activeStrokePoints[i] * orientedScreenW + offX;
        float y = activeStrokePoints[i + 1] * orientedScreenH + offY;
        liveStrokePath.quadTo(prevX, prevY, (prevX + x) * 0.5f, (prevY + y) * 0.5f);
        prevX = x;
        prevY = y;
      }
      liveStrokePath.lineTo(prevX, prevY);
      canvas.drawPath(liveStrokePath, liveStrokePaint);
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
        Canvas canvas,
        float cl,
        float ct,
        float cr,
        float cb,
        RectF boundsScreen,
        float alphaScale) {
      int aScrim = Math.round(0x9E * alphaScale);
      if (aScrim > 0) {
        scrimPaint.setAlpha(aScrim);
        float bL = Math.max(0f, boundsScreen.left);
        float bT = Math.max(0f, boundsScreen.top);
        float bR = Math.min(getWidth(), boundsScreen.right);
        float bB = Math.min(getHeight(), boundsScreen.bottom);
        float cL = Math.max(bL, Math.min(bR, cl));
        float cT = Math.max(bT, Math.min(bB, ct));
        float cR = Math.max(cL, Math.min(bR, cr));
        float cB = Math.max(cT, Math.min(bB, cb));
        canvas.drawRect(bL, bT, bR, cT, scrimPaint);
        canvas.drawRect(bL, cB, bR, bB, scrimPaint);
        canvas.drawRect(bL, cT, cL, cB, scrimPaint);
        canvas.drawRect(cR, cT, bR, cB, scrimPaint);
      }

      float w = cr - cl;
      float h = cb - ct;
      int thirdAlpha = Math.round(0xB8 * alphaScale * thirdsAlpha);
      if (thirdAlpha > 2) {
        gridPaint.setAlpha(thirdAlpha);
        for (int i = 1; i < 3; i++) {
          float frac = i / 3f;
          canvas.drawLine(cl + w * frac, ct, cl + w * frac, cb, gridPaint);
          canvas.drawLine(cl, ct + h * frac, cr, ct + h * frac, gridPaint);
        }
      }
      int fineAlpha = Math.round(0x5A * alphaScale * fineGridAlpha);
      if (fineAlpha > 2) {
        fineGridPaint.setAlpha(fineAlpha);
        for (int i = 1; i < 9; i++) {
          if (i % 3 == 0) continue;
          float frac = i / 9f;
          canvas.drawLine(cl + w * frac, ct, cl + w * frac, cb, fineGridPaint);
          canvas.drawLine(cl, ct + h * frac, cr, ct + h * frac, fineGridPaint);
        }
      }

      int shadowAlpha = Math.round(0x44 * alphaScale);
      borderShadowPaint.setAlpha(shadowAlpha);
      canvas.drawRect(cl, ct, cr, cb, borderShadowPaint);

      int strokeAlpha = Math.round(255f * alphaScale);
      borderPaint.setAlpha(strokeAlpha);
      canvas.drawRect(cl, ct, cr, cb, borderPaint);

      float len = Math.min(handleLen, Math.min(w, h) * 0.4f);
      float halfBarW = Math.min(midBarLen * 0.5f, w * 0.18f);
      float halfBarH = Math.min(midBarLen * 0.5f, h * 0.18f);
      float cx = (cl + cr) * 0.5f;
      float cy = (ct + cb) * 0.5f;

      handleShadowPaint.setAlpha(Math.round(0x52 * alphaScale));
      drawHandlesGeometry(canvas, cl, ct, cr, cb, cx, cy, len, halfBarW, halfBarH, handleShadowPaint);

      handlePaint.setAlpha(strokeAlpha);
      drawHandlesGeometry(canvas, cl, ct, cr, cb, cx, cy, len, halfBarW, halfBarH, handlePaint);
    }

    private void drawHandlesGeometry(
        Canvas canvas,
        float cl,
        float ct,
        float cr,
        float cb,
        float cx,
        float cy,
        float len,
        float halfBarW,
        float halfBarH,
        Paint paint) {
      canvas.drawLine(cl, ct, cl + len, ct, paint);
      canvas.drawLine(cl, ct, cl, ct + len, paint);
      canvas.drawLine(cr - len, ct, cr, ct, paint);
      canvas.drawLine(cr, ct, cr, ct + len, paint);
      canvas.drawLine(cl, cb - len, cl, cb, paint);
      canvas.drawLine(cl, cb, cl + len, cb, paint);
      canvas.drawLine(cr - len, cb, cr, cb, paint);
      canvas.drawLine(cr, cb - len, cr, cb, paint);
      if (halfBarW >= 4f) {
        canvas.drawLine(cx - halfBarW, ct, cx + halfBarW, ct, paint);
        canvas.drawLine(cx - halfBarW, cb, cx + halfBarW, cb, paint);
      }
      if (halfBarH >= 4f) {
        canvas.drawLine(cl, cy - halfBarH, cl, cy + halfBarH, paint);
        canvas.drawLine(cr, cy - halfBarH, cr, cy + halfBarH, paint);
      }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
      if (preview == null || preview.isRecycled() || saving) return false;

      // Universal pinch-to-zoom + two-finger pan across ALL 4 tabs!
      scaleDetector.onTouchEvent(event);
      int action = event.getActionMasked();
      long now = SystemClock.uptimeMillis();
      if (pinching || scaleDetector.isInProgress() || event.getPointerCount() >= 2) {
        if (action == MotionEvent.ACTION_POINTER_DOWN && activeTab == TAB_MARKUP && drawingStroke) {
          if (activeStrokeLen <= 12 || now - strokeDownMs < 160) {
            discardActiveStroke();
          } else {
            commitActiveStroke();
          }
        }
        return true;
      }

      if (activeTab == TAB_MARKUP) {
        if (displayRect.isEmpty()) return false;
        switch (action) {
          case MotionEvent.ACTION_DOWN -> {
            if (now - lastPinchEndMs < 120) return true;
            float x = event.getX(0);
            float y = event.getY(0);
            RectF hitRect = displayScreenRect.isEmpty() ? displayRect : displayScreenRect;
            if (!hitRect.contains(x, y)) return false;
            drawingStroke = true;
            strokeDownMs = now;
            lastStrokeScreenX = x;
            lastStrokeScreenY = y;
            activeStrokeColor = MARKUP_COLORS[markupColorIndex];
            activeStrokeWidthFrac =
                PhotoEdit.brushWidthFracForScreenSize(
                    brushDiameterPx(), orientedScreenW, orientedScreenH, inspectZoom);
            activeStrokeLen = 0;
            strokeStartSnapshot = captureState();
            appendStrokePoint(screenToOrientedX(x), screenToOrientedY(y));
            updateRefreshLock();
            invalidate();
            return true;
          }
          case MotionEvent.ACTION_MOVE -> {
            if (!drawingStroke) return false;
            float x = event.getX(0);
            float y = event.getY(0);
            if (activeStrokeLen >= 2 && distSq(x, y, lastStrokeScreenX, lastStrokeScreenY) < 4f) {
              return true;
            }
            lastStrokeScreenX = x;
            lastStrokeScreenY = y;
            appendStrokePoint(screenToOrientedX(x), screenToOrientedY(y));
            pulseRefreshLock();
            invalidate();
            return true;
          }
          case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            if (drawingStroke) {
              commitActiveStroke();
            }
            return true;
          }
          default -> {
            return drawingStroke;
          }
        }
      }

      if (activeTab != TAB_CROP) {
        boolean handled = inspectDetector.onTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
          if (draggingInspect) {
            draggingInspect = false;
            updateRefreshLock();
            if (inspectZoom > 1.08f) scheduleDetailTileLoad(true);
          }
        }
        return handled;
      }

      // TAB_CROP: double-tap zoom + screen-space crop handles + 1-finger pan when zoomed
      cropTapDetector.onTouchEvent(event);
      if (displayRect.isEmpty()) return false;
      switch (action) {
        case MotionEvent.ACTION_DOWN -> {
          if (now - lastPinchEndMs < 120) return true;
          float x = event.getX(0);
          float y = event.getY(0);
          cropTouchDownMs = now;
          cropTouchStartX = x;
          cropTouchStartY = y;
          cropMovedFar = false;
          lastTouchX = x;
          lastTouchY = y;
          activeHandle = hitHandle(x, y);
          boolean fullCrop =
              (edit.cropRight - edit.cropLeft) > 0.99f && (edit.cropBottom - edit.cropTop) > 0.99f;
          panGestureOnCrop =
              inspectZoom > 1.05f
                  && (activeHandle == HANDLE_NONE || (activeHandle == HANDLE_MOVE && fullCrop));
          if (panGestureOnCrop) {
            activeHandle = HANDLE_NONE;
            activePointerId = event.getPointerId(0);
            draggingInspect = true;
            inspectAnimating = false;
            updateRefreshLock();
            return true;
          }
          if (activeHandle != HANDLE_NONE) {
            activePointerId = event.getPointerId(0);
            draggingCrop = true;
            snapCropToEdit();
            cropStartSnapshot = captureState();
            setRuleOfThirds(true, false);
            ensureAnimDriver();
          } else {
            activePointerId = MotionEvent.INVALID_POINTER_ID;
          }
          return true;
        }
        case MotionEvent.ACTION_MOVE -> {
          if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false;
          int idx = event.findPointerIndex(activePointerId);
          if (idx < 0) return true;
          float x = event.getX(idx);
          float y = event.getY(idx);
          float rawDx = x - lastTouchX;
          float rawDy = y - lastTouchY;
          lastTouchX = x;
          lastTouchY = y;
          if (panGestureOnCrop) {
            inspectPanX += rawDx;
            inspectPanY += rawDy;
            clampInspectPan();
            inspectPanXTarget = inspectPanX;
            inspectPanYTarget = inspectPanY;
            pulseRefreshLock();
            invalidate();
            scheduleDetailTileLoad(false);
            return true;
          }
          if (activeHandle == HANDLE_NONE) return false;
          if (!cropMovedFar
              && distSq(x, y, cropTouchStartX, cropTouchStartY) > a.dp(6) * a.dp(6)) {
            cropMovedFar = true;
          }
          float spanW = Math.max(1f, (orientedScreenW > 1f ? orientedScreenW : displayRect.width()) * inspectZoom);
          float spanH = Math.max(1f, (orientedScreenH > 1f ? orientedScreenH : displayRect.height()) * inspectZoom);
          dragCrop(activeHandle, rawDx / spanW, rawDy / spanH);
          snapCropToEdit();
          pulseRefreshLock();
          onEditMutated();
          return true;
        }
        case MotionEvent.ACTION_POINTER_UP -> {
          if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false;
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
          if (panGestureOnCrop) {
            panGestureOnCrop = false;
            draggingInspect = false;
            activePointerId = MotionEvent.INVALID_POINTER_ID;
            updateRefreshLock();
            if (inspectZoom > 1.08f) scheduleDetailTileLoad(true);
            return true;
          }
          activeHandle = HANDLE_NONE;
          activePointerId = MotionEvent.INVALID_POINTER_ID;
          draggingCrop = false;
          cropMovedFar = false;
          setRuleOfThirds(false, true);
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

    private float screenToOrientedX(float x) {
      float unzoomed = fromScreenX(x);
      float t =
          Math.max(
              0f, Math.min(1f, (unzoomed - displayRect.left) / Math.max(1f, displayRect.width())));
      return lastFrameL + t * lastFrameW;
    }

    private float screenToOrientedY(float y) {
      float unzoomed = fromScreenY(y);
      float t =
          Math.max(
              0f, Math.min(1f, (unzoomed - displayRect.top) / Math.max(1f, displayRect.height())));
      return lastFrameT + t * lastFrameH;
    }

    private int hitHandle(float x, float y) {
      RectF hit = cropOverlayRect.isEmpty() ? cropScreen : cropOverlayRect;
      if (hit.isEmpty()) return HANDLE_NONE;
      float cl = hit.left;
      float ct = hit.top;
      float cr = hit.right;
      float cb = hit.bottom;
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
      int longest = Math.max(trueSourceWidth, trueSourceHeight);
      if (longest <= 0 && preview != null) {
        longest = Math.max(preview.getWidth(), preview.getHeight());
      }
      float minCrop = PhotoEdit.minCropSizeForLongestAxis(longest);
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
              minCrop);
      edit.cropLeft = next[0];
      edit.cropTop = next[1];
      edit.cropRight = next[2];
      edit.cropBottom = next[3];
    }
  }
}
