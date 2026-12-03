package dev.rosper.gallery;

import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.widget.NestedScrollView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import java.util.*;
import java.util.function.IntConsumer;

final class GallerySettings {
  private final MainActivity a;
  private final SharedPreferences prefs;
  private volatile int sizeChoice, zoomChoice;
  private volatile boolean pinnedScrollbar, motionEnabled, trashLaunchReminder;
  private View trashCleanupRow;
  private TextView trashCleanupValue,
      trashSummaryValue,
      trashScheduleValue,
      trashScheduleSubtitle,
      trashSilentValue;
  private AlertDialog scheduleDialog;
  private final SharedPreferences.OnSharedPreferenceChangeListener listener =
      (sharedPreferences, key) -> syncCache();
  private static final String[] SIZES = {"Small", "Standard", "Large"};
  private static final int[] PHOTO_DP = {88, 116, 160}, ALBUM_DP = {140, 180, 240};
  private static final String[] ZOOM_LABELS = {"2×", "2.5×", "4×"};
  private static final float[] ZOOMS = {2f, 2.5f, 4f};
  private static final String[] TRASH_LABELS = {"Never", "1 day", "7 days", "14 days", "30 days"};
  private static final int[] TRASH_DAYS = {0, 1, 7, 14, 30};
  private static final int[] NIGHT_MODES = {
    AppCompatDelegate.MODE_NIGHT_NO,
    AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
    AppCompatDelegate.MODE_NIGHT_YES
  };

  GallerySettings(MainActivity a) {
    this.a = a;
    prefs = a.getSharedPreferences("appearance", 0);
    syncCache();
    prefs.registerOnSharedPreferenceChangeListener(listener);
  }

  void close() {
    prefs.unregisterOnSharedPreferenceChangeListener(listener);
    if (scheduleDialog != null) {
      scheduleDialog.dismiss();
      scheduleDialog = null;
    }
  }

  private void syncCache() {
    sizeChoice = choice("size");
    zoomChoice = choice("zoom");
    pinnedScrollbar = prefs.getBoolean("pinnedScrollbar", false);
    motionEnabled = prefs.getBoolean("motion", true);
    trashLaunchReminder = prefs.getBoolean("trashLaunchReminder", true);
  }

  private int choice(String key) {
    return choice(key, 3, 1);
  }

  private int choice(String key, int count, int fallback) {
    return Math.max(0, Math.min(count - 1, prefs.getInt(key, fallback)));
  }

  int columns(int widthDp, boolean albums) {
    int size = sizeChoice;
    int preferred = albums ? ALBUM_DP[size] : PHOTO_DP[size];
    int minimum = (albums ? 3 : 4) - size;
    return Math.max(minimum, widthDp / preferred);
  }

  boolean pinnedScrollbar() {
    return pinnedScrollbar;
  }

  int duration(int millis) {
    return motionEnabled && android.animation.ValueAnimator.areAnimatorsEnabled() ? millis : 0;
  }

  float zoom() {
    return ZOOMS[zoomChoice];
  }

  int nightMode() {
    return NIGHT_MODES[choice("theme")];
  }

  int trashDays() {
    return TRASH_DAYS[choice("trashAutoDelete", TRASH_DAYS.length, 0)];
  }

  boolean trashLaunchReminder() {
    return trashLaunchReminder;
  }

  void showTrashScheduleDialog() {
    if (scheduleDialog != null) scheduleDialog.dismiss();
    scheduleDialog =
        new MaterialAlertDialogBuilder(a)
            .setTitle("Auto-delete after")
            .setSingleChoiceItems(
                TRASH_LABELS,
                choice("trashAutoDelete", TRASH_LABELS.length, 0),
                (dialog, index) -> {
                  prefs.edit().putInt("trashAutoDelete", index).apply();
                  syncCache();
                  if (trashScheduleValue != null) trashScheduleValue.setText(TRASH_LABELS[index]);
                  dialog.dismiss();
                  a.trashSettingsChanged();
                })
            .setOnDismissListener(d -> scheduleDialog = null)
            .show();
  }

  List<Destination> tabs() {
    var order = new LinkedHashSet<Destination>();
    for (String name : prefs.getString("tabOrder", "").split(",")) {
      for (var tab : Destination.HOME) if (tab.name().equals(name)) order.add(tab);
    }
    order.addAll(Destination.HOME);
    return new ArrayList<>(order);
  }

  boolean shown(Destination tab) {
    return !tab.optional || prefs.getBoolean("show" + tab.name(), true);
  }

