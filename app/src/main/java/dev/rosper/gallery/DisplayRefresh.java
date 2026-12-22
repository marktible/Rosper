package dev.rosper.gallery;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.res.Resources;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.AttachedSurfaceControl;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.OverScroller;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/** High-refresh-rate and SurfaceFlinger frame-rate voting helpers for smooth LTPO motion. */
final class DisplayRefresh {
  record ModeCandidate(int id, int width, int height, float refreshRate) {}

  static final float HIGH_FPS_VIDEO_THRESHOLD = 60.5f;

  private static volatile float activeTargetHz;
  private static final Set<View> highRateViews = Collections.newSetFromMap(new WeakHashMap<>());
  private static final View.OnAttachStateChangeListener attachRefreshListener =
      new View.OnAttachStateChangeListener() {
        @Override
        public void onViewAttachedToWindow(View v) {
          if (Build.VERSION.SDK_INT >= 35) {
            applyViewFrameRate(v, targetRefreshRate(v));
          }
        }

        @Override
        public void onViewDetachedFromWindow(View v) {}
      };

  private DisplayRefresh() {}

  /**
   * Selects the highest-refresh-rate mode matching {@code current}'s physical resolution, returning
   * {@code null} when the display only offers 60 Hz or inputs are invalid.
   */
  static ModeCandidate pickPreferredMode(ModeCandidate current, List<ModeCandidate> supported) {
    return pickSeamlessPreferredMode(current, supported, null);
  }

  static boolean isOemMotionWorkaroundDevice(String manufacturer, String brand) {
    return "vivo".equalsIgnoreCase(manufacturer)
        || "iqoo".equalsIgnoreCase(manufacturer)
        || "vivo".equalsIgnoreCase(brand)
        || "iqoo".equalsIgnoreCase(brand);
  }

  static boolean needsOemMotionWorkaround() {
    return isOemMotionWorkaroundDevice(Build.MANUFACTURER, Build.BRAND);
  }

  /**
   * Selects the highest refresh rate reachable without crossing seamless mode-group boundaries,
   * returning {@code 0f} when only 60 Hz or invalid rates are available.
   */
  static float pickSeamlessPeakRefreshRate(float currentHz, float[] alternativeRates) {
    return pickSeamlessPeakRefreshRate(currentHz, alternativeRates, 0f);
  }

