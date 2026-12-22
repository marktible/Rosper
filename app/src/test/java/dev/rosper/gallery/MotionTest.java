package dev.rosper.gallery;

import static org.junit.Assert.*;

import android.view.animation.Interpolator;
import androidx.exifinterface.media.ExifInterface;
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
  public void viewerPagingChromeCurvesHitBoundariesAndNeverOverlap() {
    assertEquals(1f, Viewer.headerOutgoingAlpha(-0.2f), 0f);
    assertEquals(1f, Viewer.headerOutgoingAlpha(0f), 0f);
    assertEquals(0f, Viewer.headerOutgoingAlpha(0.42f), 0f);
    assertEquals(0f, Viewer.headerOutgoingAlpha(1f), 0f);

    assertEquals(0f, Viewer.headerIncomingAlpha(0f), 0f);
    assertEquals(0f, Viewer.headerIncomingAlpha(0.48f), 0f);
    assertEquals(1f, Viewer.headerIncomingAlpha(0.90f), 1e-6f);
    assertEquals(1f, Viewer.headerIncomingAlpha(1f), 0f);

    assertEquals(1f, Viewer.chromeHeaderCrossOutAlpha(0f), 0f);
    assertEquals(0f, Viewer.chromeHeaderCrossOutAlpha(0.40f), 0f);
    assertEquals(0f, Viewer.chromeHeaderCrossInAlpha(0.46f), 0f);
    assertEquals(1f, Viewer.chromeHeaderCrossInAlpha(1f), 0f);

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
    float prevCrossOut = 2f;
    float prevCrossIn = -1f;
    for (int i = 0; i <= 100; i++) {
      float p = i / 100f;
      float o = Viewer.headerOutgoingAlpha(p);
      float in = Viewer.headerIncomingAlpha(p);
      assertTrue(o >= 0f && o <= 1f && o <= prevOut);
      assertTrue(in >= 0f && in <= 1f && in >= prevIn);
      assertEquals("Header outgoing and incoming must never overlap at p=" + p, 0f, o * in, 0f);

      float co = Viewer.chromeHeaderCrossOutAlpha(p);
      float ci = Viewer.chromeHeaderCrossInAlpha(p);
      assertTrue(co >= 0f && co <= 1f && co <= prevCrossOut);
      assertTrue(ci >= 0f && ci <= 1f && ci >= prevCrossIn);
      assertEquals("Crossfade header out/in must never overlap at p=" + p, 0f, co * ci, 0f);

      prevOut = o;
      prevIn = in;
      prevCrossOut = co;
      prevCrossIn = ci;
    }
  }

  @Test
  public void detailSampleSizeAndRegionForExtremeAspectPhotos() {
    // 1272x24901 tall screenshot zoomed to fill screen width (scale ~0.85, visible ~1272x2824).
    assertEquals(1, Viewer.detailSampleSize(1272, 2824, 0.85f, 4096));
    // Very tall visible area exceeding 4096px bumps sample cleanly to power of 2 instead of failing.
    assertEquals(2, Viewer.detailSampleSize(1272, 5600, 0.85f, 4096));
    assertEquals(4, Viewer.detailSampleSize(1272, 12000, 0.85f, 4096));
    assertEquals(2, Viewer.detailSampleSize(2000, 2000, 0.40f, 4096));

    // Scroll downward on 1272x24901 -> expanded region biases downward and stays within 4096px & 6M px.
    float top = 6000f / 24901f;
    float bottom = 8824f / 24901f;
    int[] rDown =
        Viewer.computeDetailRegionBounds(0f, top, 1f, bottom, 1272, 24901, 0.85f, 0f, 0.05f);
    assertEquals(0, rDown[0]);
    assertEquals(1272, rDown[2]);
    assertTrue("Must contain visible top", rDown[1] <= 6000);
    assertTrue("Must contain visible bottom", rDown[3] >= 8824);
    int hDown = rDown[3] - rDown[1];
    assertTrue("Height within 4096 max edge: " + hDown, hDown <= 4096);
    assertTrue("Pixels within 6M budget", 1272L * hDown <= 6_000_000L);
    int padTop = 6000 - rDown[1];
    int padBottom = rDown[3] - 8824;
    assertTrue("Downward scroll biases extra margin below viewport", padBottom > padTop);

    // Wide panorama 24901x1272 scrolling right biases rightward and stays within budget.
    float left = 5000f / 24901f;
    float right = 7800f / 24901f;
    int[] rRight =
        Viewer.computeDetailRegionBounds(left, 0f, right, 1f, 24901, 1272, 0.85f, 0.05f, 0f);
    assertEquals(0, rRight[1]);
    assertEquals(1272, rRight[3]);
    assertTrue(rRight[0] <= 5000 && rRight[2] >= 7800);
    int wRight = rRight[2] - rRight[0];
    assertTrue("Width within 4096 max edge: " + wRight, wRight <= 4096);
    assertTrue((rRight[2] - 7800) > (5000 - rRight[0]));
  }

  @Test
  public void exifOrientationMappingCoversAllEightOrientations() {
    assertFalse(Viewer.isExifTransposed(ExifInterface.ORIENTATION_NORMAL));
    assertFalse(Viewer.isExifTransposed(ExifInterface.ORIENTATION_FLIP_HORIZONTAL));
    assertFalse(Viewer.isExifTransposed(ExifInterface.ORIENTATION_ROTATE_180));
    assertFalse(Viewer.isExifTransposed(ExifInterface.ORIENTATION_FLIP_VERTICAL));
    assertTrue(Viewer.isExifTransposed(ExifInterface.ORIENTATION_TRANSPOSE));
    assertTrue(Viewer.isExifTransposed(ExifInterface.ORIENTATION_ROTATE_90));
    assertTrue(Viewer.isExifTransposed(ExifInterface.ORIENTATION_TRANSVERSE));
    assertTrue(Viewer.isExifTransposed(ExifInterface.ORIENTATION_ROTATE_270));

    // Display dimensions sw=3000, sh=4000, crop top-left (100, 200, 500, 900).
    assertArrayEquals(
        new int[] {100, 200, 500, 900},
        Viewer.mapOrientedBoundsToRaw(100, 200, 500, 900, 3000, 4000, ExifInterface.ORIENTATION_NORMAL));
    assertArrayEquals(
        new int[] {2500, 200, 2900, 900},
        Viewer.mapOrientedBoundsToRaw(
            100, 200, 500, 900, 3000, 4000, ExifInterface.ORIENTATION_FLIP_HORIZONTAL));
    assertArrayEquals(
        new int[] {2500, 3100, 2900, 3800},
        Viewer.mapOrientedBoundsToRaw(
            100, 200, 500, 900, 3000, 4000, ExifInterface.ORIENTATION_ROTATE_180));
    assertArrayEquals(
        new int[] {100, 3100, 500, 3800},
        Viewer.mapOrientedBoundsToRaw(
            100, 200, 500, 900, 3000, 4000, ExifInterface.ORIENTATION_FLIP_VERTICAL));
    assertArrayEquals(
        new int[] {200, 100, 900, 500},
        Viewer.mapOrientedBoundsToRaw(
            100, 200, 500, 900, 3000, 4000, ExifInterface.ORIENTATION_TRANSPOSE));
    // 90 deg CW: raw is 4000x3000; display (100..500, 200..900) maps to raw (200..900, 2500..2900).
    assertArrayEquals(
        new int[] {200, 2500, 900, 2900},
        Viewer.mapOrientedBoundsToRaw(
            100, 200, 500, 900, 3000, 4000, ExifInterface.ORIENTATION_ROTATE_90));
    assertArrayEquals(
        new int[] {3100, 2500, 3800, 2900},
        Viewer.mapOrientedBoundsToRaw(
            100, 200, 500, 900, 3000, 4000, ExifInterface.ORIENTATION_TRANSVERSE));
    // 270 deg CCW: raw is 4000x3000; display (100..500, 200..900) maps to raw (3100..3800, 100..500).
    assertArrayEquals(
        new int[] {3100, 100, 3800, 500},
        Viewer.mapOrientedBoundsToRaw(
            100, 200, 500, 900, 3000, 4000, ExifInterface.ORIENTATION_ROTATE_270));
  }

  @Test
  public void zoomImageMultiTileCoverageHandlesStripsAndRejectsGaps() {
    float[][] verticalStrips = {
      {0f, 0.0f, 1f, 0.20f},
      {0f, 0.18f, 1f, 0.40f},
      {0f, 0.39f, 1f, 0.60f}
    };
    assertTrue(ZoomImage.boundsCover(0f, 0.05f, 1f, 0.15f, verticalStrips, 3));
    assertTrue(ZoomImage.boundsCover(0f, 0.10f, 1f, 0.35f, verticalStrips, 3));
    assertTrue(ZoomImage.boundsCover(0f, 0.15f, 1f, 0.55f, verticalStrips, 3));
    assertFalse(ZoomImage.boundsCover(0f, 0.15f, 1f, 0.65f, verticalStrips, 3));

    // Gap between 0.20 and 0.25 must not report covered.
    float[][] gapped = {
      {0f, 0.0f, 1f, 0.20f},
      {0f, 0.25f, 1f, 0.50f}
    };
    assertFalse(ZoomImage.boundsCover(0f, 0.10f, 1f, 0.35f, gapped, 2));

    // Horizontal panorama strips.
    float[][] horizontalStrips = {
      {0.0f, 0f, 0.30f, 1f},
      {0.28f, 0f, 0.60f, 1f}
    };
    assertTrue(ZoomImage.boundsCover(0.10f, 0f, 0.55f, 1f, horizontalStrips, 2));
    assertFalse(ZoomImage.boundsCover(0.10f, 0f, 0.65f, 1f, horizontalStrips, 2));
  }

  @Test
  public void jxlCacheReuseAndFastPreviewThresholds() {
    assertTrue(Viewer.canReuseCachedJxl(1, 0));
    assertTrue(Viewer.canReuseCachedJxl(1, 1));
    assertFalse(Viewer.canReuseCachedJxl(2, 0));

    // Cold open (cachedMaxEdge == 0): always request LF preview regardless of file size.
    assertTrue(Viewer.shouldRequestJxlFastPreview(0, 4000, 3240));
    assertTrue(Viewer.shouldRequestJxlFastPreview(0, 1200, 3240));
    // Grid thumbnail (256px) on a 4000px JXL -> LF (~500px) is meaningfully sharper, so upgrade.
    assertTrue(Viewer.shouldRequestJxlFastPreview(256, 4000, 3240));
    // Small JXL (800px -> LF 100px) already has 256px grid thumbnail -> skip downgrade.
    assertFalse(Viewer.shouldRequestJxlFastPreview(256, 800, 3240));
    // Already have a large preview (~1800px) on 4000px JXL -> skip LF.
    assertFalse(Viewer.shouldRequestJxlFastPreview(1800, 4000, 3240));
    assertFalse(Viewer.shouldRequestJxlFastPreview(0, 0, 3240));
  }

  @Test
  public void detailRegionBoundsRespectsInteractivePinchAndNormalVsExtremeBudgets() {
    int[] normal =
        Viewer.computeDetailRegionBounds(0.35f, 0.35f, 0.65f, 0.65f, 4000, 3000, 1f, 0f, 0f, false);
    int[] pinch =
        Viewer.computeDetailRegionBounds(0.35f, 0.35f, 0.65f, 0.65f, 4000, 3000, 1f, 0f, 0f, true);
    int normalW = normal[2] - normal[0];
    int normalH = normal[3] - normal[1];
    int pinchW = pinch[2] - pinch[0];
    int pinchH = pinch[3] - pinch[1];
    assertTrue("Pinch margin should be tighter than settled normal margin", pinchW < normalW);
    assertTrue("Pinch margin should be tighter than settled normal margin", pinchH < normalH);
    assertTrue((long) normalW * normalH <= 3_600_000L);
    assertTrue((long) pinchW * pinchH <= 2_400_000L);

    int[] extreme =
        Viewer.computeDetailRegionBounds(
            0f, 0.40f, 1f, 0.44f, 1272, 61826, 1f, 0f, 1f, false);
    int visExtH = Math.round(61826 * 0.04f);
    int extH = extreme[3] - extreme[1];
    assertTrue("Extreme tall strip expands downward aggressively", extH > Math.round(visExtH * 1.35f));
    assertTrue((long) (extreme[2] - extreme[0]) * extH <= 4_500_000L);

    int[] visibleFirst =
        Viewer.computeDetailRegionBounds(
            0f, 0.40f, 1f, 0.44f, 1272, 61826, 1f, 0f, 1f, true);
    int tightH = visibleFirst[3] - visibleFirst[1];
    assertTrue("Visible-first bounds stay tight around the screen", tightH <= Math.round(visExtH * 1.15f));
    assertTrue("Visible-first bounds never shrink below visible area", tightH >= visExtH);
  }

  @Test
  public void lookaheadViewportExtendsAheadInScrollDirection() {
    float[] down = Viewer.computeLookaheadViewport(0f, 0.40f, 1f, 0.44f, 0f, 1f, 1272, 61826);
    assertEquals(0.40f, down[1], 1e-6f);
    assertEquals(0.58f, down[3], 1e-6f);

    float[] up = Viewer.computeLookaheadViewport(0f, 0.40f, 1f, 0.44f, 0f, -1f, 1272, 61826);
    assertEquals(0.26f, up[1], 1e-6f);
    assertEquals(0.44f, up[3], 1e-6f);

    float[] normalDown = Viewer.computeLookaheadViewport(0.2f, 0.40f, 0.8f, 0.50f, 0f, 1f, 4000, 3000);
    assertEquals(0.40f, normalDown[1], 1e-6f);
    assertEquals(0.60f, normalDown[3], 1e-6f);

    float[] idle = Viewer.computeLookaheadViewport(0f, 0.40f, 1f, 0.44f, 0f, 0f, 1272, 61826);
    assertTrue(idle[1] < 0.40f && idle[3] > 0.44f);
  }

  @Test
  public void motionPhotoCandidateAndXmpDetection() {
    assertTrue(Viewer.isJpegCandidateForMotion(false, false, "image/jpeg", "IMG_001.jpg"));
    assertTrue(Viewer.isJpegCandidateForMotion(false, false, "image/JPEG", "IMG_001.heic"));
    assertTrue(Viewer.isJpegCandidateForMotion(false, false, "", "IMG_001.JPEG"));
    assertFalse(Viewer.isJpegCandidateForMotion(true, false, "image/jpeg", "clip.mp4"));
    assertFalse(Viewer.isJpegCandidateForMotion(false, true, "image/jpeg", "IMG_001.jxl"));
    assertFalse(Viewer.isJpegCandidateForMotion(false, false, "image/png", "IMG_001.png"));
    assertFalse(Viewer.isJpegCandidateForMotion(false, false, "image/webp", "IMG_001.webp"));

    assertFalse(Viewer.hasMotionPhotoXmp(null));
    assertFalse(Viewer.hasMotionPhotoXmp(new byte[0]));
    assertFalse(
        Viewer.hasMotionPhotoXmp(
            "<x:xmpmeta><rdf:Description GCamera:MotionPhoto=\"0\"/></x:xmpmeta>"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    assertTrue(
        Viewer.hasMotionPhotoXmp(
            "<x:xmpmeta><rdf:Description GCamera:MotionPhoto=\"1\"/></x:xmpmeta>"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    assertTrue(
        Viewer.hasMotionPhotoXmp(
            "<x:xmpmeta><rdf:Description GCamera:MicroVideo='1'/></x:xmpmeta>"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    assertTrue(
        Viewer.hasMotionPhotoXmp(
            "<GCamera:MotionPhoto>1</GCamera:MotionPhoto>"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    assertTrue(
        Viewer.hasMotionPhotoXmp(
            "<GCamera:MicroVideo>1</GCamera:MicroVideo>"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    assertTrue(
        Viewer.hasMotionPhotoXmp(
            "<Item>MotionPhoto</Item>".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }

  @Test
  public void motionButtonHoldAndPageFadeRules() {
    // Hold only when swiping from a visible Live Photo to an unprobed JPEG outside Trash/opening.
    assertTrue(Viewer.shouldHoldMotionButtonDuringProbe(true, false, false, true, null, false));
    assertFalse(
        Viewer.shouldHoldMotionButtonDuringProbe(true, false, false, true, Boolean.FALSE, false));
    assertFalse(
        Viewer.shouldHoldMotionButtonDuringProbe(true, false, false, true, Boolean.TRUE, false));
    assertFalse(Viewer.shouldHoldMotionButtonDuringProbe(true, false, false, true, null, true));
    assertFalse(Viewer.shouldHoldMotionButtonDuringProbe(true, false, false, false, null, false));
    assertFalse(Viewer.shouldHoldMotionButtonDuringProbe(false, false, false, true, null, false));
    assertFalse(Viewer.shouldHoldMotionButtonDuringProbe(true, true, false, true, null, false));
    assertFalse(Viewer.shouldHoldMotionButtonDuringProbe(true, false, true, true, null, false));

    // Page-fade stays visible for Live Photo -> Live Photo or unprobed JPEG; fades for known
    // non-live JPEG, PNG/JXL, or video.
    assertFalse(Viewer.shouldFadeMotionOnPage(true, false, false, true, false, Boolean.TRUE));
    assertFalse(Viewer.shouldFadeMotionOnPage(true, false, false, false, true, Boolean.TRUE));
    assertFalse(Viewer.shouldFadeMotionOnPage(true, false, false, false, true, null));
    assertTrue(Viewer.shouldFadeMotionOnPage(true, false, false, false, true, Boolean.FALSE));
    assertTrue(Viewer.shouldFadeMotionOnPage(true, false, false, false, false, Boolean.FALSE));
    assertTrue(Viewer.shouldFadeMotionOnPage(true, false, true, false, false, Boolean.FALSE));
    assertFalse(Viewer.shouldFadeMotionOnPage(false, false, true, false, false, Boolean.FALSE));
    assertFalse(Viewer.shouldFadeMotionOnPage(true, true, true, false, false, Boolean.FALSE));
  }

  @Test
  public void motionPillTransitionDurationAndScalePulse() {
    assertEquals(0, Viewer.motionPillTransitionDuration(190, false, true, 0f, 1f));
    assertEquals(0, Viewer.motionPillTransitionDuration(0, true, true, 0f, 1f));
    assertEquals(0, Viewer.motionPillTransitionDuration(190, true, false, 1f, 1f));
    assertEquals(190, Viewer.motionPillTransitionDuration(190, true, true, 0f, 1f));
    // Mid-reversal keeps duration proportional to remaining distance with a 90ms floor.
    int half = Viewer.motionPillTransitionDuration(190, true, true, 0.5f, 0f);
    assertEquals(95, half);
    int tiny = Viewer.motionPillTransitionDuration(190, true, true, 0.1f, 0f);
    assertEquals(90, tiny);
    // Re-settling from an interrupted fraction even if stateChanged is false still animates.
    assertTrue(Viewer.motionPillTransitionDuration(190, true, false, 0.6f, 0f) >= 90);

    assertEquals(1f, Viewer.motionPillScalePulse(0f), 1e-6f);
    assertEquals(0.95f, Viewer.motionPillScalePulse(0.5f), 1e-6f);
    assertEquals(1f, Viewer.motionPillScalePulse(1f), 1e-6f);
    assertEquals(1f, Viewer.motionPillScalePulse(-0.5f), 1e-6f);
    assertEquals(1f, Viewer.motionPillScalePulse(1.5f), 1e-6f);
  }

  @Test
  public void scrollHandleSkipsGestureExclusionDuringFlingUnlessForced() {
    assertTrue(
        ScrollHandle.shouldUpdateExclusionDuringScroll(
            false, false, androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE));
    assertTrue(
        ScrollHandle.shouldUpdateExclusionDuringScroll(
            false, false, androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING));
    assertFalse(
        ScrollHandle.shouldUpdateExclusionDuringScroll(
            false, false, androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING));
    assertFalse(
        ScrollHandle.shouldUpdateExclusionDuringScroll(
            false, true, androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE));
    assertTrue(
        ScrollHandle.shouldUpdateExclusionDuringScroll(
            true, false, androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING));
    assertTrue(
        ScrollHandle.shouldUpdateExclusionDuringScroll(
            true, true, androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING));
  }

  @Test
  public void pickAlignedStripRegionSelectsFirstUncoveredStrip() {
    // 1272x61826 with 2048-row strips: 0.72*61826=44514 -> strip 21 (43008..45056);
    // 0.77*61826=47606 -> strip 23 (47104..49152).
    int[] first = Viewer.pickAlignedStripBounds(0.72f, 0.77f, 1272, 61826, 2048, s -> false);
    assertNotNull(first);
    assertArrayEquals(new int[] {0, 21 * 2048, 1272, 22 * 2048}, first);

    // If strip 21 is covered, pick strip 22 next.
    int[] second = Viewer.pickAlignedStripBounds(0.72f, 0.77f, 1272, 61826, 2048, s -> s == 21);
    assertNotNull(second);
    assertArrayEquals(new int[] {0, 22 * 2048, 1272, 23 * 2048}, second);

    // When all strips intersecting vis are covered, return null.
    assertNull(Viewer.pickAlignedStripBounds(0.72f, 0.77f, 1272, 61826, 2048, s -> true));
  }
}