  View create() {
    // A NestedScrollView is a nested scrolling child, so scrolling here collapses the
    // AppBarLayout instead of leaving the last rows clipped below the screen.
    var scroll = new NestedScrollView(a);
    var list = Ui.column(a);
    Ui.pad(list, 16, 0, 16, 24);
    scroll.addView(list, new FrameLayout.LayoutParams(-1, -2));
    LinearLayout appearance = section(list, "Appearance");
    choiceRow(
        appearance,
        "Theme",
        "theme",
        new String[] {"Light", "System default", "Dark"},
        index -> a.getDelegate().setLocalNightMode(NIGHT_MODES[index]));
    LinearLayout gallery = section(list, "Gallery");
    choiceRow(gallery, "Thumbnail size", "size", SIZES, index -> a.refreshLibrary());
    switchRow(gallery, "Keep scrollbar visible", "pinnedScrollbar", false);
    LinearLayout viewer = section(list, "Motion and gestures");
    choiceRow(viewer, "Double-tap zoom", "zoom", ZOOM_LABELS, index -> {});
    switchRow(viewer, "Animate transitions", "motion", true);
    if (android.os.Build.VERSION.SDK_INT >= 30) {
      LinearLayout trash = section(list, "Trash");
      trashCleanupValue = actionRow(trash, "Clean up expired", "", a::cleanupExpiredTrashDirect);
      trashCleanupRow = (View) trashCleanupValue.getParent();
      trashCleanupRow.setVisibility(View.GONE);
      trashSummaryValue = actionRow(trash, "View Trash", a.trashSummaryText(), a::openTrash);
      addTrashScheduleRow(trash);
      if (android.os.Build.VERSION.SDK_INT >= 31) {
        trashSilentValue =
            actionRow(
                trash,
                "Silent auto-delete & trash",
                a.canManageMediaSilently()
                    ? "Enabled (no prompts)"
                    : "Tap to allow Media management",
                a::requestManageMediaAccess);
      }
      switchRow(trash, "Remind on launch", "trashLaunchReminder", true);
      note(
          trash,
          android.os.Build.VERSION.SDK_INT >= 31
              ? "Allow Media management so Rosper can auto-delete expired items, move to Trash,"
                  + " and restore without system prompts. Android also empties system Trash"
                  + " automatically after 30 days."
              : "When Trash is open, Rosper asks before permanently deleting items older than"
                  + " this. Android may also empty its system Trash automatically after 30 days.");
      refreshTrashSummary();
    }
    LinearLayout home = section(list, "Home tabs");
    tabRows(home);
    return scroll;
  }

  private void tabRows(LinearLayout group) {
    group.removeAllViews();
    var order = tabs();
    for (int i = 0; i < order.size(); i++) {
      int position = i;
      Destination tab = order.get(i);
      var row = Ui.row(a);
      Ui.pad(row, 16, 0, 4, 0);
      row.setMinimumHeight(a.dp(56));
      if (tab.optional) {
        var toggle = new MaterialSwitch(a);
        toggle.setText(tab.title);
        toggle.setTextColor(a.color(R.color.ink));
        toggle.setTextSize(16);
        toggle.setMinimumHeight(a.dp(48));
        toggle.setChecked(shown(tab));
        toggle.setOnCheckedChangeListener(
            (button, checked) -> {
              prefs.edit().putBoolean("show" + tab.name(), checked).apply();
              a.updateHomeTabs();
            });
        row.addView(toggle, Ui.weight());
      } else {
        row.addView(Ui.label(a, tab.title, 16, a.color(R.color.ink)), Ui.weight());
      }
      for (int step : new int[] {-1, 1}) {
        int target = position + step;
        var move =
            Ui.icon(
                a,
                R.drawable.ic_back,
                "Move " + tab.title + (step < 0 ? " up" : " down"),
                a.color(R.color.ink),
                () -> {
                  Collections.swap(order, position, target);
                  var names = new ArrayList<String>();
                  for (var t : order) names.add(t.name());
                  prefs.edit().putString("tabOrder", String.join(",", names)).apply();
                  tabRows(group);
                  group.getChildAt(target).findViewWithTag(step).requestFocus();
                  a.updateHomeTabs();
                });
        move.setTag(step);
        move.setRotation(step < 0 ? 90 : -90);
        boolean enabled = target >= 0 && target < order.size();
        move.setEnabled(enabled);
        move.setAlpha(enabled ? 1f : .28f);
        row.addView(move, a.dp(48), a.dp(48));
      }
      group.addView(row, -1, -2);
    }
  }

  private LinearLayout section(LinearLayout list, String name) {
    var label = Ui.label(a, name, 14, a.color(R.color.primary));
    label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    Ui.pad(label, 6, 20, 0, 8);
    list.addView(label);
    var group = Ui.column(a);
    group.setBackground(Ui.shape(a.color(R.color.tile), a.dp(16)));
    group.setClipToOutline(true);
    list.addView(group, -1, -2);
    return group;
  }

