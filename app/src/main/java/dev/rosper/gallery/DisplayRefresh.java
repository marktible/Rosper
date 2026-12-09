package dev.rosper.gallery;

import android.app.Activity;
import android.os.Build;
import android.view.Display;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import java.util.ArrayList;
import java.util.List;

/** High-refresh-rate and Android 15 adaptive-refresh-rate hints for smooth LTPO motion. */
final class DisplayRefresh {
  record ModeCandidate(int id, int width, int height, float refreshRate) {}

  private DisplayRefresh() {}

  /**
   * Selects the highest-refresh-rate mode matching {@code current}'s physical resolution, returning
   * {@code null} when the display only offers 60 Hz or inputs are invalid.
   */
  static ModeCandidate pickPreferredMode(ModeCandidate current, List<ModeCandidate> supported) {
    if (current == null || supported == null || supported.isEmpty()) return null;
    ModeCandidate best = null;
    for (ModeCandidate candidate : supported) {
      if (candidate == null
          || candidate.width() != current.width()
          || candidate.height() != current.height()) {
        continue;
      }
      if (best == null || candidate.refreshRate() > best.refreshRate()) {
        best = candidate;
      }
    }
    if (best == null || best.refreshRate() <= 60.5f) return null;
    if (current.refreshRate() >= best.refreshRate() - 0.5f) return current;
    return best;
  }

  static int displayId(Activity activity) {
    Display display = getDisplayCompat(activity);
    return display != null ? display.getDisplayId() : Display.INVALID_DISPLAY;
  }

  @SuppressWarnings("deprecation")
  private static Display getDisplayCompat(Activity activity) {
    if (activity == null) return null;
    if (Build.VERSION.SDK_INT >= 30) {
      Display d = activity.getDisplay();
      if (d != null) return d;
    }
    WindowManager wm = activity.getWindowManager();
    return wm != null ? wm.getDefaultDisplay() : null;
  }

  static void applyWindow(Activity activity) {
    if (activity == null) return;
    Window window = activity.getWindow();
    if (window == null) return;
    if (Build.VERSION.SDK_INT >= 35) {
      window.setFrameRateBoostOnTouchEnabled(true);
      window.setFrameRatePowerSavingsBalanced(false);
    }
    Display display = getDisplayCompat(activity);
    if (display == null) return;
    Display.Mode current = display.getMode();
    Display.Mode[] rawModes = display.getSupportedModes();
    if (current == null || rawModes == null || rawModes.length == 0) return;
    ArrayList<ModeCandidate> supported = new ArrayList<>(rawModes.length);
    for (Display.Mode m : rawModes) {
      supported.add(
          new ModeCandidate(
              m.getModeId(), m.getPhysicalWidth(), m.getPhysicalHeight(), m.getRefreshRate()));
    }
    ModeCandidate best =
        pickPreferredMode(
            new ModeCandidate(
                current.getModeId(),
                current.getPhysicalWidth(),
                current.getPhysicalHeight(),
                current.getRefreshRate()),
            supported);
    if (best == null) return;
    WindowManager.LayoutParams lp = window.getAttributes();
    if (lp.preferredDisplayModeId != best.id()
        || Float.compare(lp.preferredRefreshRate, best.refreshRate()) != 0) {
      lp.preferredDisplayModeId = best.id();
      lp.preferredRefreshRate = best.refreshRate();
      window.setAttributes(lp);
    }
  }

  static void requestHighFrameRate(View view) {
    if (Build.VERSION.SDK_INT >= 35 && view != null) {
      view.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_HIGH);
    }
  }

  static void setContentVelocity(View view, float velocityPxPerSec) {
    if (Build.VERSION.SDK_INT >= 35 && view != null) {
      view.setFrameContentVelocity(velocityPxPerSec);
    }
  }
}
