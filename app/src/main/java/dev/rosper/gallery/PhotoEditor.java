package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.core.graphics.Insets;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Simple non-destructive photo editor supporting crop, aspect presets, rotate, flip, adjust, and filters. */
final class PhotoEditor {
  private static final int TAB_CROP = 0;
  private static final int TAB_ADJUST = 1;
  private static final int TAB_FILTER = 2;

  private static final int HANDLE_NONE = 0;
  private static final int HANDLE_TL = 1;
  private static final int HANDLE_TR = 2;
  private static final int HANDLE_BL = 3;
  private static final int HANDLE_BR = 4;
  private static final int HANDLE_MOVE = 5;

  final FrameLayout view;
  private final MainActivity a;
  private final Library.Item item;
  private final Bitmap preview;
  private final Runnable onClose;
  private final Consumer<Uri> onSaved;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final PhotoEdit edit = new PhotoEdit();

  private final int surfaceColor, tileColor, inkColor, mutedColor, primaryColor, onPrimaryColor;
  private final LinearLayout toolbar, bottomDock, cropPanel, adjustPanel, filterPanel;
  private final MaterialButton resetButton, saveButton;
  private final TextView beforeBadge;
  private final EditorCanvas canvasView;
  private final TextView[] modeTabs = new TextView[3];
  private final List<TextView> aspectChips = new ArrayList<>();
  private final List<TextView> filterChips = new ArrayList<>();
  private final List<SeekBar> adjustBars = new ArrayList<>();
  private final List<TextView> adjustValues = new ArrayList<>();

  private int activeTab = TAB_CROP;
  private float lockedAspect = 0f; // 0 = Free, -1 = Original, >0 = explicit W/H aspect
  private boolean showingBefore, saving, closed;
  private android.app.Dialog discardDialog;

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
    Ui.pad(toolbar, 4, 4, 12, 4);
    toolbar.addView(
        Ui.icon(a, R.drawable.ic_back, "Close editor", inkColor, this::requestClose),
        a.dp(48),
        a.dp(48));
    TextView title = Ui.label(a, "Edit", 20, inkColor);
    title.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    Ui.pad(title, 4, 0, 0, 0);
    toolbar.addView(title, Ui.weight());

    resetButton = new MaterialButton(a, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
    resetButton.setText(R.string.editor_reset);
    resetButton.setStrokeColor(ColorStateList.valueOf(mutedColor));
    resetButton.setTextColor(inkColor);
    resetButton.setOnClickListener(
        v -> {
          edit.reset();
          lockedAspect = 0f;
          syncAllControls();
          a.haptic(resetButton, HapticFeedbackConstants.CLOCK_TICK);
        });
    var resetLp = new LinearLayout.LayoutParams(-2, -2);
    resetLp.setMarginEnd(a.dp(8));
    toolbar.addView(resetButton, resetLp);

    saveButton = Ui.button(a, a.getString(R.string.editor_save_copy), this::saveCopy);
    saveButton.setBackgroundTintList(ColorStateList.valueOf(primaryColor));
    saveButton.setTextColor(onPrimaryColor);
    toolbar.addView(saveButton, -2, -2);
    rootCol.addView(toolbar, -1, a.dp(56));

    FrameLayout previewWrap = new FrameLayout(a);
    canvasView = new EditorCanvas(a);
    previewWrap.addView(canvasView, -1, -1);

    beforeBadge = Ui.label(a, "Original", 12, 0xFFFFFFFF);
    beforeBadge.setBackground(Ui.shape(0xB8221C18, a.dp(12)));
    Ui.pad(beforeBadge, 10, 4, 10, 4);
    beforeBadge.setVisibility(View.GONE);
    beforeBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    var badgeLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    badgeLp.topMargin = a.dp(10);
    previewWrap.addView(beforeBadge, badgeLp);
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
    String[] tabTitles = {"Crop", "Adjust", "Filter"};
    for (int i = 0; i < 3; i++) {
      final int tabIndex = i;
      TextView tab = Ui.label(a, tabTitles[i], 14, inkColor);
      tab.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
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
  }

  void insets(Insets safeArea) {
    view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom);
  }

