package dev.rosper.gallery;

import static org.junit.Assert.*;

import android.view.View;
import dev.rosper.gallery.DisplayRefresh.ModeCandidate;
import java.util.List;
import org.junit.Test;

public class DisplayRefreshTest {
  @Test
  public void pickPreferredModeReturnsNullFor60HzOnlyDisplay() {
    ModeCandidate current = new ModeCandidate(1, 1080, 2400, 60f);
    assertNull(DisplayRefresh.pickPreferredMode(current, List.of(current)));
  }

  @Test
  public void pickPreferredModeSelectsHighestRefreshAtCurrentResolution() {
    ModeCandidate m60 = new ModeCandidate(1, 1260, 2800, 60f);
    ModeCandidate m90 = new ModeCandidate(2, 1260, 2800, 90f);
    ModeCandidate m120 = new ModeCandidate(3, 1260, 2800, 120f);
    ModeCandidate m144 = new ModeCandidate(4, 1260, 2800, 144f);
    ModeCandidate otherRes = new ModeCandidate(5, 1080, 2400, 144f);

    ModeCandidate picked =
        DisplayRefresh.pickPreferredMode(m60, List.of(m60, m90, m120, m144, otherRes));
    assertEquals(m144, picked);
  }

  @Test
  public void pickPreferredModeNeverSwitchesPhysicalResolution() {
    ModeCandidate current = new ModeCandidate(1, 1260, 2800, 60f);
    ModeCandidate smaller144 = new ModeCandidate(2, 1080, 2400, 144f);
    assertNull(DisplayRefresh.pickPreferredMode(current, List.of(current, smaller144)));
  }

  @Test
  public void pickPreferredModePreservesCurrentWhenAlreadyAtPeakRefresh() {
    ModeCandidate m144Current = new ModeCandidate(7, 1260, 2800, 144f);
    ModeCandidate m144Alt = new ModeCandidate(8, 1260, 2800, 144f);
    ModeCandidate m60 = new ModeCandidate(1, 1260, 2800, 60f);

    ModeCandidate picked =
        DisplayRefresh.pickPreferredMode(m144Current, List.of(m60, m144Alt, m144Current));
    assertSame(m144Current, picked);
  }

  @Test
  public void pickPreferredModeHandlesNullAndEmptyInputs() {
    assertNull(DisplayRefresh.pickPreferredMode(null, List.of()));
    assertNull(
        DisplayRefresh.pickPreferredMode(new ModeCandidate(1, 1080, 2400, 120f), List.of()));
    assertNull(DisplayRefresh.pickPreferredMode(new ModeCandidate(1, 1080, 2400, 120f), null));
  }

  @Test
  public void pickSeamlessPeakRefreshRateUsesMaxValidRate() {
    assertEquals(0f, DisplayRefresh.pickSeamlessPeakRefreshRate(60f, null), 0.01f);
    assertEquals(
        120.00001f,
        DisplayRefresh.pickSeamlessPeakRefreshRate(
            120.00001f, new float[] {60.000004f, 72.00001f, 90.0f}),
        0.001f);
    assertEquals(
        120.00001f,
        DisplayRefresh.pickSeamlessPeakRefreshRate(
            60.000004f, new float[] {Float.NaN, 72.00001f, 90.0f, 120.00001f}),
        0.001f);
  }

  @Test
  public void pickSeamlessPreferredModeStaysWithinSeamlessSwitchGroup() {
    ModeCandidate m120 = new ModeCandidate(1, 1260, 2800, 120.00001f);
    ModeCandidate m144 = new ModeCandidate(2, 1260, 2800, 144.00002f);
    ModeCandidate m90 = new ModeCandidate(3, 1260, 2800, 90f);
    ModeCandidate m72 = new ModeCandidate(4, 1260, 2800, 72.00001f);
    ModeCandidate m60 = new ModeCandidate(5, 1260, 2800, 60.000004f);
    List<ModeCandidate> modes = List.of(m120, m144, m90, m72, m60);

    // Current 120 Hz mode with [60, 72, 90] ignores separate-group 144 Hz mode.
    assertSame(
        m120,
        DisplayRefresh.pickSeamlessPreferredMode(
            m120, modes, new float[] {60.000004f, 72.00001f, 90.0f}));

    // Current 60 Hz mode with [72, 90, 120] upgrades to 120 Hz rather than unswitchable 144 Hz.
    assertEquals(
        m120,
        DisplayRefresh.pickSeamlessPreferredMode(
            m60, modes, new float[] {72.00001f, 90.0f, 120.00001f}));
  }

