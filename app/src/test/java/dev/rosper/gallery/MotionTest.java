package dev.rosper.gallery;

import static org.junit.Assert.*;

import android.view.animation.Interpolator;
import org.junit.Test;

public class MotionTest {
  @Test
  public void staticInterpolatorsConstructOnJvm() {
    assertNotNull(Motion.EMPHASIZED);
    assertNotNull(Motion.EMPHASIZED_DECELERATE);
    assertNotNull(Motion.EMPHASIZED_ACCELERATE);
    assertNotNull(Motion.DECELERATE);
    assertNotNull(Motion.SPRING_POP);
  }

  @Test
  public void rubberBandIsMonotonicBoundedAndSymmetric() {
    float limit = 120f;
    assertEquals(0f, Motion.rubberBand(0f, limit), 0f);
    assertEquals(0f, Motion.rubberBand(50f, 0f), 0f);
    assertEquals(0f, Motion.rubberBand(50f, -10f), 0f);

    float prev = 0f;
    float[] samples = {1f, 5f, 20f, 60f, 120f, 400f, 2000f, 50_000f};
    for (float offset : samples) {
      float pulled = Motion.rubberBand(offset, limit);
      assertTrue("Strictly monotonic for offset=" + offset, pulled > prev);
      assertTrue("Asymptotically below limit for offset=" + offset, pulled < limit);
      assertEquals(-pulled, Motion.rubberBand(-offset, limit), 1e-6f);
      prev = pulled;
    }
    assertTrue(prev > limit * 0.99f);
  }

  @Test
  public void unRubberBandRoundTripsAndClampsNearLimit() {
    float limit = 100f;
    assertEquals(0f, Motion.unRubberBand(0f, limit), 0f);
    assertEquals(0f, Motion.unRubberBand(30f, 0f), 0f);
    assertEquals(0f, Motion.unRubberBand(30f, -5f), 0f);

    float[] offsets = {-500f, -120f, -25f, -1f, 1f, 25f, 120f, 500f};
    for (float offset : offsets) {
      float shown = Motion.rubberBand(offset, limit);
      float recovered = Motion.unRubberBand(shown, limit);
      assertEquals("Round-trip offset=" + offset, offset, recovered, 1e-3f);
    }

    // Shown values beyond 0.94 * limit clamp cleanly and remain finite and symmetric.
    float clampedPos = Motion.unRubberBand(limit * 2f, limit);
    float clampedAtCap = Motion.unRubberBand(limit * 0.94f, limit);
    assertTrue(Float.isFinite(clampedPos));
    assertEquals(clampedAtCap, clampedPos, 1e-4f);
    assertEquals(-clampedPos, Motion.unRubberBand(-limit * 2f, limit), 1e-4f);
  }

  @Test
  public void settleHitsExactBoundariesAndStaysFinite() {
    float[] velocities = {-5000f, -800f, 0f, 800f, 5000f};
    for (float velocity : velocities) {
      Interpolator curve = Motion.settle(200f, velocity, 300);
      assertEquals(0f, curve.getInterpolation(-0.2f), 0f);
      assertEquals(0f, curve.getInterpolation(0f), 0f);
      assertEquals(1f, curve.getInterpolation(1f), 0f);
      assertEquals(1f, curve.getInterpolation(1.5f), 0f);
      for (int i = 1; i < 20; i++) {
        float u = i / 20f;
        float val = curve.getInterpolation(u);
        assertTrue("Finite at u=" + u + " v=" + velocity, Float.isFinite(val));
      }
    }

    assertSame(Motion.EMPHASIZED, Motion.settle(0f, 100f, 300));
    assertSame(Motion.EMPHASIZED, Motion.settle(200f, 100f, 0));
    assertSame(Motion.EMPHASIZED, Motion.settle(200f, 100f, -10));
  }

  @Test
  public void momentumDriftBoundariesSignAndClamping() {
    assertEquals(0f, Motion.momentumDrift(-0.1f, 500f, 0.3f, 80f), 0f);
    assertEquals(0f, Motion.momentumDrift(0f, 500f, 0.3f, 80f), 0f);
    assertEquals(0f, Motion.momentumDrift(1f, 500f, 0.3f, 80f), 0f);
    assertEquals(0f, Motion.momentumDrift(1.2f, 500f, 0.3f, 80f), 0f);
    assertEquals(0f, Motion.momentumDrift(0.2f, 0f, 0.3f, 80f), 0f);
    assertEquals(0f, Motion.momentumDrift(0.2f, 500f, 0f, 80f), 0f);
    assertEquals(0f, Motion.momentumDrift(0.2f, 500f, 0.3f, 0f), 0f);

    float maxDrift = 60f;
    float pos = Motion.momentumDrift(0.2f, 500f, 0.25f, maxDrift);
    float neg = Motion.momentumDrift(0.2f, -500f, 0.25f, maxDrift);
    assertTrue(pos > 0f);
    assertEquals(-pos, neg, 1e-6f);

    // Extreme velocity is clamped so drift never exceeds maxDrift.
    for (int i = 1; i < 40; i++) {
      float u = i / 40f;
      float clampedPos = Motion.momentumDrift(u, 1_000_000f, 0.5f, maxDrift);
      float evenLarger = Motion.momentumDrift(u, 10_000_000f, 0.5f, maxDrift);
      assertEquals(clampedPos, evenLarger, 0f);
      assertTrue("Bounded by maxDrift at u=" + u, clampedPos <= maxDrift);
      assertTrue(Motion.momentumDrift(u, -1_000_000f, 0.5f, maxDrift) >= -maxDrift);
    }
  }