  private void addTrashScheduleRow(LinearLayout group) {
    var row = Ui.row(a);
    Ui.pad(row, 16, 12, 16, 12);
    row.setMinimumHeight(a.dp(58));
    var labels = Ui.column(a);
    labels.setOnClickListener(v -> showTrashScheduleDialog());
    labels.setFocusable(false);
    labels.addView(Ui.label(a, "Auto-delete after", 16, a.color(R.color.ink)));
    trashScheduleSubtitle = Ui.label(a, "", 12, a.color(R.color.muted));
    Ui.pad(trashScheduleSubtitle, 0, 3, 8, 0);
    trashScheduleSubtitle.setVisibility(View.GONE);
    labels.addView(trashScheduleSubtitle);
    row.addView(labels, Ui.weight());
    int initial = choice("trashAutoDelete", TRASH_LABELS.length, 0);
    trashScheduleValue = Ui.label(a, TRASH_LABELS[initial], 14, a.color(R.color.primary));
    row.addView(trashScheduleValue);
    var attr = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, attr, true);
    row.setBackgroundResource(attr.resourceId);
    row.setFocusable(true);
    row.setOnClickListener(v -> showTrashScheduleDialog());
    group.addView(row, -1, -2);
  }

  void refreshTrashSummary() {
    TrashRetention.Summary summary = a.trashSummary();
    if (trashSummaryValue != null) trashSummaryValue.setText(a.trashSummaryText());
    if (trashCleanupRow != null && trashCleanupValue != null) {
      if (summary.expiredStacks() > 0) {
        int n = summary.expiredStacks();
        String size = Formatter.formatShortFileSize(a, summary.expiredBytes());
        trashCleanupValue.setText(n + (n == 1 ? " item · " : " items · ") + size);
        trashCleanupRow.setVisibility(View.VISIBLE);
      } else {
        trashCleanupRow.setVisibility(View.GONE);
      }
    }
    if (trashScheduleValue != null) {
      trashScheduleValue.setText(TRASH_LABELS[choice("trashAutoDelete", TRASH_LABELS.length, 0)]);
    }
    if (trashScheduleSubtitle != null) {
      String subtitle = a.trashScheduleSubtitle(summary);
      if (subtitle.isEmpty()) {
        trashScheduleSubtitle.setVisibility(View.GONE);
      } else {
        trashScheduleSubtitle.setText(subtitle);
        trashScheduleSubtitle.setVisibility(View.VISIBLE);
      }
    }
    if (trashSilentValue != null) {
      trashSilentValue.setText(
          a.canManageMediaSilently() ? "Enabled (no prompts)" : "Tap to allow Media management");
    }
  }

  private TextView actionRow(LinearLayout group, String name, String initialValue, Runnable click) {
    var row = Ui.row(a);
    Ui.pad(row, 16, 12, 16, 12);
    row.setMinimumHeight(a.dp(58));
    row.addView(Ui.label(a, name, 16, a.color(R.color.ink)), Ui.weight());
    var value = Ui.label(a, initialValue, 14, a.color(R.color.primary));
    row.addView(value);
    var attr = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, attr, true);
    row.setBackgroundResource(attr.resourceId);
    row.setFocusable(true);
    row.setOnClickListener(v -> click.run());
    group.addView(row, -1, -2);
    return value;
  }

  private void choiceRow(
      LinearLayout group, String name, String key, String[] labels, IntConsumer changed) {
    choiceRow(group, name, key, labels, 1, changed);
  }

  private void choiceRow(
      LinearLayout group,
      String name,
      String key,
      String[] labels,
      int fallback,
      IntConsumer changed) {
    var row = Ui.row(a);
    Ui.pad(row, 16, 12, 16, 12);
    row.setMinimumHeight(a.dp(58));
    row.addView(Ui.label(a, name, 16, a.color(R.color.ink)), Ui.weight());
    int initial = choice(key, labels.length, fallback);
    var value = Ui.label(a, labels[initial], 14, a.color(R.color.primary));
    row.addView(value);
    var attr = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, attr, true);
    row.setBackgroundResource(attr.resourceId);
    row.setFocusable(true);
    row.setOnClickListener(
        v ->
            new MaterialAlertDialogBuilder(a)
                .setTitle(name)
                .setSingleChoiceItems(
                    labels,
                    choice(key, labels.length, fallback),
                    (dialog, index) -> {
                      prefs.edit().putInt(key, index).apply();
                      syncCache();
                      value.setText(labels[index]);
                      dialog.dismiss();
                      changed.accept(index);
                    })
                .show());
    group.addView(row, -1, -2);
  }

  private void note(LinearLayout group, String text) {
    var label = Ui.label(a, text, 13, a.color(R.color.muted));
    Ui.pad(label, 16, 2, 16, 16);
    group.addView(label, -1, -2);
  }

  private void switchRow(LinearLayout group, String name, String key, boolean initial) {
    var control = new MaterialSwitch(a);
    control.setText(name);
    control.setGravity(Gravity.CENTER_VERTICAL);
    control.setTextSize(16);
    control.setTextColor(a.color(R.color.ink));
    control.setMinHeight(a.dp(58));
    Ui.pad(control, 16, 8, 16, 8);
    control.setChecked(prefs.getBoolean(key, initial));
    control.setOnCheckedChangeListener(
        (button, checked) -> {
          prefs.edit().putBoolean(key, checked).apply();
          syncCache();
        });
    group.addView(control, -1, -2);
  }
}