  @Test
  public void resolveRequestedFrameRateNeverFallsBackToCategoryHigh() {
    assertEquals(120.00001f, DisplayRefresh.resolveRequestedFrameRate(120.00001f), 0.0001f);
    assertEquals(144.00002f, DisplayRefresh.resolveRequestedFrameRate(144.00002f), 0.0001f);
    assertEquals(90f, DisplayRefresh.resolveRequestedFrameRate(90f), 0.0001f);

    float[] nonHighInputs = {
      0f, -1f, 60f, 60.5f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY
    };
    for (float hz : nonHighInputs) {
      float resolved = DisplayRefresh.resolveRequestedFrameRate(hz);
      assertTrue(
          "Expected CATEGORY_DEFAULT (NaN) for hz=" + hz + ", got " + resolved,
          Float.isNaN(resolved));
      assertNotEquals(View.REQUESTED_FRAME_RATE_CATEGORY_HIGH, resolved, 0f);
    }
  }

  @Test
  public void computeFlingHintVelocityClampsAndGuardsInvalidDensity() {
    assertEquals(36_000, DisplayRefresh.computeFlingHintVelocityPx(3.0f));
    assertEquals(DisplayRefresh.MotionLock.FLING_HINT_MIN_PX, DisplayRefresh.computeFlingHintVelocityPx(1.0f));
    assertEquals(DisplayRefresh.MotionLock.FLING_HINT_MAX_PX, DisplayRefresh.computeFlingHintVelocityPx(6.0f));
    assertEquals(DisplayRefresh.MotionLock.FLING_HINT_MIN_PX, DisplayRefresh.computeFlingHintVelocityPx(0f));
    assertEquals(DisplayRefresh.MotionLock.FLING_HINT_MIN_PX, DisplayRefresh.computeFlingHintVelocityPx(-3f));
    assertEquals(DisplayRefresh.MotionLock.FLING_HINT_MIN_PX, DisplayRefresh.computeFlingHintVelocityPx(Float.NaN));
  }

  @Test
  public void motionLayerAlphaIsNonZeroAndQuantizesToZeroIn8Bit() {
    assertTrue(DisplayRefresh.MotionLock.MOTION_LAYER_ALPHA > 0f);
    assertEquals(0, Math.round(DisplayRefresh.MotionLock.MOTION_LAYER_ALPHA * 255f));
  }

  @Test
  public void motionLockTokenLifecycleSupportsSeamlessHandoffAndPostPauseSafety() {
    DisplayRefresh.MotionLock lock = new DisplayRefresh.MotionLock();
    View anchor = new View(null);
    Object swipeToken = new Object();
    Object transitionToken = new Object();
    Object nextGestureToken = new Object();

    // Null arguments are safe no-ops.
    lock.acquire(null, anchor);
    lock.acquire(swipeToken, null);
    lock.startFling(null, anchor);
    lock.pulse(null, anchor);
    lock.release(null);
    assertEquals(0, lock.holderCount());

    // Idempotent acquire per token.
    lock.acquire(swipeToken, anchor);
    lock.acquire(swipeToken, anchor);
    assertEquals(1, lock.holderCount());
    assertTrue(lock.hasHolder(swipeToken));

    // Seamless SwipeStage -> TileTransition handoff: new token acquires & starts fling BEFORE old
    // token releases, so holderCount never drops to 0 and fling stays active.
    lock.acquire(transitionToken, anchor);
    lock.startFling(transitionToken, anchor);
    assertEquals(2, lock.holderCount());
    assertEquals(1, lock.flingHolderCount());

    lock.release(swipeToken);
    assertEquals(1, lock.holderCount());
    assertFalse(lock.hasHolder(swipeToken));
    assertTrue(lock.hasHolder(transitionToken));
    assertEquals(1, lock.flingHolderCount());
    assertTrue(lock.hasFlingHolder(transitionToken));

    // Simulate onPause(): clearImmediately wipes active tokens without letting stale pre-pause
    // releases corrupt a newer holder acquired after resume.
    lock.clearImmediately();
    assertEquals(0, lock.holderCount());
    assertEquals(0, lock.flingHolderCount());

    lock.acquire(nextGestureToken, anchor);
    lock.startFling(nextGestureToken, anchor);
    lock.release(transitionToken); // stale pre-pause release must be ignored!
    assertEquals(1, lock.holderCount());
    assertTrue(lock.hasHolder(nextGestureToken));
    assertEquals(1, lock.flingHolderCount());

    // Simulate onStop(): detach clears state cleanly and leaves lock reusable after resume.
    lock.detach();
    assertEquals(0, lock.holderCount());
    assertEquals(0, lock.flingHolderCount());

    lock.startFling(nextGestureToken, anchor); // auto-acquires when not yet held
    assertEquals(1, lock.holderCount());
    assertEquals(1, lock.flingHolderCount());
    lock.pulse(nextGestureToken, anchor);
    lock.release(nextGestureToken);
    assertEquals(0, lock.holderCount());
    assertEquals(0, lock.flingHolderCount());

    lock.destroy();
    assertEquals(0, lock.holderCount());
  }