  @Test
  public void smoothstepClampsAndIsSymmetric() {
    assertEquals(0f, Motion.smoothstep(-0.5f), 0f);
    assertEquals(0f, Motion.smoothstep(0f), 0f);
    assertEquals(0.5f, Motion.smoothstep(0.5f), 1e-6f);
    assertEquals(1f, Motion.smoothstep(1f), 0f);
    assertEquals(1f, Motion.smoothstep(2f), 0f);

    float prev = 0f;
    for (int i = 1; i <= 10; i++) {
      float t = i / 10f;
      float s = Motion.smoothstep(t);
      assertTrue(s >= prev);
      assertEquals(1f, s + Motion.smoothstep(1f - t), 1e-6f);
      prev = s;
    }
  }

  @Test
  public void scaledDurationHonorsAnimationSpeedAndDisabledFlag() {
    assertEquals(0, GallerySettings.scaledDuration(300, false, 1.0f));
    assertEquals(0, GallerySettings.scaledDuration(0, true, 1.0f));
    assertEquals(0, GallerySettings.scaledDuration(-50, true, 1.0f));
    assertEquals(600, GallerySettings.scaledDuration(300, true, 0.5f));
    assertEquals(400, GallerySettings.scaledDuration(300, true, 0.75f));
    assertEquals(300, GallerySettings.scaledDuration(300, true, 1.0f));
    assertEquals(200, GallerySettings.scaledDuration(300, true, 1.5f));
    assertEquals(150, GallerySettings.scaledDuration(300, true, 2.0f));
    assertEquals(1, GallerySettings.scaledDuration(1, true, 2.0f));
    assertEquals(300, GallerySettings.scaledDuration(300, true, 0f));
  }

  @Test
  public void tileTransitionMotionOffsetStaysBoundedAndFastAtHalfSpeed() {
    assertEquals(0f, TileTransition.motionOffsetPx(100f, 0, 1500f, true), 0f);
    assertEquals(0f, TileTransition.motionOffsetPx(100f, 300, 0f, false), 0f);
    assertEquals(0f, TileTransition.motionOffsetPx(-10f, 300, 1500f, true), 0f);
    assertEquals(-300f, TileTransition.motionOffsetPx(0f, 300, 1500f, false), 0f);

    int padPx = 300;
    float perAxisSpeed = 1500f; // 3.0x density -> ~2121 px/s diagonal
    float dtMs = 1000f / 120f;
    for (boolean forward : new boolean[] {true, false}) {
      float prev = TileTransition.motionOffsetPx(0f, padPx, perAxisSpeed, forward);
      int fastFrames = 0;
      int totalSteps = 75; // 625 ms (covers 0.5x animation speed zoomed close)
      for (int frame = 1; frame <= totalSteps; frame++) {
        float tMs = frame * dtMs;
        float cur = TileTransition.motionOffsetPx(tMs, padPx, perAxisSpeed, forward);
        assertEquals("Integer pixel offset at t=" + tMs, cur, Math.rint(cur), 0f);
        assertTrue("Offset >= -padPx at t=" + tMs, cur >= -padPx);
        assertTrue("Offset <= 0 at t=" + tMs, cur <= 0f);
        float delta = Math.abs(cur - prev);
        float diagVelocity = (float) (Math.hypot(delta, delta) / (dtMs * 0.001f));
        if (diagVelocity >= 1800f) fastFrames++;
        prev = cur;
      }
      // At most 3 frames straddle triangle-wave turnarounds over 625 ms; all others >= 1800 px/s.
      assertTrue(
          "Expected >= 70 fast frames out of " + totalSteps + ", got " + fastFrames,
          fastFrames >= totalSteps - 4);
    }
  }

  @Test
  public void zoomingOutToBaseAndDismissEligibility() {
    assertTrue(MediaGestures.isZoomingOutToBase(true, 1.0f));
    assertTrue(MediaGestures.isZoomingOutToBase(true, MediaGestures.ZOOM_OUT_BASE_EPS));
    assertFalse(MediaGestures.isZoomingOutToBase(false, 1.0f));
    assertFalse(MediaGestures.isZoomingOutToBase(true, 1.01f));
    assertFalse(MediaGestures.isZoomingOutToBase(true, 2.5f));
    assertFalse(MediaGestures.isZoomingOutToBase(true, Float.NaN));
    assertFalse(MediaGestures.isZoomingOutToBase(true, Float.POSITIVE_INFINITY));

    assertTrue(SwipeStage.canInterceptDismiss(false, false));
    assertTrue(SwipeStage.canInterceptDismiss(false, true));
    assertTrue(SwipeStage.canInterceptDismiss(true, true));
    assertFalse(SwipeStage.canInterceptDismiss(true, false));
  }

