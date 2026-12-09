package dev.rosper.gallery;

import android.app.Activity;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.AttachedSurfaceControl;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.OverScroller;
import java.util.ArrayList;
import java.util.List;

/** High-refresh-rate and SurfaceFlinger frame-rate voting helpers for smooth LTPO motion. */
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
    requestHighFrameRate(window.getDecorView());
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

  /**
   * Holds a lightweight 1x1 transparent {@link SurfaceControl} reparented to the activity window on
   * API 33+ that votes for exact peak seamless refresh rate ({@code
   * FRAME_RATE_COMPATIBILITY_FIXED_SOURCE}) in SurfaceFlinger only while transitions/gestures are
   * active, then clears the vote after a short grace period so LTPO panels can idle normally.
   *
   * <p>Ping-ponging two 1x1 transparent {@link HardwareBuffer}s on each animated frame via {@link
   * AttachedSurfaceControl#applyTransactionOnDraw} keeps SurfaceFlinger's {@code LayerHistory}
   * treating the vote layer as continuously active without extra Binder IPC.
   */
  static final class MotionLock {
    private static final long RELEASE_GRACE_MS = 180L;
    private static final float FLING_HINT_VELOCITY_DP = 12_000f;
    private static final int FLING_HINT_MIN_PX = 16_000;
    private static final int FLING_HINT_MAX_PX = 48_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable clearVote = this::clearNow;
    private SurfaceControl control;
    private HardwareBuffer bufferA;
    private HardwareBuffer bufferB;
    private boolean useBufferB;
    private AttachedSurfaceControl attachedParent;
    private OverScroller flingHint;
    private int activeCount;
    private boolean voting;

    void acquire(View anchor) {
      if (anchor == null) return;
      activeCount++;
      main.removeCallbacks(clearVote);
      if (Build.VERSION.SDK_INT >= 33) applyVote(anchor, false);
    }

    /**
     * Signals an active high-velocity post-touch animation via {@link OverScroller#fling} so OEM
     * VSync governors (e.g. OriginOS post-touch fling throttling) keep full peak refresh rate after
     * {@code ACTION_UP} instead of stepping down to 60/72/90 Hz.
     */
    void startFling(View anchor) {
      if (anchor == null || activeCount <= 0) return;
      main.removeCallbacks(clearVote);
      if (flingHint == null) {
        flingHint = new OverScroller(anchor.getContext());
      }
      float density = anchor.getResources().getDisplayMetrics().density;
      int velocity =
          Math.max(
              FLING_HINT_MIN_PX,
              Math.min(FLING_HINT_MAX_PX, Math.round(FLING_HINT_VELOCITY_DP * density)));
      flingHint.abortAnimation();
      flingHint.fling(
          0,
          0,
          0,
          velocity,
          Integer.MIN_VALUE,
          Integer.MAX_VALUE,
          Integer.MIN_VALUE,
          Integer.MAX_VALUE);
      flingHint.computeScrollOffset();
      if (Build.VERSION.SDK_INT >= 33) applyVote(anchor, false);
    }

    void pulse(View anchor) {
      if (anchor == null || activeCount <= 0) return;
      main.removeCallbacks(clearVote);
      if (flingHint != null && !flingHint.isFinished()) {
        flingHint.computeScrollOffset();
      }
      if (Build.VERSION.SDK_INT >= 33) applyVote(anchor, true);
    }

    void release() {
      if (activeCount > 0) activeCount--;
      if (activeCount == 0) {
        abortFlingHint();
        if (Build.VERSION.SDK_INT >= 33 && voting) {
          main.removeCallbacks(clearVote);
          main.postDelayed(clearVote, RELEASE_GRACE_MS);
        }
      }
    }

    void clearImmediately() {
      main.removeCallbacks(clearVote);
      activeCount = 0;
      abortFlingHint();
      clearNow();
    }

    private void abortFlingHint() {
      if (flingHint != null && !flingHint.isFinished()) {
        flingHint.abortAnimation();
      }
    }

    void destroy() {
      clearImmediately();
      flingHint = null;
      if (Build.VERSION.SDK_INT >= 33) {
        if (control != null) {
          try {
            if (control.isValid()) {
              try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
                tx.reparent(control, null).apply();
              }
            }
            control.release();
          } catch (RuntimeException ignored) {
          }
          control = null;
        }
        attachedParent = null;
        bufferA = closeBuffer(bufferA);
        bufferB = closeBuffer(bufferB);
      }
    }

    @androidx.annotation.RequiresApi(33)
    private static HardwareBuffer closeBuffer(HardwareBuffer hb) {
      if (hb != null) {
        try {
          if (!hb.isClosed()) hb.close();
        } catch (RuntimeException ignored) {
        }
      }
      return null;
    }

    @androidx.annotation.RequiresApi(33)
    private static HardwareBuffer createTransparentPixel() {
      return HardwareBuffer.create(
          1,
          1,
          HardwareBuffer.RGBA_8888,
          1,
          HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_COMPOSER_OVERLAY);
    }

    @androidx.annotation.RequiresApi(33)
    private void applyVote(View anchor, boolean onDraw) {
      float targetHz = targetRefreshRate(anchor);
      if (targetHz <= 60.5f) return;
      AttachedSurfaceControl parent = anchor.getRootSurfaceControl();
      if (parent == null) return;
      try {
        if (control == null || !control.isValid()) {
          control =
              new SurfaceControl.Builder()
                  .setName("rosper-motion-hz")
                  .setOpaque(false)
                  .setHidden(true)
                  .build();
          attachedParent = null;
        }
        if (bufferA == null || bufferA.isClosed()) {
          bufferA = createTransparentPixel();
        }
        if (bufferB == null || bufferB.isClosed()) {
          bufferB = createTransparentPixel();
        }
        HardwareBuffer nextBuffer = useBufferB ? bufferB : bufferA;
        useBufferB = !useBufferB;
        if (attachedParent != parent) {
          SurfaceControl.Transaction reparent = parent.buildReparentTransaction(control);
          if (reparent == null) return;
          try (SurfaceControl.Transaction tx = reparent) {
            tx.setBuffer(control, nextBuffer)
                .setVisibility(control, true)
                .setFrameRate(
                    control,
                    targetHz,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
                .apply();
          }
          attachedParent = parent;
        } else {
          try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
            tx.setBuffer(control, nextBuffer)
                .setVisibility(control, true)
                .setFrameRate(
                    control,
                    targetHz,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
            if (!onDraw || !parent.applyTransactionOnDraw(tx)) {
              tx.apply();
            }
          }
        }
        voting = true;
      } catch (RuntimeException ignored) {
      }
    }

    private void clearNow() {
      if (Build.VERSION.SDK_INT < 33 || !voting) return;
      voting = false;
      if (control == null || !control.isValid()) return;
      try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
        if (Build.VERSION.SDK_INT >= 34) {
          tx.clearFrameRate(control);
        } else {
          tx.setFrameRate(
              control,
              0f,
              Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
              Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
        }
        tx.setVisibility(control, false).apply();
      } catch (RuntimeException ignored) {
      }
    }
  }
}