  @Test
  public void shouldKeepWarmFlingPreservesActiveHighVelocityScroller() {
    assertTrue(DisplayRefresh.shouldKeepWarmFling(false, true, 36_000f));
    assertTrue(DisplayRefresh.shouldKeepWarmFling(false, true, 12_000f));
    assertFalse(DisplayRefresh.shouldKeepWarmFling(false, true, 11_999f));
    assertFalse(DisplayRefresh.shouldKeepWarmFling(false, true, Float.NaN));
    assertFalse(DisplayRefresh.shouldKeepWarmFling(true, true, 36_000f));
    assertFalse(DisplayRefresh.shouldKeepWarmFling(false, false, 36_000f));
  }

  @Test
  public void resolveVideoFrameRateAndHighFpsPlaybackEligibility() {
    // Container/decoder format wins when valid.
    assertEquals(120f, DisplayRefresh.resolveVideoFrameRate(120f, 300, 10_000, 240f), 0.001f);
    assertEquals(30f, DisplayRefresh.resolveVideoFrameRate(30f, 300, 10_000, 240f), 0.001f);
    // VFR screenrecording with NO_VALUE format (-1) falls back to frameCount / duration.
    assertEquals(
        104.76f, DisplayRefresh.resolveVideoFrameRate(-1f, 2074, 19_797, 0f), 0.02f);
    // Slow-mo video with NO_VALUE format uses actual playback fps (30) rather than capture (240).
    assertEquals(30f, DisplayRefresh.resolveVideoFrameRate(-1f, 900, 30_000, 240f), 0.001f);
    // When both format and frameCount/duration are absent, fall back to captureFrameRate.
    assertEquals(120f, DisplayRefresh.resolveVideoFrameRate(-1f, 0, 0, 120f), 0.001f);
    assertEquals(0f, DisplayRefresh.resolveVideoFrameRate(-1f, 0, 0, 0f), 0f);

    // High-fps playback requires active playback AND effective fps > 60.5.
    assertTrue(DisplayRefresh.isHighFpsVideoPlayback(true, 120f, 1.0f));
    assertTrue(DisplayRefresh.isHighFpsVideoPlayback(true, 104.76f, 1.0f));
    assertTrue(DisplayRefresh.isHighFpsVideoPlayback(true, 60f, 2.0f));
    assertFalse(DisplayRefresh.isHighFpsVideoPlayback(false, 120f, 1.0f));
    assertFalse(DisplayRefresh.isHighFpsVideoPlayback(true, 120f, 0.5f));
    assertFalse(DisplayRefresh.isHighFpsVideoPlayback(true, 60f, 1.0f));
    assertFalse(DisplayRefresh.isHighFpsVideoPlayback(true, 30f, 1.0f));
    assertFalse(DisplayRefresh.isHighFpsVideoPlayback(true, 24f, 1.0f));
    assertFalse(DisplayRefresh.isHighFpsVideoPlayback(true, 0f, 1.0f));
    assertFalse(DisplayRefresh.isHighFpsVideoPlayback(true, Float.NaN, 1.0f));
  }

  @Test
  public void pickSeamlessRespectsSystemPeakRefreshRateCap() {
    ModeCandidate m60 = new ModeCandidate(1, 2190, 3504, 60.000004f);
    ModeCandidate m144 = new ModeCandidate(2, 2190, 3504, 144.00002f);
    ModeCandidate m120 = new ModeCandidate(3, 2190, 3504, 120.00001f);
    ModeCandidate m90 = new ModeCandidate(4, 2190, 3504, 90.0f);
    ModeCandidate m30 = new ModeCandidate(5, 2190, 3504, 30.000002f);
    float[] altsFor120 = {30.000002f, 60.000004f, 90.0f, 144.00002f};
    float[] altsFor60 = {30.000002f, 90.0f, 120.00001f, 144.00002f};
    List<ModeCandidate> tabletModes = List.of(m60, m144, m120, m90, m30);

    // System cap at 120 Hz must select 120 Hz (NOT 144 Hz).
    assertEquals(
        m120, DisplayRefresh.pickSeamlessPreferredMode(m120, tabletModes, altsFor120, 120f));
    assertEquals(
        m120, DisplayRefresh.pickSeamlessPreferredMode(m60, tabletModes, altsFor60, 120f));
    assertEquals(
        120.00001f,
        DisplayRefresh.pickSeamlessPeakRefreshRate(120.00001f, altsFor120, 120f),
        0.001f);
    // System cap at 60 Hz returns null / 0f so no high-refresh override is emitted.
    assertNull(DisplayRefresh.pickSeamlessPreferredMode(m120, tabletModes, altsFor120, 60f));
    assertEquals(0f, DisplayRefresh.pickSeamlessPeakRefreshRate(120.00001f, altsFor120, 60f), 0f);
    // Uncapped (0f) still picks the highest seamless mode (144 Hz).
    assertEquals(
        m144, DisplayRefresh.pickSeamlessPreferredMode(m120, tabletModes, altsFor120, 0f));
    assertEquals(
        144.00002f, DisplayRefresh.pickSeamlessPeakRefreshRate(120.00001f, altsFor120, 0f), 0.001f);
  }

