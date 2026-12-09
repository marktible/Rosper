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

  private static volatile float activeTargetHz;

  private DisplayRefresh() {}

  /**
   * Selects the highest-refresh-rate mode matching {@code current}'s physical resolution, returning
   * {@code null} when the display only offers 60 Hz or inputs are invalid.
   */
  static ModeCandidate pickPreferredMode(ModeCandidate current, List<ModeCandidate> supported) {
    return pickSeamlessPreferredMode(current, supported, null);
  }

  /**
   * Selects the highest refresh rate reachable without crossing seamless mode-group boundaries,
   * returning {@code 0f} when only 60 Hz or invalid rates are available.
   */
  static float pickSeamlessPeakRefreshRate(float currentHz, float[] alternativeRates) {
    float peak = Float.isFinite(currentHz) && currentHz > 60.5f ? currentHz : 0f;
    if (alternativeRates != null) {
      for (float rate : alternativeRates) {
        if (Float.isFinite(rate) && rate > 60.5f && rate > peak) {
          peak = rate;
        }
      }
    }
    return peak;
  }

  /**
   * Selects the highest-refresh-rate mode at {@code current}'s physical resolution within the
   * active seamless switch group when {@code currentAlternativeRates} is populated.
   */
  static ModeCandidate pickSeamlessPreferredMode(
      ModeCandidate current, List<ModeCandidate> supported, float[] currentAlternativeRates) {
    if (current == null || supported == null || supported.isEmpty()) return null;
    boolean hasSeamlessGroup =
        currentAlternativeRates != null && currentAlternativeRates.length > 0;
    ModeCandidate best = null;
    for (ModeCandidate candidate : supported) {
      if (candidate == null
          || candidate.width() != current.width()
          || candidate.height() != current.height()) {
        continue;
      }
      if (hasSeamlessGroup && !matchesSeamlessGroup(candidate, current, currentAlternativeRates)) {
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

  private static boolean matchesSeamlessGroup(
      ModeCandidate candidate, ModeCandidate current, float[] alternativeRates) {
    float rate = candidate.refreshRate();
    if (!Float.isFinite(rate) || rate <= 0f) return false;
    if (Math.abs(rate - current.refreshRate()) <= 0.5f) return true;
    for (float alt : alternativeRates) {
      if (Float.isFinite(alt) && alt > 0f && Math.abs(rate - alt) <= 0.5f) {
        return true;
      }
    }
    return false;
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
    float[] altRates = Build.VERSION.SDK_INT >= 31 ? current.getAlternativeRefreshRates() : null;
    ModeCandidate best =
        pickSeamlessPreferredMode(
            new ModeCandidate(
                current.getModeId(),
                current.getPhysicalWidth(),
                current.getPhysicalHeight(),
                current.getRefreshRate()),
            supported,
            altRates);
    float seamlessPeak = pickSeamlessPeakRefreshRate(current.getRefreshRate(), altRates);
    activeTargetHz =
        best != null ? Math.max(best.refreshRate(), seamlessPeak) : seamlessPeak;
    if (best == null) return;
    WindowManager.LayoutParams lp = window.getAttributes();
    if (lp.preferredDisplayModeId != best.id()
        || Float.compare(lp.preferredRefreshRate, best.refreshRate()) != 0) {
      lp.preferredDisplayModeId = best.id();
      lp.preferredRefreshRate = best.refreshRate();
      window.setAttributes(lp);
    }
  }

  private static float targetRefreshRate(View view) {
    float cached = activeTargetHz;
    if (cached > 60.5f) return cached;
    if (view == null) return 0f;
    Display display = view.getDisplay();
    if (display == null) return 0f;
    Display.Mode mode = display.getMode();
    if (mode == null) return 0f;
    float[] altRates = Build.VERSION.SDK_INT >= 31 ? mode.getAlternativeRefreshRates() : null;
    return pickSeamlessPeakRefreshRate(mode.getRefreshRate(), altRates);
  }

  static void requestHighFrameRate(View view) {
    if (Build.VERSION.SDK_INT >= 35 && view != null) {
      float targetHz = targetRefreshRate(view);
      view.setRequestedFrameRate(
          targetHz > 60.5f ? targetHz : View.REQUESTED_FRAME_RATE_CATEGORY_HIGH);
    }
  }
}