  /**
   * Selects the highest refresh rate reachable without crossing seamless mode-group boundaries
   * while honoring an optional system {@code peak_refresh_rate} cap.
   */
  static float pickSeamlessPeakRefreshRate(
      float currentHz, float[] alternativeRates, float maxRefreshRateHz) {
    if (Float.isFinite(maxRefreshRateHz) && maxRefreshRateHz > 0f && maxRefreshRateHz <= 60.5f) {
      return 0f;
    }
    boolean hasCap = Float.isFinite(maxRefreshRateHz) && maxRefreshRateHz > 60.5f;
    float peak =
        Float.isFinite(currentHz)
                && currentHz > 60.5f
                && (!hasCap || currentHz <= maxRefreshRateHz + 0.5f)
            ? currentHz
            : 0f;
    if (alternativeRates != null) {
      for (float rate : alternativeRates) {
        if (Float.isFinite(rate)
            && rate > 60.5f
            && (!hasCap || rate <= maxRefreshRateHz + 0.5f)
            && rate > peak) {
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
    return pickSeamlessPreferredMode(current, supported, currentAlternativeRates, 0f);
  }

  /**
   * Selects the highest-refresh-rate mode at {@code current}'s physical resolution within the
   * active seamless switch group while honoring an optional system {@code peak_refresh_rate} cap.
   */
  static ModeCandidate pickSeamlessPreferredMode(
      ModeCandidate current,
      List<ModeCandidate> supported,
      float[] currentAlternativeRates,
      float maxRefreshRateHz) {
    if (current == null || supported == null || supported.isEmpty()) return null;
    if (Float.isFinite(maxRefreshRateHz) && maxRefreshRateHz > 0f && maxRefreshRateHz <= 60.5f) {
      return null;
    }
    boolean hasCap = Float.isFinite(maxRefreshRateHz) && maxRefreshRateHz > 60.5f;
    boolean hasSeamlessGroup =
        currentAlternativeRates != null && currentAlternativeRates.length > 0;
    ModeCandidate best = null;
    for (ModeCandidate candidate : supported) {
      if (candidate == null
          || candidate.width() != current.width()
          || candidate.height() != current.height()) {
        continue;
      }
      if (hasCap && candidate.refreshRate() > maxRefreshRateHz + 0.5f) {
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
    if (current.refreshRate() >= best.refreshRate() - 0.5f
        && (!hasCap || current.refreshRate() <= maxRefreshRateHz + 0.5f)) {
      return current;
    }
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

  /**
   * Resolves the {@link View#setRequestedFrameRate(float)} argument on API 35+. Returns the
   * explicit numeric peak refresh rate when above 60 Hz, or {@link
   * View#REQUESTED_FRAME_RATE_CATEGORY_DEFAULT} otherwise. Never falls back to {@code
   * CATEGORY_HIGH}, which OEMs such as OriginOS 7 cap at 90 Hz.
   */
  @android.annotation.SuppressLint("InlinedApi")
  static float resolveRequestedFrameRate(float targetHz) {
    return Float.isFinite(targetHz) && targetHz > 60.5f
        ? targetHz
        : View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT;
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

  private record DisplayTarget(ModeCandidate currentMode, ModeCandidate bestMode, float targetHz) {}

  private static float readSystemPeakRefreshRate(Activity activity) {
    if (activity == null) return 0f;
    try {
      float peak =
          Settings.System.getFloat(activity.getContentResolver(), "peak_refresh_rate", 0f);
      return Float.isFinite(peak) && peak > 0f && peak < 1000f ? peak : 0f;
    } catch (RuntimeException ignored) {
      return 0f;
    }
  }

  private static DisplayTarget resolveDisplayTarget(Activity activity) {
    Display display = getDisplayCompat(activity);
    if (display == null) return null;
    Display.Mode current = display.getMode();
    Display.Mode[] rawModes = display.getSupportedModes();
    if (current == null || rawModes == null || rawModes.length == 0) return null;
    ArrayList<ModeCandidate> supported = new ArrayList<>(rawModes.length);
    for (Display.Mode m : rawModes) {
      supported.add(
          new ModeCandidate(
              m.getModeId(), m.getPhysicalWidth(), m.getPhysicalHeight(), m.getRefreshRate()));
    }
    float[] altRates = Build.VERSION.SDK_INT >= 31 ? current.getAlternativeRefreshRates() : null;
    float peakCapHz = readSystemPeakRefreshRate(activity);
    ModeCandidate currentCandidate =
        new ModeCandidate(
            current.getModeId(),
            current.getPhysicalWidth(),
            current.getPhysicalHeight(),
            current.getRefreshRate());
    ModeCandidate best =
        pickSeamlessPreferredMode(currentCandidate, supported, altRates, peakCapHz);
    float seamlessPeak =
        pickSeamlessPeakRefreshRate(current.getRefreshRate(), altRates, peakCapHz);
    float targetHz = best != null ? Math.max(best.refreshRate(), seamlessPeak) : seamlessPeak;
    return new DisplayTarget(currentCandidate, best, targetHz);
  }

  /**
   * Populates {@code activeTargetHz} from the activity's display without installing a decor view,
   * so views constructed before {@link Activity#setContentView} receive the exact numeric refresh
   * rate immediately.
   */
  static void syncTargetRate(Activity activity) {
    DisplayTarget target = resolveDisplayTarget(activity);
    if (target == null) return;
    updateActiveTargetHz(target.targetHz());
  }

  private static void updateActiveTargetHz(float nextTargetHz) {
    float normalized = Float.isFinite(nextTargetHz) && nextTargetHz > 60.5f ? nextTargetHz : 0f;
    boolean changed = Float.compare(activeTargetHz, normalized) != 0;
    activeTargetHz = normalized;
    if (changed && Build.VERSION.SDK_INT >= 35) {
      refreshRegisteredViews(normalized);
    }
  }

  static void applyWindow(Activity activity) {
    if (activity == null) return;
    applyWindow(activity.getWindow(), activity);
  }

  /** Applies high-refresh-rate window hints and seamless preferred mode to any activity/dialog window. */
  static void applyWindow(Window window, Activity host) {
    if (window == null || host == null) return;
    if (Build.VERSION.SDK_INT >= 35) {
      window.setFrameRateBoostOnTouchEnabled(true);
      window.setFrameRatePowerSavingsBalanced(false);
    }
    DisplayTarget target = resolveDisplayTarget(host);
    if (target == null) return;
    if (window == host.getWindow()) {
      updateActiveTargetHz(target.targetHz());
    }
    ModeCandidate best = target.bestMode();
    WindowManager.LayoutParams lp = window.getAttributes();
    boolean needsModeRequest =
        best != null && (target.currentMode() == null || best.id() != target.currentMode().id());
    if (needsModeRequest) {
      if (lp.preferredDisplayModeId != best.id()
          || Float.compare(lp.preferredRefreshRate, best.refreshRate()) != 0) {
        lp.preferredDisplayModeId = best.id();
        lp.preferredRefreshRate = best.refreshRate();
        window.setAttributes(lp);
      }
    } else if (lp.preferredDisplayModeId != 0 || lp.preferredRefreshRate != 0f) {
      lp.preferredDisplayModeId = 0;
      lp.preferredRefreshRate = 0f;
      window.setAttributes(lp);
    }
    View decor = window.peekDecorView();
    if (decor != null) {
      requestHighFrameRate(decor);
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
    if (Build.VERSION.SDK_INT < 35 || view == null) return;
    boolean added;
    synchronized (highRateViews) {
      added = highRateViews.add(view);
    }
    if (added) {
      view.addOnAttachStateChangeListener(attachRefreshListener);
    }
    applyViewFrameRate(view, targetRefreshRate(view));
  }

  @androidx.annotation.RequiresApi(35)
  private static void refreshRegisteredViews(float targetHz) {
    List<View> snapshot;
    synchronized (highRateViews) {
      if (highRateViews.isEmpty()) return;
      snapshot = new ArrayList<>(highRateViews);
    }
    for (View v : snapshot) {
      if (v != null) applyViewFrameRate(v, targetHz);
    }
  }

  @androidx.annotation.RequiresApi(35)
  private static void applyViewFrameRate(View view, float targetHz) {
    float requested = resolveRequestedFrameRate(targetHz);
    float current = view.getRequestedFrameRate();
    if (Float.isNaN(requested)) {
      if (!Float.isNaN(current)) {
        view.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT);
      }
    } else if (Float.compare(current, requested) != 0) {
      view.setRequestedFrameRate(requested);
    }
  }

  /**
   * Resolves a video's playback frame rate from container/decoder format first, falling back to
   * average frame count / duration and finally capture frame rate for VFR screenrecordings whose
   * container format omits {@code frameRate}.
   */
  static float resolveVideoFrameRate(
      float formatFrameRate, long frameCount, long durationMs, float captureFrameRate) {
    if (Float.isFinite(formatFrameRate) && formatFrameRate > 0f) {
      return formatFrameRate;
    }
    if (frameCount > 0L && durationMs > 0L) {
      float avg = frameCount * 1000f / durationMs;
      if (Float.isFinite(avg) && avg > 0f) {
        return avg;
      }
    }
    if (Float.isFinite(captureFrameRate) && captureFrameRate > 0f) {
      return captureFrameRate;
    }
    return 0f;
  }

  static float currentPeakRefreshRate(View anchor) {
    return targetRefreshRate(anchor);
  }

  /**
   * Returns true when active video playback should keep the display locked at its seamless peak
   * refresh rate: either while the frame rate is unknown/VFR during probing, when playback exceeds
   * 60.5 fps, or when {@code displayPeakHz} is a near-exact integer multiple of the effective video
   * fps (e.g. 24/30/60 fps on 120 Hz, eliminating 3:2 pulldown judder and mode-switch stutter).
   */
  static boolean shouldKeepPeakRateForVideo(
      float displayPeakHz, float nativeFps, float playbackSpeed) {
    if (!Float.isFinite(displayPeakHz) || displayPeakHz <= 60.5f) return false;
    if (!Float.isFinite(nativeFps) || nativeFps <= 0f) return true;
    float speed = Float.isFinite(playbackSpeed) && playbackSpeed > 0f ? playbackSpeed : 1f;
    float effectiveFps = nativeFps * speed;
    if (effectiveFps > HIGH_FPS_VIDEO_THRESHOLD) return true;
    float ratio = displayPeakHz / effectiveFps;
    float nearest = Math.round(ratio);
    return nearest >= 1f && Math.abs(ratio - nearest) / nearest <= 0.025f;
  }

  /**
   * Returns true when active video playback produces frames faster than 60 Hz (accounting for
   * playback speed) so the display should lock to its seamless peak refresh rate instead of
   * letting OEM idle/video policies step down to 60 Hz.
   */
  static boolean isHighFpsVideoPlayback(boolean playing, float nativeFps, float playbackSpeed) {
    if (!playing || !Float.isFinite(nativeFps) || nativeFps <= 0f) return false;
    float speed = Float.isFinite(playbackSpeed) && playbackSpeed > 0f ? playbackSpeed : 1f;
    return nativeFps * speed > HIGH_FPS_VIDEO_THRESHOLD;
  }

  /**
   * Temporarily promotes a video {@link SurfaceView}'s {@link SurfaceControl} and {@link Surface}
   * vote to the display's seamless peak refresh rate during high-fps (>60.5 fps) playback or
   * interactive gestures/closes, and restores/clears the vote when returning to <=60 fps or idle.
   */
  static void setVideoSurfaceFrameRate(
      View surfaceView, View anchor, boolean boost, float nativeFps) {
    if (Build.VERSION.SDK_INT < 33 || !(surfaceView instanceof SurfaceView sv)) return;
    SurfaceControl sc = sv.getSurfaceControl();
    Surface surface = sv.getHolder() != null ? sv.getHolder().getSurface() : null;
    boolean validSurface = surface != null && surface.isValid();
    if (boost) {
      float targetHz = targetRefreshRate(anchor != null ? anchor : sv);
      if (targetHz <= 60.5f) return;
      if (validSurface) {
        try {
          surface.setFrameRate(
              targetHz,
              Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
              Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
        } catch (RuntimeException ignored) {
        }
      }
      if (sc != null && sc.isValid()) {
        try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
          tx.setFrameRate(
                  sc,
                  targetHz,
                  Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                  Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
              .apply();
        } catch (RuntimeException ignored) {
        }
      }
      return;
    }
    if (Float.isFinite(nativeFps) && nativeFps > 0f) {
      if (validSurface) {
        try {
          surface.setFrameRate(
              nativeFps,
              Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
              Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
        } catch (RuntimeException ignored) {
        }
      }
      if (sc != null && sc.isValid()) {
        try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
          tx.setFrameRate(
                  sc,
                  nativeFps,
                  Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                  Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
              .apply();
        } catch (RuntimeException ignored) {
        }
      }
    } else {
      if (validSurface) {
        try {
          surface.setFrameRate(
              0f,
              Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
              Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
        } catch (RuntimeException ignored) {
        }
      }
      if (sc != null && sc.isValid()) {
        try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
          if (Build.VERSION.SDK_INT >= 34) {
            tx.clearFrameRate(sc).apply();
          } else {
            tx.setFrameRate(
                    sc,
                    0f,
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
                .apply();
          }
        } catch (RuntimeException ignored) {
        }
      }
    }
  }

  static int computeFlingHintVelocityPx(float density) {
    float safeDensity = Float.isFinite(density) && density > 0f ? density : 1f;
    return Math.max(
        MotionLock.FLING_HINT_MIN_PX,
        Math.min(
            MotionLock.FLING_HINT_MAX_PX,
            Math.round(MotionLock.FLING_HINT_VELOCITY_DP * safeDensity)));
  }

  static boolean shouldKeepWarmFling(boolean finished, boolean running, float currVelocity) {
    return !finished
        && running
        && Float.isFinite(currVelocity)
        && currVelocity >= MotionLock.FLING_HINT_REFRESH_MIN_PX;
  }

  /**
   * Holds a lightweight 1x1 {@link SurfaceControl} reparented to the activity window on API 33+
   * that votes for exact peak seamless refresh rate ({@code FRAME_RATE_COMPATIBILITY_FIXED_SOURCE})
   * in SurfaceFlinger only while transitions/gestures are active, then clears the vote after a
   * short grace period so LTPO panels can idle normally.
   *
   * <p>Triple-buffering 1x1 {@link HardwareBuffer}s at {@code alpha = 1/512} (visible to
   * SurfaceFlinger's {@code Layer::isVisible()}, quantized to 0 in 8-bit HWC) and coalescing
   * updates to one {@link AttachedSurfaceControl#applyTransactionOnDraw} per frame keeps
   * SurfaceFlinger's {@code LayerHistory} continuously active without extra Binder IPC or buffer
   * latch races.
   */
  static final class MotionLock {
    private static final long RELEASE_GRACE_MS = 180L;
    private static final long PULSE_COALESCE_NANOS = 2_000_000L;
    private static final long VOTE_HEARTBEAT_NANOS = 100_000_000L;
    private static final long KEEPALIVE_DURATION_MS = 2200L;
    private static final long KEEPALIVE_RENEW_MS = 1800L;
    static final float FLING_HINT_VELOCITY_DP = 12_000f;
    static final int FLING_HINT_MIN_PX = 16_000;
    static final int FLING_HINT_MAX_PX = 48_000;
    static final float FLING_HINT_REFRESH_MIN_PX = 12_000f;
    private static final int BUFFER_COUNT = 6;
    static final float MOTION_LAYER_ALPHA = 1f / 512f;

    private final boolean useOemWorkarounds;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable clearVote = this::clearNow;
    private final Runnable renewKeepalive = this::renewKeepaliveAnimator;
    private final Set<Object> holders = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Object> flingHolders = Collections.newSetFromMap(new IdentityHashMap<>());
    private View keepaliveView;
    private ObjectAnimator keepaliveAnimator;
    private boolean keepaliveFlip;
    private SurfaceControl control;
    private final HardwareBuffer[] buffers = new HardwareBuffer[BUFFER_COUNT];
    private int bufferIndex;
    private AttachedSurfaceControl attachedParent;
    private OverScroller flingHint;
    private boolean voting;
    private long lastPulseNanos;
    private long lastVoteNanos;

    MotionLock() {
      this(needsOemMotionWorkaround());
    }

    MotionLock(boolean useOemWorkarounds) {
      this.useOemWorkarounds = useOemWorkarounds;
    }

    void attachKeepalive(View view) {
      if (!useOemWorkarounds) return;
      if (keepaliveView == view) return;
      stopKeepalive();
      keepaliveView = view;
      if (keepaliveView != null) {
        keepaliveView.setTranslationX(0f);
        keepaliveView.setVisibility(View.INVISIBLE);
      }
      if (!holders.isEmpty()) {
        startKeepalive();
      }
    }

    private void startKeepalive() {
      if (!useOemWorkarounds) return;
      View v = keepaliveView;
      if (v == null) return;
      if (keepaliveAnimator != null && keepaliveAnimator.isRunning()) return;
      v.setVisibility(View.VISIBLE);
      if (v.getWidth() <= 0 || v.getHeight() <= 0) {
        main.removeCallbacks(renewKeepalive);
        v.removeCallbacks(renewKeepalive);
        v.post(renewKeepalive);
        return;
      }
      renewKeepaliveAnimator();
    }

    private void renewKeepaliveAnimator() {
      main.removeCallbacks(renewKeepalive);
      View v = keepaliveView;
      if (!useOemWorkarounds || v == null || holders.isEmpty()) {
        stopKeepalive();
        return;
      }
      v.setVisibility(View.VISIBLE);
      ObjectAnimator prev = keepaliveAnimator;
      keepaliveFlip = !keepaliveFlip;
      ObjectAnimator next =
          ObjectAnimator.ofFloat(
              v,
              View.TRANSLATION_X,
              keepaliveFlip ? 0f : 1f,
              keepaliveFlip ? 1f : 0f);
      next.setDuration(KEEPALIVE_DURATION_MS);
      next.setInterpolator(null);
      next.addUpdateListener(
          va -> {
            if (useOemWorkarounds
                && Build.VERSION.SDK_INT >= 33
                && !holders.isEmpty()
                && keepaliveView != null) {
              applyVote(keepaliveView, true);
            }
          });
      keepaliveAnimator = next;
      // Start replacement before cancelling previous so OEM per-animator leases never drop.
      next.start();
      if (prev != null) prev.cancel();
      main.postDelayed(renewKeepalive, KEEPALIVE_RENEW_MS);
    }

    private void stopKeepalive() {
      main.removeCallbacks(renewKeepalive);
      View v = keepaliveView;
      if (v != null) v.removeCallbacks(renewKeepalive);
      if (keepaliveAnimator != null) {
        keepaliveAnimator.cancel();
        keepaliveAnimator = null;
      }
      if (v != null) {
        v.setTranslationX(0f);
        v.setVisibility(View.INVISIBLE);
      }
    }

    void acquire(Object token, View anchor) {
      if (token == null || anchor == null) return;
      boolean wasEmpty = holders.isEmpty();
      holders.add(token);
      if (!useOemWorkarounds) return;
      main.removeCallbacks(clearVote);
      startKeepalive();
      if (Build.VERSION.SDK_INT >= 33) {
        AttachedSurfaceControl parent = anchor.getRootSurfaceControl();
        if (parent != null && (wasEmpty || !voting || attachedParent != parent)) {
          applyVote(anchor, attachedParent == parent && voting);
        }
      }
    }

    /**
     * Signals an active high-velocity post-touch animation. On vivo/iQOO devices with {@link
     * #keepaliveView} attached, the shared {@link ObjectAnimator} keeps OriginOS 7 in {@code
     * 0x30c} (100% locked 120 Hz) without triggering {@code OverScroller} {@code 0x30b} 90 Hz
     * throttling. Non-OEM devices rely on native API 35 frame-rate hints directly.
     */
    void startFling(Object token, View anchor) {
      if (token == null || anchor == null) return;
      if (!holders.contains(token)) {
        acquire(token, anchor);
      }
      flingHolders.add(token);
      if (!useOemWorkarounds) return;
      main.removeCallbacks(clearVote);
      if (keepaliveView != null) {
        abortFlingHint();
        startKeepalive();
        if (Build.VERSION.SDK_INT >= 33) {
          applyVote(anchor, true);
        }
        return;
      }
      boolean keepWarm =
          flingHint != null
              && shouldKeepWarmFling(
                  flingHint.isFinished(),
                  !flingHint.isFinished() && flingHint.computeScrollOffset(),
                  flingHint.getCurrVelocity());
      if (!keepWarm) {
        if (flingHint == null && anchor.getContext() != null) {
          flingHint = new OverScroller(anchor.getContext());
        }
        startOverScrollerFling(anchor);
      }
      if (Build.VERSION.SDK_INT >= 33) {
        applyVote(anchor, true);
      }
    }

    void pulse(Object token, View anchor) {
      if (token == null || anchor == null || !holders.contains(token)) return;
      if (!useOemWorkarounds) return;
      main.removeCallbacks(clearVote);
      long now = System.nanoTime();
      boolean coalesced = lastPulseNanos != 0L && (now - lastPulseNanos) < PULSE_COALESCE_NANOS;
      if (!coalesced) {
        lastPulseNanos = now;
        if (keepaliveView == null) {
          stepFlingHint(anchor);
        } else {
          startKeepalive();
        }
      }
      if (Build.VERSION.SDK_INT >= 33) {
        applyVote(anchor, true);
      }
    }

    void release(Object token) {
      if (token == null) return;
      boolean removedFling = flingHolders.remove(token);
      boolean removedHolder = holders.remove(token);
      if (!useOemWorkarounds) return;
      if (removedFling && flingHolders.isEmpty()) {
        abortFlingHint();
      }
      if (!removedHolder) return;
      if (holders.isEmpty()) {
        abortFlingHint();
        if (Build.VERSION.SDK_INT >= 33 && voting) {
          main.removeCallbacks(clearVote);
          main.postDelayed(clearVote, RELEASE_GRACE_MS);
        } else {
          stopKeepalive();
        }
      }
    }

    void clearImmediately() {
      main.removeCallbacks(clearVote);
      holders.clear();
      flingHolders.clear();
      lastPulseNanos = 0L;
      lastVoteNanos = 0L;
      abortFlingHint();
      stopKeepalive();
      clearNow();
    }

    /**
     * Releases the child {@link SurfaceControl} on {@link Activity#onStop()} so it is cleanly
     * recreated and reparented onto the new window surface after resume instead of remaining
     * orphaned under a destroyed parent surface.
     */
    void detach() {
      clearImmediately();
      if (Build.VERSION.SDK_INT >= 33) {
        releaseControl();
      }
    }

    void destroy() {
      detach();
      keepaliveView = null;
      flingHint = null;
      if (Build.VERSION.SDK_INT >= 33) {
        for (int i = 0; i < buffers.length; i++) {
          buffers[i] = closeBuffer(buffers[i]);
        }
        bufferIndex = 0;
      }
    }

    int holderCount() {
      return holders.size();
    }

    int flingHolderCount() {
      return flingHolders.size();
    }

    boolean hasHolder(Object token) {
      return holders.contains(token);
    }

    boolean hasFlingHolder(Object token) {
      return flingHolders.contains(token);
    }

    private void startOverScrollerFling(View anchor) {
      if (flingHint == null) return;
      int velocity = flingHintVelocityPx(anchor);
      if (!flingHint.isFinished()) {
        flingHint.abortAnimation();
      }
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
    }

    private void stepFlingHint(View anchor) {
      if (flingHolders.isEmpty() || flingHint == null) return;
      boolean running = !flingHint.isFinished() && flingHint.computeScrollOffset();
      if (!running || flingHint.getCurrVelocity() < FLING_HINT_REFRESH_MIN_PX) {
        startOverScrollerFling(anchor);
      }
    }

    private static int flingHintVelocityPx(View anchor) {
      float density = 1f;
      Resources res = anchor.getResources();
      if (res != null) {
        DisplayMetrics dm = res.getDisplayMetrics();
        if (dm != null) density = dm.density;
      }
      return computeFlingHintVelocityPx(density);
    }

    private void abortFlingHint() {
      if (flingHint != null && !flingHint.isFinished()) {
        flingHint.abortAnimation();
      }
    }

    @androidx.annotation.RequiresApi(33)
    private void releaseControl() {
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
      lastVoteNanos = 0L;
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
    private HardwareBuffer nextBuffer() {
      int idx = bufferIndex;
      bufferIndex = (bufferIndex + 1) % BUFFER_COUNT;
      HardwareBuffer hb = buffers[idx];
      if (hb == null || hb.isClosed()) {
        hb = createTransparentPixel();
        buffers[idx] = hb;
      }
      return hb;
    }

    @androidx.annotation.RequiresApi(33)
    private void applyVote(View anchor, boolean heartbeat) {
      if (!useOemWorkarounds) return;
      float targetHz = targetRefreshRate(anchor);
      if (targetHz <= 60.5f) return;
      AttachedSurfaceControl parent = anchor.getRootSurfaceControl();
      if (parent == null) return;
      long now = System.nanoTime();
      if (attachedParent == parent
          && control != null
          && control.isValid()
          && voting
          && heartbeat
          && lastVoteNanos != 0L
          && (now - lastVoteNanos) < VOTE_HEARTBEAT_NANOS) {
        return;
      }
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
        HardwareBuffer nextBuffer = nextBuffer();
        if (attachedParent != parent) {
          SurfaceControl.Transaction reparent = parent.buildReparentTransaction(control);
          if (reparent == null) return;
          try (SurfaceControl.Transaction tx = reparent) {
            tx.setBuffer(control, nextBuffer)
                .setAlpha(control, MOTION_LAYER_ALPHA)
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
          // Always submit asynchronously so SurfaceFlinger LayerHistory stays active without
          // creating a BLAST applyTransactionOnDraw sync barrier that stalls dequeueBuffer().
          try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
            tx.setBuffer(control, nextBuffer).setAlpha(control, MOTION_LAYER_ALPHA).apply();
          }
        }
        voting = true;
        lastVoteNanos = now;
      } catch (RuntimeException ignored) {
      }
    }

    private void clearNow() {
      stopKeepalive();
      if (Build.VERSION.SDK_INT < 33 || !voting) return;
      voting = false;
      lastVoteNanos = 0L;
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