  @Test
  public void oemMotionWorkaroundMatchesOnlyVivoAndIqoo() {
    assertTrue(DisplayRefresh.isOemMotionWorkaroundDevice("vivo", "vivo"));
    assertTrue(DisplayRefresh.isOemMotionWorkaroundDevice("VIVO", "iQOO"));
    assertTrue(DisplayRefresh.isOemMotionWorkaroundDevice("iQOO", "other"));
    assertTrue(DisplayRefresh.isOemMotionWorkaroundDevice("other", "iqoo"));
    assertFalse(DisplayRefresh.isOemMotionWorkaroundDevice("LENOVO", "Lenovo"));
    assertFalse(DisplayRefresh.isOemMotionWorkaroundDevice("Google", "google"));
    assertFalse(DisplayRefresh.isOemMotionWorkaroundDevice("samsung", "samsung"));
    assertFalse(DisplayRefresh.isOemMotionWorkaroundDevice(null, null));
  }

  @Test
  public void motionLockWithoutOemWorkaroundsTracksHoldersAndFlings() {
    DisplayRefresh.MotionLock lock = new DisplayRefresh.MotionLock(false);
    View anchor = new View(null);
    Object a = new Object();
    Object b = new Object();

    lock.acquire(a, anchor);
    assertEquals(1, lock.holderCount());
    assertTrue(lock.hasHolder(a));
    lock.startFling(b, anchor);
    assertEquals(2, lock.holderCount());
    assertEquals(1, lock.flingHolderCount());
    assertTrue(lock.hasHolder(b));
    assertTrue(lock.hasFlingHolder(b));
    lock.pulse(a, anchor);
    lock.release(a);
    assertEquals(1, lock.holderCount());
    assertFalse(lock.hasHolder(a));
    lock.clearImmediately();
    assertEquals(0, lock.holderCount());
    assertEquals(0, lock.flingHolderCount());
    assertFalse(lock.hasHolder(b));
    assertFalse(lock.hasFlingHolder(b));
  }

  @Test
  public void shouldKeepPeakRateForVideoCoversIntegerCadenceHighFpsAndProbing() {
    // 120 Hz panel keeps peak rate for unknown/VFR (probing), high fps, and integer divisors.
    assertTrue(DisplayRefresh.shouldKeepPeakRateForVideo(120f, 0f, 1.0f));
    assertTrue(DisplayRefresh.shouldKeepPeakRateForVideo(120f, Float.NaN, 1.0f));
    assertTrue(DisplayRefresh.shouldKeepPeakRateForVideo(120f, 23.976f, 1.0f));
    assertTrue(DisplayRefresh.shouldKeepPeakRateForVideo(120f, 24f, 1.0f));
    assertTrue(DisplayRefresh.shouldKeepPeakRateForVideo(120f, 29.97f, 1.0f));
    assertTrue(DisplayRefresh.shouldKeepPeakRateForVideo(120f, 30f, 1.0f));
    assertTrue(DisplayRefresh.shouldKeepPeakRateForVideo(120f, 59.94f, 1.0f));
    assertTrue(DisplayRefresh.shouldKeepPeakRateForVideo(120f, 60f, 1.0f));
    assertTrue(DisplayRefresh.shouldKeepPeakRateForVideo(120f, 90f, 1.0f));
    assertTrue(DisplayRefresh.shouldKeepPeakRateForVideo(120f, 120f, 1.0f));
    // Non-divisor (25 fps on 120 Hz = 4.8x) does not lock 120 Hz.
    assertFalse(DisplayRefresh.shouldKeepPeakRateForVideo(120f, 25f, 1.0f));
    // 60 Hz panel never locks peak override.
    assertFalse(DisplayRefresh.shouldKeepPeakRateForVideo(60f, 24f, 1.0f));
    assertFalse(DisplayRefresh.shouldKeepPeakRateForVideo(60f, 120f, 1.0f));
  }

  @Test
  public void staticHelpersHandleNullInputsSafely() {
    DisplayRefresh.syncTargetRate(null);
    DisplayRefresh.applyWindow(null);
    DisplayRefresh.applyWindow(null, null);
    DisplayRefresh.requestHighFrameRate(null);
    DisplayRefresh.setVideoSurfaceFrameRate(null, null, true, 0f);
  }
}