  @Test
  public void scrollNeverCancelsZoomOut() {
    float slop = 24f;
    assertFalse(MediaGestures.shouldCancelZoomOutForScroll(0f, 30f, slop));
    assertFalse(MediaGestures.shouldCancelZoomOutForScroll(0f, 200f, slop));
    assertFalse(MediaGestures.shouldCancelZoomOutForScroll(30f, 0f, slop));
    assertFalse(MediaGestures.shouldCancelZoomOutForScroll(-30f, 0f, slop));
    assertFalse(MediaGestures.shouldCancelZoomOutForScroll(40f, 15f, slop));
    assertFalse(MediaGestures.shouldCancelZoomOutForScroll(0f, -30f, slop));
    assertFalse(MediaGestures.shouldCancelZoomOutForScroll(-30f, -30f, slop));
  }

  @Test
  public void swipeStageSpringVelocityMatchesInitialAndDecays() {
    assertEquals(0f, SwipeStage.springVelocity(0f, 0f, 24f, 0.1f), 0f);
    assertEquals(0f, SwipeStage.springVelocity(300f, -500f, 0f, 0.1f), 0f);
    assertEquals(-500f, SwipeStage.springVelocity(300f, -500f, 24f, 0f), 1e-3f);
    float vEarly = SwipeStage.springVelocity(-600f, 1500f, 24f, 0.02f);
    float vLate = SwipeStage.springVelocity(-600f, 1500f, 24f, 0.25f);
    assertTrue(Float.isFinite(vEarly) && Float.isFinite(vLate));
    assertTrue("Velocity should decay over time", Math.abs(vLate) < Math.abs(vEarly));
  }

  @Test
  public void swipeStagePagingDepthCurvesAreBoundedMonotonicAndSymmetric() {
    float[] samples = {0f, 0.25f, 0.5f, 0.75f, 1f};
    assertEquals(1f, SwipeStage.pageOutgoingScale(-0.5f), 0f);
    assertEquals(0.96f, SwipeStage.pageOutgoingScale(1.5f), 1e-6f);
    assertEquals(0.96f, SwipeStage.pageIncomingScale(-0.5f), 1e-6f);
    assertEquals(1f, SwipeStage.pageIncomingScale(1.5f), 0f);

    float prevOutScale = Float.MAX_VALUE;
    float prevInScale = -Float.MAX_VALUE;
    for (float p : samples) {
      float outScale = SwipeStage.pageOutgoingScale(p);
      float inScale = SwipeStage.pageIncomingScale(p);
      assertTrue(outScale <= prevOutScale);
      assertTrue(inScale >= prevInScale);
      assertEquals(outScale, SwipeStage.pageIncomingScale(1f - p), 1e-6f);
      prevOutScale = outScale;
      prevInScale = inScale;
    }
  }

  @Test
  public void viewerPagingChromeCurvesHitBoundariesAndMidpoint() {
    assertEquals(1f, Viewer.headerOutgoingAlpha(-0.2f), 0f);
    assertEquals(1f, Viewer.headerOutgoingAlpha(0f), 0f);
    assertEquals(0f, Viewer.headerOutgoingAlpha(0.58f), 0f);
    assertEquals(0f, Viewer.headerOutgoingAlpha(1f), 0f);

    assertEquals(0f, Viewer.headerIncomingAlpha(0f), 0f);
    assertEquals(0f, Viewer.headerIncomingAlpha(0.28f), 0f);
    assertEquals(1f, Viewer.headerIncomingAlpha(0.90f), 1e-6f);
    assertEquals(1f, Viewer.headerIncomingAlpha(1f), 0f);

    assertEquals(1f, Viewer.chromeExitAlpha(0f), 0f);
    assertEquals(0f, Viewer.chromeExitAlpha(0.58f), 0f);
    assertEquals(0f, Viewer.chromeExitAlpha(1f), 0f);

    assertEquals(1f, Viewer.favoriteMorphFactor(-0.2f), 0f);
    assertEquals(1f, Viewer.favoriteMorphFactor(0f), 0f);
    assertEquals(0f, Viewer.favoriteMorphFactor(0.5f), 0f);
    assertEquals(1f, Viewer.favoriteMorphFactor(1f), 0f);
    assertEquals(1f, Viewer.favoriteMorphFactor(1.2f), 0f);

    float prevOut = 2f;
    float prevIn = -1f;
    for (int i = 0; i <= 20; i++) {
      float p = i / 20f;
      float o = Viewer.headerOutgoingAlpha(p);
      float in = Viewer.headerIncomingAlpha(p);
      assertTrue(o >= 0f && o <= 1f && o <= prevOut);
      assertTrue(in >= 0f && in <= 1f && in >= prevIn);
      prevOut = o;
      prevIn = in;
    }
  }
}