  private void animateIn() {
    int dur = a.settings.duration(220);
    if (dur <= 0) return;
    view.setAlpha(0f);
    view.setTranslationY(a.dp(24));
    view.animate()
        .alpha(1f)
        .translationY(0f)
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_DECELERATE)
        .start();
  }

  private void animateOut(Runnable done) {
    int dur = a.settings.duration(180);
    if (dur <= 0) {
      done.run();
      return;
    }
    view.animate()
        .alpha(0f)
        .translationY(a.dp(20))
        .setDuration(dur)
        .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
        .setListener(
            new AnimatorListenerAdapter() {
              @Override
              public void onAnimationEnd(Animator animation) {
                done.run();
              }
            })
        .start();
  }

  private LinearLayout buildCropPanel() {
    LinearLayout panel = Ui.column(a);
    Ui.pad(panel, 12, 4, 12, 4);

    LinearLayout actionRow = Ui.row(a);
    actionRow.setGravity(Gravity.CENTER_VERTICAL);
    TextView rotateChip = makeChip("Rotate 90°", false);
    rotateChip.setOnClickListener(
        v -> {
          edit.rotate90();
          if (lockedAspect > 0f) applyLockedAspect(lockedAspect);
          else if (lockedAspect < 0f) applyLockedAspect(originalOrientedAspect());
          onEditMutated();
          a.haptic(rotateChip, HapticFeedbackConstants.CLOCK_TICK);
        });
    actionRow.addView(rotateChip, chipLayoutParams());

    TextView flipChip = makeChip("Flip", false);
    flipChip.setOnClickListener(
        v -> {
          edit.toggleFlipHorizontal();
          onEditMutated();
          a.haptic(flipChip, HapticFeedbackConstants.CLOCK_TICK);
        });
    actionRow.addView(flipChip, chipLayoutParams());
    panel.addView(actionRow, -1, -2);

    HorizontalScrollView aspectScroll = new HorizontalScrollView(a);
    aspectScroll.setHorizontalScrollBarEnabled(false);
    LinearLayout aspectRow = Ui.row(a);
    Ui.pad(aspectRow, 0, 8, 0, 2);
    String[] labels = {"Free", "Original", "1:1", "4:3", "16:9"};
    float[] ratios = {0f, -1f, 1f, 4f / 3f, 16f / 9f};
    for (int i = 0; i < labels.length; i++) {
      final float ratio = ratios[i];
      TextView chip = makeChip(labels[i], i == 0);
      chip.setOnClickListener(
          v -> {
            lockedAspect = ratio;
            if (ratio == 0f) {
              syncAspectChips();
            } else {
              float target = ratio < 0f ? originalOrientedAspect() : ratio;
              applyLockedAspect(target);
              onEditMutated();
              syncAspectChips();
            }
            a.haptic(chip, HapticFeedbackConstants.CLOCK_TICK);
          });
      aspectChips.add(chip);
      aspectRow.addView(chip, chipLayoutParams());
    }
    aspectScroll.addView(aspectRow, -2, -2);
    panel.addView(aspectScroll, -1, -2);
    return panel;
  }

  private LinearLayout buildAdjustPanel() {
    LinearLayout panel = Ui.column(a);
    Ui.pad(panel, 16, 2, 16, 4);
    addSliderRow(panel, "Brightness", 0);
    addSliderRow(panel, "Contrast", 1);
    addSliderRow(panel, "Saturation", 2);
    addSliderRow(panel, "Warmth", 3);
    return panel;
  }

  private void addSliderRow(LinearLayout panel, String titleText, int index) {
    LinearLayout row = Ui.row(a);
    row.setGravity(Gravity.CENTER_VERTICAL);
    TextView label = Ui.label(a, titleText, 12, inkColor);
    label.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    label.setMinWidth(a.dp(74));
    row.addView(label, -2, -2);

    SeekBar bar = new SeekBar(a);
    bar.setMax(200);
    bar.setProgress(100);
    bar.setProgressTintList(ColorStateList.valueOf(primaryColor));
    bar.setThumbTintList(ColorStateList.valueOf(primaryColor));
    adjustBars.add(bar);
    var barLp = new LinearLayout.LayoutParams(0, -2, 1f);
    barLp.setMargins(a.dp(4), 0, a.dp(4), 0);
    row.addView(bar, barLp);

    TextView val = Ui.label(a, "0", 12, mutedColor);
    val.setGravity(Gravity.END);
    val.setMinWidth(a.dp(36));
    adjustValues.add(val);
    row.addView(val, -2, -2);

    label.setOnClickListener(
        v -> {
          bar.setProgress(100);
          a.haptic(label, HapticFeedbackConstants.CLOCK_TICK);
        });
    bar.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          @Override
          public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
            int delta = progress - 100;
            val.setText(String.valueOf(delta));
            float norm = delta / 100f;
            switch (index) {
              case 0 -> edit.brightness = norm;
              case 1 -> edit.contrast = norm;
              case 2 -> edit.saturation = norm;
              case 3 -> edit.warmth = norm;
            }
            if (fromUser) {
              canvasView.invalidateFilterOnly();
              updateToolbarButtons();
            }
          }

          @Override
          public void onStartTrackingTouch(SeekBar seekBar) {}

          @Override
          public void onStopTrackingTouch(SeekBar seekBar) {}
        });
    panel.addView(row, -1, a.dp(34));
  }

  private LinearLayout buildFilterPanel() {
    LinearLayout panel = Ui.column(a);
    Ui.pad(panel, 12, 8, 12, 8);
    HorizontalScrollView scroll = new HorizontalScrollView(a);
    scroll.setHorizontalScrollBarEnabled(false);
    LinearLayout row = Ui.row(a);
    for (PhotoEdit.Filter f : PhotoEdit.Filter.values()) {
      TextView chip = makeChip(f.label, f == PhotoEdit.Filter.ORIGINAL);
      chip.setOnClickListener(
          v -> {
            edit.filter = f;
            syncFilterChips();
            canvasView.invalidateFilterOnly();
            updateToolbarButtons();
            a.haptic(chip, HapticFeedbackConstants.CLOCK_TICK);
          });
      filterChips.add(chip);
      row.addView(chip, chipLayoutParams());
    }
    scroll.addView(row, -2, -2);
    panel.addView(scroll, -1, -2);
    return panel;
  }

  private TextView makeChip(String text, boolean selected) {
    TextView chip = Ui.label(a, text, 13, selected ? onPrimaryColor : inkColor);
    chip.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    chip.setGravity(Gravity.CENTER);
    Ui.pad(chip, 14, 8, 14, 8);
    chip.setMinHeight(a.dp(36));
    chip.setBackground(Ui.shape(selected ? primaryColor : tileColor, a.dp(18)));
    return chip;
  }

  private LinearLayout.LayoutParams chipLayoutParams() {
    var lp = new LinearLayout.LayoutParams(-2, -2);
    lp.setMarginEnd(a.dp(8));
    return lp;
  }

  private void styleChip(TextView chip, boolean selected) {
    chip.setTextColor(selected ? onPrimaryColor : inkColor);
    chip.setBackground(Ui.shape(selected ? primaryColor : tileColor, a.dp(18)));
  }

  private void selectTab(int tab) {
    activeTab = tab;
    cropPanel.setVisibility(tab == TAB_CROP ? View.VISIBLE : View.GONE);
    adjustPanel.setVisibility(tab == TAB_ADJUST ? View.VISIBLE : View.GONE);
    filterPanel.setVisibility(tab == TAB_FILTER ? View.VISIBLE : View.GONE);
    for (int i = 0; i < 3; i++) {
      boolean active = i == tab;
      modeTabs[i].setTextColor(active ? onPrimaryColor : inkColor);
      modeTabs[i].setBackground(Ui.shape(active ? primaryColor : tileColor, a.dp(20)));
    }
    canvasView.invalidate();
  }

  private float originalOrientedAspect() {
    if (preview == null || preview.getWidth() <= 0 || preview.getHeight() <= 0) return 1f;
    boolean swapped = edit.rotationDegrees % 180 != 0;
    float w = swapped ? preview.getHeight() : preview.getWidth();
    float h = swapped ? preview.getWidth() : preview.getHeight();
    return h > 0f ? w / h : 1f;
  }

  private void applyLockedAspect(float targetAspect) {
    float orientedAspect = originalOrientedAspect();
    float[] rect = PhotoEdit.fitAspectCrop(orientedAspect, targetAspect);
    edit.cropLeft = rect[0];
    edit.cropTop = rect[1];
    edit.cropRight = rect[2];
    edit.cropBottom = rect[3];
  }

  private void onEditMutated() {
    updateToolbarButtons();
    canvasView.invalidate();
  }

  private void updateToolbarButtons() {
    boolean dirty = edit.hasEdits();
    resetButton.setEnabled(dirty && !saving);
    resetButton.setAlpha(dirty && !saving ? 1f : 0.45f);
    saveButton.setEnabled(dirty && !saving);
    saveButton.setAlpha(dirty && !saving ? 1f : 0.45f);
  }

  private void syncAspectChips() {
    float[] ratios = {0f, -1f, 1f, 4f / 3f, 16f / 9f};
    for (int i = 0; i < aspectChips.size(); i++) {
      styleChip(aspectChips.get(i), Math.abs(lockedAspect - ratios[i]) < 0.01f);
    }
  }

  private void syncFilterChips() {
    PhotoEdit.Filter[] values = PhotoEdit.Filter.values();
    for (int i = 0; i < filterChips.size(); i++) {
      styleChip(filterChips.get(i), values[i] == edit.filter);
    }
  }

  private void syncAllControls() {
    int[] values = {
      Math.round(edit.brightness * 100f),
      Math.round(edit.contrast * 100f),
      Math.round(edit.saturation * 100f),
      Math.round(edit.warmth * 100f)
    };
    for (int i = 0; i < adjustBars.size(); i++) {
      adjustBars.get(i).setProgress(100 + values[i]);
      adjustValues.get(i).setText(String.valueOf(values[i]));
    }
    syncAspectChips();
    syncFilterChips();
    updateToolbarButtons();
    canvasView.invalidateFilterOnly();
  }

  private void saveCopy() {
    if (saving || closed || !edit.hasEdits() || a.ioExecutor.isShutdown()) return;
    saving = true;
    saveButton.setText(R.string.editor_saving);
    updateToolbarButtons();
    PhotoEdit snapshot = edit.copy();
    try {
      a.ioExecutor.execute(
          () -> {
            Bitmap full = null;
            Bitmap rendered = null;
            boolean ownsFull = false;
            ContentResolver resolver = a.getContentResolver();
            Uri pendingUri = null;
            try {
              full = decodeSourceForSave();
              if (full != null) {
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
                  resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
              if (pendingUri == null) throw new IOException("MediaStore insert returned null");
              try (OutputStream out = resolver.openOutputStream(pendingUri)) {
                if (out == null || !rendered.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                  throw new IOException("Failed to write edited JPEG");
                }
              }
              ContentValues ready = new ContentValues(1);
              ready.put(MediaStore.Images.Media.IS_PENDING, 0);
              resolver.update(pendingUri, ready, null, null);
              Uri finalUri = pendingUri;
              main.post(
                  () -> {
                    saving = false;
                    if (closed || a.isDestroyed()) return;
                    closed = true;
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
                    if (closed || a.isDestroyed()) return;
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

  private Bitmap decodeSourceForSave() {
    if (!item.jxl()) {
      try {
        return ImageDecoder.decodeBitmap(
            Images.source(a, item),
            (decoder, info, src) -> {
              decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
              int w = info.getSize().getWidth();
              int h = info.getSize().getHeight();
              int maxEdge = Math.max(w, h);
              if (maxEdge > 4096) {
                float scale = 4096f / maxEdge;
                decoder.setTargetSize(
                    Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)));
              }
            });
      } catch (IOException | IllegalArgumentException | OutOfMemoryError ignored) {
      }
    }
    if (item.cameraRaw()) {
      try {
        Bitmap raw = Images.rawPreview(a, item, 4096);
        if (raw != null) return raw;
      } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
      }
    }
    try (Images.Session session = new Images.Session(a, item, 4096, 1)) {
      return session.render(0);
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
            .setTitle("Discard edits?")
            .setMessage("Your changes haven’t been saved yet.")
            .setNegativeButton("Keep editing", null)
            .setPositiveButton(
                "Discard",
                (d, w) -> {
                  discardDialog = null;
                  closeNow();
                })
            .show();
  }

  void forceClose() {
    closed = true;
    if (discardDialog != null && discardDialog.isShowing()) discardDialog.dismiss();
    discardDialog = null;
    view.animate().cancel();
  }

  private void closeNow() {
    if (closed) return;
    closed = true;
    animateOut(onClose);
  }

  /** Interactive preview canvas with oriented bitmap rendering, live color filter, and crop handles. */
  @SuppressLint("ViewConstructor")
  private final class EditorCanvas extends View {
    private final Paint imagePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint scrimPaint = new Paint();
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix drawMatrix = new Matrix();
    private final RectF displayRect = new RectF();
    private final RectF cropScreen = new RectF();
    private final ColorMatrix colorMatrix = new ColorMatrix();
    private ColorMatrixColorFilter activeFilter;

    private final float cornerHitRadius, padPx, handleLen, handleStroke;
    private int activeHandle = HANDLE_NONE;
    private float lastTouchX, lastTouchY;

    EditorCanvas(MainActivity c) {
      super(c);
      scrimPaint.setColor(0x99000000);
      borderPaint.setColor(0xFFFFFFFF);
      borderPaint.setStyle(Paint.Style.STROKE);
      borderPaint.setStrokeWidth(c.dp(1.5f));
      gridPaint.setColor(0x66FFFFFF);
      gridPaint.setStyle(Paint.Style.STROKE);
      gridPaint.setStrokeWidth(Math.max(1f, c.dp(1)));
      handlePaint.setColor(0xFFFFFFFF);
      handlePaint.setStyle(Paint.Style.STROKE);
      handlePaint.setStrokeCap(Paint.Cap.ROUND);
      handleStroke = c.dp(3.5f);
      handlePaint.setStrokeWidth(handleStroke);
      handleLen = c.dp(18);
      cornerHitRadius = c.dp(28);
      padPx = c.dp(16);
      invalidateFilterOnly();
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

    private void computeDisplayRect(int vw, int vh, int orientedW, int orientedH) {
      float availW = Math.max(1f, vw - padPx * 2f);
      float availH = Math.max(1f, vh - padPx * 2f);
      float targetW = activeTab == TAB_CROP ? orientedW : Math.max(1f, (edit.cropRight - edit.cropLeft) * orientedW);
      float targetH = activeTab == TAB_CROP ? orientedH : Math.max(1f, (edit.cropBottom - edit.cropTop) * orientedH);
      float scale = Math.min(availW / targetW, availH / targetH);
      float drawW = targetW * scale;
      float drawH = targetH * scale;
      float left = (vw - drawW) * 0.5f;
      float top = (vh - drawH) * 0.5f;
      displayRect.set(left, top, left + drawW, top + drawH);
    }

    @Override
    protected void onDraw(Canvas canvas) {
      if (preview == null || preview.isRecycled()) return;
      int vw = getWidth(), vh = getHeight();
      if (vw <= 0 || vh <= 0) return;
      int sw = preview.getWidth(), sh = preview.getHeight();
      if (sw <= 0 || sh <= 0) return;

      boolean showOriginal = showingBefore && activeTab != TAB_CROP;
      int rot = showOriginal ? 0 : edit.rotationDegrees;
      boolean swapped = rot % 180 != 0;
      int orientedW = swapped ? sh : sw;
      int orientedH = swapped ? sw : sh;

      if (showOriginal) {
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
      computeDisplayRect(vw, vh, orientedW, orientedH);
      drawMatrix.reset();
      drawMatrix.postTranslate(-sw * 0.5f, -sh * 0.5f);
      if (rot != 0) drawMatrix.postRotate(rot);
      if (edit.flipHorizontal) drawMatrix.postScale(-1f, 1f);
      drawMatrix.postTranslate(orientedW * 0.5f, orientedH * 0.5f);

      if (activeTab == TAB_CROP) {
        float scale = displayRect.width() / orientedW;
        drawMatrix.postScale(scale, scale);
        drawMatrix.postTranslate(displayRect.left, displayRect.top);
        canvas.drawBitmap(preview, drawMatrix, imagePaint);
        drawCropOverlay(canvas);
      } else {
        float cl = edit.cropLeft * orientedW;
        float ct = edit.cropTop * orientedH;
        float scale = displayRect.width() / Math.max(1f, (edit.cropRight - edit.cropLeft) * orientedW);
        drawMatrix.postTranslate(-cl, -ct);
        drawMatrix.postScale(scale, scale);
        drawMatrix.postTranslate(displayRect.left, displayRect.top);
        int save = canvas.save();
        canvas.clipRect(displayRect);
        canvas.drawBitmap(preview, drawMatrix, imagePaint);
        canvas.restoreToCount(save);
      }
    }

    private void drawCropOverlay(Canvas canvas) {
      float cl = displayRect.left + edit.cropLeft * displayRect.width();
      float ct = displayRect.top + edit.cropTop * displayRect.height();
      float cr = displayRect.left + edit.cropRight * displayRect.width();
      float cb = displayRect.top + edit.cropBottom * displayRect.height();
      cropScreen.set(cl, ct, cr, cb);

      canvas.drawRect(displayRect.left, displayRect.top, displayRect.right, ct, scrimPaint);
      canvas.drawRect(displayRect.left, cb, displayRect.right, displayRect.bottom, scrimPaint);
      canvas.drawRect(displayRect.left, ct, cl, cb, scrimPaint);
      canvas.drawRect(cr, ct, displayRect.right, cb, scrimPaint);

      float thirdW = (cr - cl) / 3f;
      float thirdH = (cb - ct) / 3f;
      canvas.drawLine(cl + thirdW, ct, cl + thirdW, cb, gridPaint);
      canvas.drawLine(cl + 2f * thirdW, ct, cl + 2f * thirdW, cb, gridPaint);
      canvas.drawLine(cl, ct + thirdH, cr, ct + thirdH, gridPaint);
      canvas.drawLine(cl, ct + 2f * thirdH, cr, ct + 2f * thirdH, gridPaint);

      canvas.drawRect(cropScreen, borderPaint);

      float len = Math.min(handleLen, Math.min(cr - cl, cb - ct) * 0.4f);
      // Top-left
      canvas.drawLine(cl, ct, cl + len, ct, handlePaint);
      canvas.drawLine(cl, ct, cl, ct + len, handlePaint);
      // Top-right
      canvas.drawLine(cr - len, ct, cr, ct, handlePaint);
      canvas.drawLine(cr, ct, cr, ct + len, handlePaint);
      // Bottom-left
      canvas.drawLine(cl, cb - len, cl, cb, handlePaint);
      canvas.drawLine(cl, cb, cl + len, cb, handlePaint);
      // Bottom-right
      canvas.drawLine(cr - len, cb, cr, cb, handlePaint);
      canvas.drawLine(cr, cb - len, cr, cb, handlePaint);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
      if (preview == null || preview.isRecycled()) return false;
      if (activeTab != TAB_CROP) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
          showingBefore = true;
          beforeBadge.setVisibility(View.VISIBLE);
          invalidateFilterOnly();
          return true;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
          showingBefore = false;
          beforeBadge.setVisibility(View.GONE);
          invalidateFilterOnly();
          return true;
        }
        return true;
      }

      if (displayRect.isEmpty()) return false;
      float x = event.getX(), y = event.getY();
      switch (event.getActionMasked()) {
        case MotionEvent.ACTION_DOWN -> {
          activeHandle = hitHandle(x, y);
          lastTouchX = x;
          lastTouchY = y;
          return activeHandle != HANDLE_NONE;
        }
        case MotionEvent.ACTION_MOVE -> {
          if (activeHandle == HANDLE_NONE) return false;
          float dx = (x - lastTouchX) / displayRect.width();
          float dy = (y - lastTouchY) / displayRect.height();
          lastTouchX = x;
          lastTouchY = y;
          dragCrop(activeHandle, dx, dy);
          onEditMutated();
          return true;
        }
        case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          activeHandle = HANDLE_NONE;
          return true;
        }
        default -> {
          return false;
        }
      }
    }

    private int hitHandle(float x, float y) {
      float cl = displayRect.left + edit.cropLeft * displayRect.width();
      float ct = displayRect.top + edit.cropTop * displayRect.height();
      float cr = displayRect.left + edit.cropRight * displayRect.width();
      float cb = displayRect.top + edit.cropBottom * displayRect.height();
      if (distSq(x, y, cl, ct) <= cornerHitRadius * cornerHitRadius) return HANDLE_TL;
      if (distSq(x, y, cr, ct) <= cornerHitRadius * cornerHitRadius) return HANDLE_TR;
      if (distSq(x, y, cl, cb) <= cornerHitRadius * cornerHitRadius) return HANDLE_BL;
      if (distSq(x, y, cr, cb) <= cornerHitRadius * cornerHitRadius) return HANDLE_BR;
      if (x >= cl && x <= cr && y >= ct && y <= cb) return HANDLE_MOVE;
      return HANDLE_NONE;
    }

    private float distSq(float x1, float y1, float x2, float y2) {
      float dx = x1 - x2, dy = y1 - y2;
      return dx * dx + dy * dy;
    }

    private void dragCrop(int handle, float dx, float dy) {
      if (handle == HANDLE_MOVE) {
        float w = edit.cropRight - edit.cropLeft;
        float h = edit.cropBottom - edit.cropTop;
        float nextLeft = Math.max(0f, Math.min(1f - w, edit.cropLeft + dx));
        float nextTop = Math.max(0f, Math.min(1f - h, edit.cropTop + dy));
        edit.cropLeft = nextLeft;
        edit.cropTop = nextTop;
        edit.cropRight = nextLeft + w;
        edit.cropBottom = nextTop + h;
        return;
      }

      float l = edit.cropLeft, t = edit.cropTop, r = edit.cropRight, b = edit.cropBottom;
      switch (handle) {
        case HANDLE_TL -> {
          l += dx;
          t += dy;
        }
        case HANDLE_TR -> {
          r += dx;
          t += dy;
        }
        case HANDLE_BL -> {
          l += dx;
          b += dy;
        }
        case HANDLE_BR -> {
          r += dx;
          b += dy;
        }
      }

      if (lockedAspect != 0f) {
        float target = lockedAspect < 0f ? originalOrientedAspect() : lockedAspect;
        float normRatio = target / Math.max(0.01f, originalOrientedAspect());
        float anchorX = (handle == HANDLE_TL || handle == HANDLE_BL) ? r : l;
        float anchorY = (handle == HANDLE_TL || handle == HANDLE_TR) ? b : t;
        float availW = (handle == HANDLE_TL || handle == HANDLE_BL) ? anchorX : 1f - anchorX;
        float availH = (handle == HANDLE_TL || handle == HANDLE_TR) ? anchorY : 1f - anchorY;
        float rawSpanW =
            (handle == HANDLE_TL || handle == HANDLE_BL) ? (anchorX - l) : (r - anchorX);
        float spanW = Math.max(PhotoEdit.MIN_CROP_SIZE, Math.min(availW, rawSpanW));
        float spanH = spanW / normRatio;
        if (spanH > availH) {
          spanH = availH;
          spanW = spanH * normRatio;
        }
        if (spanH < PhotoEdit.MIN_CROP_SIZE) {
          spanH = Math.min(availH, PhotoEdit.MIN_CROP_SIZE);
          spanW = Math.min(availW, spanH * normRatio);
        }
        if (handle == HANDLE_TL) {
          l = anchorX - spanW;
          t = anchorY - spanH;
        } else if (handle == HANDLE_TR) {
          r = anchorX + spanW;
          t = anchorY - spanH;
        } else if (handle == HANDLE_BL) {
          l = anchorX - spanW;
          b = anchorY + spanH;
        } else {
          r = anchorX + spanW;
          b = anchorY + spanH;
        }
      }

      float[] clamped = PhotoEdit.clampCropRect(l, t, r, b, PhotoEdit.MIN_CROP_SIZE);
      edit.cropLeft = clamped[0];
      edit.cropTop = clamped[1];
      edit.cropRight = clamped[2];
      edit.cropBottom = clamped[3];
    }
  }
}
