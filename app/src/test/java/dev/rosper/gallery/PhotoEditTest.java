package dev.rosper.gallery;

import static org.junit.Assert.*;

import org.junit.Test;

public class PhotoEditTest {
  @Test
  public void hasEditsResetCopyAndEqualsTrackAllParameters() {
    PhotoEdit edit = new PhotoEdit();
    assertFalse(edit.hasEdits());
    assertTrue(edit.equalsEdit(edit.copy()));

    edit.exposure = 0.2f;
    assertTrue(edit.hasColorEdits());
    assertTrue(edit.hasEdits());
    assertFalse(edit.equalsEdit(new PhotoEdit()));
    edit.reset();
    assertFalse(edit.hasEdits());

    edit.tint = -0.3f;
    assertTrue(edit.hasColorEdits());
    edit.reset();

    edit.fade = 0.4f;
    assertTrue(edit.hasColorEdits());
    edit.reset();

    edit.vignette = 0.5f;
    assertTrue(edit.hasVignette());
    assertTrue(edit.hasEdits());
    edit.reset();

    edit.straightenDegrees = 3.5f;
    assertTrue(edit.hasCropOrOrientationEdits());
    assertTrue(edit.hasEdits());
    edit.reset();

    edit.flipVertical = true;
    assertTrue(edit.hasCropOrOrientationEdits());
    edit.reset();

    edit.cropLeft = 0.1f;
    assertTrue(edit.hasCropOrOrientationEdits());
    assertTrue(edit.hasEdits());
    edit.reset();

    edit.filter = PhotoEdit.Filter.VIVID;
    edit.filterStrength = 0.6f;
    assertTrue(edit.hasEdits());
    PhotoEdit copy = edit.copy();
    assertTrue(copy.equalsEdit(edit));
    edit.reset();
    assertFalse(edit.hasEdits());
  }

  @Test
  public void rotate90AndFlipsTransformCropAndStraightenAccurately() {
    PhotoEdit edit = new PhotoEdit();
    edit.cropLeft = 0f;
    edit.cropTop = 0f;
    edit.cropRight = 1f;
    edit.cropBottom = 0.5f; // top half
    edit.straightenDegrees = 5f;

    edit.rotate90();
    assertEquals(90, edit.rotationDegrees);
    assertEquals(0.5f, edit.cropLeft, 0.001f);
    assertEquals(0f, edit.cropTop, 0.001f);
    assertEquals(1f, edit.cropRight, 0.001f);
    assertEquals(1f, edit.cropBottom, 0.001f);

    edit.toggleFlipHorizontal();
    assertTrue(edit.flipHorizontal);
    assertEquals(-5f, edit.straightenDegrees, 0.001f);
    assertEquals(0f, edit.cropLeft, 0.001f);
    assertEquals(0f, edit.cropTop, 0.001f);
    assertEquals(0.5f, edit.cropRight, 0.001f);
    assertEquals(1f, edit.cropBottom, 0.001f);

    edit.toggleFlipVertical();
    assertTrue(edit.flipVertical);
    assertEquals(5f, edit.straightenDegrees, 0.001f);
    assertEquals(0f, edit.cropLeft, 0.001f);
    assertEquals(0f, edit.cropTop, 0.001f);
    assertEquals(0.5f, edit.cropRight, 0.001f);
    assertEquals(1f, edit.cropBottom, 0.001f);

    PhotoEdit vert = new PhotoEdit();
    vert.cropTop = 0f;
    vert.cropBottom = 0.25f;
    vert.toggleFlipVertical();
    assertEquals(0.75f, vert.cropTop, 0.001f);
    assertEquals(1f, vert.cropBottom, 0.001f);
  }

  @Test
  public void straightenScaleGuaranteesCornerCoverageAndSymmetry() {
    assertEquals(1f, PhotoEdit.straightenScale(1600f, 900f, 0f), 0.0001f);
    // 45 deg on a square requires sqrt(2) scale to eliminate black corners.
    assertEquals((float) Math.sqrt(2.0), PhotoEdit.straightenScale(1000f, 1000f, 45f), 0.0001f);
    float pos = PhotoEdit.straightenScale(1600f, 900f, 12.5f);
    float neg = PhotoEdit.straightenScale(1600f, 900f, -12.5f);
    assertTrue(pos > 1f);
    assertEquals(pos, neg, 0.0001f);
  }

  @Test
  public void clampCropRectEnforcesBoundsAndMinimumSpan() {
    float[] rect = PhotoEdit.clampCropRect(-0.2f, 0.96f, 0.01f, 1.4f, 0.08f);
    assertTrue(rect[0] >= 0f);
    assertTrue(rect[1] >= 0f);
    assertTrue(rect[2] <= 1f);
    assertTrue(rect[3] <= 1f);
    assertTrue(rect[2] - rect[0] >= 0.08f - 0.0001f);
    assertTrue(rect[3] - rect[1] >= 0.08f - 0.0001f);
  }

  @Test
  public void fitAspectCropCentersTargetAspectInsideOrientedPhoto() {
    // 4:3 photo cropped to 1:1 -> normalized width 0.75 centered in [0.125, 0.875]
    float[] square = PhotoEdit.fitAspectCrop(4f / 3f, 1f);
    assertEquals(0.125f, square[0], 0.001f);
    assertEquals(0f, square[1], 0.001f);
    assertEquals(0.875f, square[2], 0.001f);
    assertEquals(1f, square[3], 0.001f);

    // 4:3 photo cropped to 16:9 -> full width [0, 1], height (4/3)/(16/9) = 0.75 centered
    float[] wide = PhotoEdit.fitAspectCrop(4f / 3f, 16f / 9f);
    assertEquals(0f, wide[0], 0.001f);
    assertEquals(0.125f, wide[1], 0.001f);
    assertEquals(1f, wide[2], 0.001f);
    assertEquals(0.875f, wide[3], 0.001f);
  }

  @Test
  public void filterMatrixInterpolatesStrengthFromIdentityToFull() {
    float[] zero = PhotoEdit.filterMatrixValues(PhotoEdit.Filter.SEPIA, 0f);
    float[] half = PhotoEdit.filterMatrixValues(PhotoEdit.Filter.SEPIA, 0.5f);
    float[] full = PhotoEdit.filterMatrixValues(PhotoEdit.Filter.SEPIA, 1f);
    assertEquals(1f, zero[0], 0.0001f);
    assertEquals(0f, zero[1], 0.0001f);
    assertEquals((zero[0] + full[0]) * 0.5f, half[0], 0.0001f);
    assertEquals((zero[1] + full[1]) * 0.5f, half[1], 0.0001f);
  }

  @Test
  public void computeAutoEnhanceAdaptsToDarkAndFlatHistograms() {
    int[] dark = new int[256];
    dark[40] = 1000;
    float[] darkOut = PhotoEdit.computeAutoEnhance(dark, 1000);
    assertTrue(darkOut[0] > 0f); // boosts exposure
    assertTrue(darkOut[1] > 0f); // boosts brightness
    assertTrue(darkOut[2] > 0f); // boosts contrast for narrow histogram

    int[] bright = new int[256];
    bright[220] = 1000;
    float[] brightOut = PhotoEdit.computeAutoEnhance(bright, 1000);
    assertTrue(brightOut[0] < 0f); // recovers highlights
  }

  @Test
  public void buildColorMatrixCoversExposureTintFadeAndBw() {
    PhotoEdit clean = new PhotoEdit();
    float[] id = clean.buildColorMatrixValues();
    assertEquals(20, id.length);
    for (int r = 0; r < 4; r++) {
      for (int c = 0; c < 5; c++) {
        assertEquals(r == c ? 1f : 0f, id[r * 5 + c], 0.0001f);
      }
    }

    PhotoEdit bw = new PhotoEdit();
    bw.filter = PhotoEdit.Filter.BW;
    float[] m = bw.buildColorMatrixValues();
    // Equal RGB coefficients per column ensure pure gray output regardless of hue.
    assertEquals(m[0], m[5], 0.001f);
    assertEquals(m[5], m[10], 0.001f);
    assertEquals(m[1], m[6], 0.001f);
    assertEquals(m[6], m[11], 0.001f);

    PhotoEdit fadeEdit = new PhotoEdit();
    fadeEdit.fade = 0.5f;
    float[] fm = fadeEdit.buildColorMatrixValues();
    assertTrue(fm[0] < 1f);
    assertTrue(fm[4] > 0f);

    PhotoEdit expEdit = new PhotoEdit();
    expEdit.exposure = 1f;
    expEdit.tint = 0.5f;
    float[] em = expEdit.buildColorMatrixValues();
    assertTrue(em[0] > 2f);
    assertTrue(em[0] > em[6]); // positive magenta tint lowers green relative to red
  }

  @Test
  public void editedFileNameStripsExtensionAndSanitizes() {
    assertEquals("IMG_001_edited_1700000000.jpg", PhotoEdit.editedFileName("IMG_001.heic", 1700000000L));
    assertEquals("vacation_edited_42.jpg", PhotoEdit.editedFileName("path/to/vacation_edited.jpg", 42L));
    assertEquals("photo_edited_7.jpg", PhotoEdit.editedFileName("///", 7L));
  }

  private static float[] screenRotate90(float[] p) {
    return new float[] {1f - p[1], p[0]};
  }

  private static float[] screenFlipH(float[] p) {
    return new float[] {1f - p[0], p[1]};
  }

  private static float[] screenFlipV(float[] p) {
    return new float[] {p[0], 1f - p[1]};
  }

  private static void assertPointInsideCrop(PhotoEdit edit, float[] p) {
    assertTrue("x=" + p[0] + " < cropLeft=" + edit.cropLeft, p[0] >= edit.cropLeft - 0.0001f);
    assertTrue("x=" + p[0] + " > cropRight=" + edit.cropRight, p[0] <= edit.cropRight + 0.0001f);
    assertTrue("y=" + p[1] + " < cropTop=" + edit.cropTop, p[1] >= edit.cropTop - 0.0001f);
    assertTrue("y=" + p[1] + " > cropBottom=" + edit.cropBottom, p[1] <= edit.cropBottom + 0.0001f);
  }

  @Test
  public void flipThenRotate90MatchesScreenSpaceCompositionAndCropAlignment() {
    // Source landmark in top-left quadrant: (u=0.2, v=0.1)
    float u = 0.2f;
    float v = 0.1f;

    // Case 1: FlipH -> crop around landmark -> Rotate90
    PhotoEdit e1 = new PhotoEdit();
    float[] expected1 = {u, v};
    e1.toggleFlipHorizontal();
    expected1 = screenFlipH(expected1); // (0.8, 0.1)
    // Crop top-right quadrant framing (0.8, 0.1)
    e1.cropLeft = 0.5f;
    e1.cropTop = 0f;
    e1.cropRight = 1f;
    e1.cropBottom = 0.5f;
    assertPointInsideCrop(e1, e1.mapSourcePointToOriented(u, v));

    e1.rotate90();
    expected1 = screenRotate90(expected1); // (0.9, 0.8) -> bottom-right
    assertEquals(90, e1.rotationDegrees);
    assertFalse(e1.flipHorizontal);
    assertTrue(e1.flipVertical);
    float[] mapped1 = e1.mapSourcePointToOriented(u, v);
    assertEquals(expected1[0], mapped1[0], 0.0001f);
    assertEquals(expected1[1], mapped1[1], 0.0001f);
    assertPointInsideCrop(e1, mapped1);

    // Case 2: FlipV -> crop around landmark -> Rotate90
    PhotoEdit e2 = new PhotoEdit();
    float[] expected2 = {u, v};
    e2.toggleFlipVertical();
    expected2 = screenFlipV(expected2); // (0.2, 0.9)
    e2.cropLeft = 0f;
    e2.cropTop = 0.5f;
    e2.cropRight = 0.5f;
    e2.cropBottom = 1f;
    assertPointInsideCrop(e2, e2.mapSourcePointToOriented(u, v));

    e2.rotate90();
    expected2 = screenRotate90(expected2); // (0.1, 0.2) -> top-left
    assertEquals(90, e2.rotationDegrees);
    assertTrue(e2.flipHorizontal);
    assertFalse(e2.flipVertical);
    float[] mapped2 = e2.mapSourcePointToOriented(u, v);
    assertEquals(expected2[0], mapped2[0], 0.0001f);
    assertEquals(expected2[1], mapped2[1], 0.0001f);
    assertPointInsideCrop(e2, mapped2);

    // Case 3: Rotate90 -> FlipH -> Rotate90
    PhotoEdit e3 = new PhotoEdit();
    float[] expected3 = {u, v};
    e3.cropLeft = 0f;
    e3.cropTop = 0f;
    e3.cropRight = 0.4f;
    e3.cropBottom = 0.3f;
    e3.rotate90();
    expected3 = screenRotate90(expected3);
    e3.toggleFlipHorizontal();
    expected3 = screenFlipH(expected3);
    e3.rotate90();
    expected3 = screenRotate90(expected3);
    assertEquals(180, e3.rotationDegrees);
    assertFalse(e3.flipHorizontal);
    assertTrue(e3.flipVertical);
    float[] mapped3 = e3.mapSourcePointToOriented(u, v);
    assertEquals(expected3[0], mapped3[0], 0.0001f);
    assertEquals(expected3[1], mapped3[1], 0.0001f);
    assertPointInsideCrop(e3, mapped3);

    // Case 4: FlipH -> FlipV -> Rotate90 (both flips remain true after swap)
    PhotoEdit e4 = new PhotoEdit();
    float[] expected4 = {u, v};
    e4.toggleFlipHorizontal();
    expected4 = screenFlipH(expected4);
    e4.toggleFlipVertical();
    expected4 = screenFlipV(expected4);
    e4.rotate90();
    expected4 = screenRotate90(expected4);
    assertTrue(e4.flipHorizontal);
    assertTrue(e4.flipVertical);
    float[] mapped4 = e4.mapSourcePointToOriented(u, v);
    assertEquals(expected4[0], mapped4[0], 0.0001f);
    assertEquals(expected4[1], mapped4[1], 0.0001f);
  }

  @Test
  public void wideGamutExportColorSpaceAndAlphaBackgroundHelpers() {
    // Wide-gamut non-HDR RGB spaces with parametric gamma transfer are preserved.
    assertTrue(
        PhotoEdit.isSafeExportRgbColorSpace(true, true, 2.4, 0f, 1f, "Display P3"));
    assertTrue(
        PhotoEdit.isSafeExportRgbColorSpace(true, true, 2.2, 0f, 1f, "Adobe RGB (1998)"));
    assertTrue(
        PhotoEdit.isSafeExportRgbColorSpace(
            true, true, 2.6, 0f, 1f, "SMPTE RP 431-2-2007 DCI (P3)"));
    assertTrue(
        PhotoEdit.isSafeExportRgbColorSpace(true, true, 1.8, 0f, 1f, "ROMM RGB ISO 22028-2:2013"));
    assertTrue(
        PhotoEdit.isSafeExportRgbColorSpace(true, true, 2.222, 0f, 1f, "Rec. ITU-R BT.2020-1"));

    // Non-RGB, missing parametric transfer (PQ/HLG), linear, or extended-range spaces fall back to sRGB.
    assertFalse(PhotoEdit.isSafeExportRgbColorSpace(false, true, 2.4, 0f, 1f, "CIE Lab"));
    assertFalse(
        PhotoEdit.isSafeExportRgbColorSpace(
            true, false, Double.NaN, 0f, 1f, "Perceptual Quantizer encoding"));
    assertFalse(
        PhotoEdit.isSafeExportRgbColorSpace(
            true, false, Double.NaN, 0f, 1f, "Hybrid Log Gamma encoding"));
    assertFalse(
        PhotoEdit.isSafeExportRgbColorSpace(
            true, true, 2.4, -0.5f, 7.499f, "scRGB-nl IEC 61966-2-2:2003"));
    assertFalse(
        PhotoEdit.isSafeExportRgbColorSpace(
            true, true, 1.0, 0f, 1f, "sRGB IEC61966-2.1 (Linear)"));
    assertFalse(
        PhotoEdit.isSafeExportRgbColorSpace(true, true, 2.4, 0f, 1f, "BT2020_PQ"));
    assertFalse(
        PhotoEdit.isSafeExportRgbColorSpace(true, true, 2.4, 0f, 1f, "BT2020_HLG"));

    assertTrue(PhotoEdit.shouldFillOpaqueBackground(true));
    assertFalse(PhotoEdit.shouldFillOpaqueBackground(false));

    int[] unchanged = PhotoEdit.exportSourceDimensions(4000, 3000, PhotoEdit.MAX_EXPORT_EDGE);
    assertArrayEquals(new int[] {4000, 3000}, unchanged);
    int[] capped = PhotoEdit.exportSourceDimensions(8000, 6000, PhotoEdit.MAX_EXPORT_EDGE);
    assertArrayEquals(new int[] {4096, 3072}, capped);
  }

  @Test
  public void aspectLockedCornerDragProjectsBothDxAndDyOntoDiagonal() {
    // 4:3 image (orientedAspect = 4/3), 1:1 square target (normRatio = 0.75).
    // Start with a valid 1:1 crop: width = 0.375, height = 0.5 -> [0.1, 0.1, 0.475, 0.6].
    float oriented = 4f / 3f;
    float target = 1f;
    float normRatio = target / oriented; // 0.75

    // Pure vertical drag down on BR corner (dx = 0, dy = +0.2): must grow both width & height!
    float[] vertGrow =
        PhotoEdit.dragCropRect(
            0.1f, 0.1f, 0.475f, 0.6f, PhotoEdit.HANDLE_BR, 0f, 0.2f, oriented, target, 0.08f);
    assertEquals(0.1f, vertGrow[0], 0.0001f); // anchor X fixed
    assertEquals(0.1f, vertGrow[1], 0.0001f); // anchor Y fixed
    assertTrue("pure dy must grow width", vertGrow[2] > 0.475f + 0.05f);
    assertTrue("pure dy must grow height", vertGrow[3] > 0.6f + 0.05f);
    assertEquals(normRatio, (vertGrow[2] - vertGrow[0]) / (vertGrow[3] - vertGrow[1]), 0.001f);

    // Pure horizontal drag right on BR corner (dx = +0.15, dy = 0): must also grow both axes.
    float[] horizGrow =
        PhotoEdit.dragCropRect(
            0.1f, 0.1f, 0.475f, 0.6f, PhotoEdit.HANDLE_BR, 0.15f, 0f, oriented, target, 0.08f);
    assertEquals(0.1f, horizGrow[0], 0.0001f);
    assertEquals(0.1f, horizGrow[1], 0.0001f);
    assertTrue("pure dx must grow width", horizGrow[2] > 0.475f + 0.05f);
    assertTrue("pure dx must grow height", horizGrow[3] > 0.6f + 0.05f);
    assertEquals(normRatio, (horizGrow[2] - horizGrow[0]) / (horizGrow[3] - horizGrow[1]), 0.001f);

    // Exact diagonal drag (dx = 0.15, dy = 0.20, since dx/dy = 0.75 = normRatio) tracks 1:1.
    float[] diagGrow =
        PhotoEdit.dragCropRect(
            0.1f, 0.1f, 0.475f, 0.6f, PhotoEdit.HANDLE_BR, 0.15f, 0.2f, oriented, target, 0.08f);
    assertEquals(0.625f, diagGrow[2], 0.0001f);
    assertEquals(0.8f, diagGrow[3], 0.0001f);
    assertEquals(normRatio, (diagGrow[2] - diagGrow[0]) / (diagGrow[3] - diagGrow[1]), 0.001f);

    // TL corner drag upward-left keeps BR anchor fixed and preserves aspect.
    float[] tlGrow =
        PhotoEdit.dragCropRect(
            0.3f, 0.3f, 0.675f, 0.8f, PhotoEdit.HANDLE_TL, 0f, -0.2f, oriented, target, 0.08f);
    assertEquals(0.675f, tlGrow[2], 0.0001f);
    assertEquals(0.8f, tlGrow[3], 0.0001f);
    assertTrue(tlGrow[0] < 0.3f);
    assertTrue(tlGrow[1] < 0.3f);
    assertEquals(normRatio, (tlGrow[2] - tlGrow[0]) / (tlGrow[3] - tlGrow[1]), 0.001f);
  }

  @Test
  public void aspectLockedEdgeDragShiftsOppositePerpendicularEdgeWhenTouchingBorder() {
    // 1:1 image, 1:1 target -> normRatio = 1.0.
    // Crop touches top edge (t = 0) with plenty of room below [0.5, 1.0].
    float[] rightExpandTopPinned =
        PhotoEdit.dragCropRect(
            0.25f, 0f, 0.75f, 0.5f, PhotoEdit.HANDLE_RIGHT, 0.2f, 0f, 1f, 1f, 0.08f);
    assertEquals(0.25f, rightExpandTopPinned[0], 0.0001f); // left anchor fixed
    assertEquals(0.95f, rightExpandTopPinned[2], 0.0001f); // expanded to width 0.7
    assertEquals(0f, rightExpandTopPinned[1], 0.0001f); // top stays pinned at 0
    assertEquals(0.7f, rightExpandTopPinned[3], 0.0001f); // bottom shifts down from 0.5 to 0.7!

    // Crop touches bottom edge (b = 1) with room above [0.0, 0.5]; drag LEFT outward.
    float[] leftExpandBottomPinned =
        PhotoEdit.dragCropRect(
            0.25f, 0.5f, 0.75f, 1f, PhotoEdit.HANDLE_LEFT, -0.2f, 0f, 1f, 1f, 0.08f);
    assertEquals(0.05f, leftExpandBottomPinned[0], 0.0001f);
    assertEquals(0.75f, leftExpandBottomPinned[2], 0.0001f); // right anchor fixed
    assertEquals(0.3f, leftExpandBottomPinned[1], 0.0001f); // top shifts up from 0.5 to 0.3!
    assertEquals(1f, leftExpandBottomPinned[3], 0.0001f); // bottom stays pinned at 1

    // Crop touches left edge (l = 0) with room right [0.5, 1.0]; drag BOTTOM outward.
    float[] bottomExpandLeftPinned =
        PhotoEdit.dragCropRect(
            0f, 0.25f, 0.5f, 0.75f, PhotoEdit.HANDLE_BOTTOM, 0f, 0.2f, 1f, 1f, 0.08f);
    assertEquals(0f, bottomExpandLeftPinned[0], 0.0001f); // left stays pinned at 0
    assertEquals(0.7f, bottomExpandLeftPinned[2], 0.0001f); // right shifts from 0.5 to 0.7!
    assertEquals(0.25f, bottomExpandLeftPinned[1], 0.0001f); // top anchor fixed
    assertEquals(0.95f, bottomExpandLeftPinned[3], 0.0001f);

    // Crop touches right edge (r = 1) with room left [0.0, 0.5]; drag TOP outward.
    float[] topExpandRightPinned =
        PhotoEdit.dragCropRect(
            0.5f, 0.25f, 1f, 0.75f, PhotoEdit.HANDLE_TOP, 0f, -0.2f, 1f, 1f, 0.08f);
    assertEquals(0.3f, topExpandRightPinned[0], 0.0001f); // left shifts from 0.5 to 0.3!
    assertEquals(1f, topExpandRightPinned[2], 0.0001f); // right stays pinned at 1
    assertEquals(0.05f, topExpandRightPinned[1], 0.0001f);
    assertEquals(0.75f, topExpandRightPinned[3], 0.0001f); // bottom anchor fixed

    // Non-square aspect (16:9 target on 4:3 image -> normRatio = 4/3): touch top edge and expand.
    float oriented = 4f / 3f;
    float target = 16f / 9f;
    float normRatio = target / oriented; // 4/3
    float[] wideExpand =
        PhotoEdit.dragCropRect(
            0.1f, 0f, 0.5f, 0.3f, PhotoEdit.HANDLE_RIGHT, 0.4f, 0f, oriented, target, 0.08f);
    assertEquals(0.1f, wideExpand[0], 0.0001f);
    assertEquals(0.9f, wideExpand[2], 0.0001f);
    assertEquals(0f, wideExpand[1], 0.0001f);
    assertEquals(0.8f / normRatio, wideExpand[3], 0.0005f);
  }

  @Test
  public void freeCropDragClampsWithoutPushingAnchoredOppositeEdge() {
    // Dragging LEFT past RIGHT in free mode must stop at right - minSize, not push RIGHT.
    float[] clamped =
        PhotoEdit.dragCropRect(
            0.2f, 0.2f, 0.6f, 0.8f, PhotoEdit.HANDLE_LEFT, 0.9f, 0f, 1f, 0f, 0.08f);
    assertEquals(0.52f, clamped[0], 0.0001f);
    assertEquals(0.6f, clamped[2], 0.0001f);

    // Move handle preserves crop span and clamps inside [0, 1].
    float[] moved =
        PhotoEdit.dragCropRect(
            0.2f, 0.3f, 0.5f, 0.7f, PhotoEdit.HANDLE_MOVE, 0.8f, -0.5f, 1f, 0f, 0.08f);
    assertEquals(0.7f, moved[0], 0.0001f);
    assertEquals(0f, moved[1], 0.0001f);
    assertEquals(1f, moved[2], 0.0001f);
    assertEquals(0.4f, moved[3], 0.0001f);
  }

  @Test
  public void markupStrokesTrackEditsDeepCopyEqualsAndReset() {
    PhotoEdit edit = new PhotoEdit();
    assertFalse(edit.hasMarkup());
    assertFalse(edit.hasEdits());

    PhotoEdit.Stroke s = new PhotoEdit.Stroke(0xFFC86A3B, 0.015f, new float[] {0.1f, 0.2f, 0.4f, 0.6f});
    edit.strokes.add(s);
    assertTrue(edit.hasMarkup());
    assertTrue(edit.hasEdits());
    assertFalse(edit.equalsEdit(new PhotoEdit()));

    PhotoEdit copy = edit.copy();
    assertTrue(copy.equalsEdit(edit));
    // Deep copy isolation: mutating copy's stroke list or array must not mutate original.
    copy.strokes.get(0).points[0] = 0.9f;
    assertFalse(copy.equalsEdit(edit));
    assertEquals(0.1f, edit.strokes.get(0).points[0], 0.0001f);
    copy.strokes.clear();
    assertTrue(edit.hasMarkup());

    PhotoEdit restored = new PhotoEdit();
    restored.copyFrom(edit);
    assertTrue(restored.equalsEdit(edit));
    edit.reset();
    assertFalse(edit.hasMarkup());
    assertFalse(edit.hasEdits());
    assertTrue(restored.hasMarkup());
  }

  @Test
  public void markupStrokesTransformWithRotate90AndFlipsMatchingImageSpace() {
    float u = 0.2f;
    float v = 0.1f;
    PhotoEdit edit = new PhotoEdit();
    edit.strokes.add(new PhotoEdit.Stroke(0xFFFFFFFF, 0.01f, new float[] {u, v, 0.8f, 0.3f}));

    edit.rotate90();
    float[] mappedRot = edit.mapSourcePointToOriented(u, v);
    assertEquals(mappedRot[0], edit.strokes.get(0).points[0], 0.0001f);
    assertEquals(mappedRot[1], edit.strokes.get(0).points[1], 0.0001f);

    edit.toggleFlipHorizontal();
    float[] mappedFlipH = edit.mapSourcePointToOriented(u, v);
    assertEquals(mappedFlipH[0], edit.strokes.get(0).points[0], 0.0001f);
    assertEquals(mappedFlipH[1], edit.strokes.get(0).points[1], 0.0001f);

    edit.toggleFlipVertical();
    float[] mappedFlipV = edit.mapSourcePointToOriented(u, v);
    assertEquals(mappedFlipV[0], edit.strokes.get(0).points[0], 0.0001f);
    assertEquals(mappedFlipV[1], edit.strokes.get(0).points[1], 0.0001f);
  }

  @Test
  public void crossedZeroDetectsExactLandingAndSignChanges() {
    assertTrue(PhotoEdit.crossedZero(-5, 0));
    assertTrue(PhotoEdit.crossedZero(5, 0));
    assertTrue(PhotoEdit.crossedZero(-3, 4));
    assertTrue(PhotoEdit.crossedZero(3, -4));
    assertFalse(PhotoEdit.crossedZero(0, 0));
    assertFalse(PhotoEdit.crossedZero(0, 5));
    assertFalse(PhotoEdit.crossedZero(0, -5));
    assertFalse(PhotoEdit.crossedZero(2, 10));
    assertFalse(PhotoEdit.crossedZero(-10, -2));
  }

  @Test
  public void exportSourceDimensionsForBudgetPreservesTallAndHiResPhotos() {
    // 1272x24901 = 31.7 MP: stays 100% native under 48 MP budget (no 4096 px crush!).
    int[] tall =
        PhotoEdit.exportSourceDimensionsForBudget(
            1272, 24901, PhotoEdit.MAX_EXPORT_DIMENSION, 48_000_000L);
    assertArrayEquals(new int[] {1272, 24901}, tall);

    // 50 MP (8192x6144 = 50.3 MP): stays native under 52 MP, scales proportionally under 24 MP.
    int[] fiftyMpFull =
        PhotoEdit.exportSourceDimensionsForBudget(
            8192, 6144, PhotoEdit.MAX_EXPORT_DIMENSION, 52_000_000L);
    assertArrayEquals(new int[] {8192, 6144}, fiftyMpFull);
    int[] fiftyMpScaled =
        PhotoEdit.exportSourceDimensionsForBudget(
            8192, 6144, PhotoEdit.MAX_EXPORT_DIMENSION, 24_000_000L);
    assertTrue((long) fiftyMpScaled[0] * fiftyMpScaled[1] <= 24_050_000L);
    assertEquals(8192f / 6144f, (float) fiftyMpScaled[0] / fiftyMpScaled[1], 0.01f);

    // Exceeds MAX_EXPORT_DIMENSION: caps longest edge cleanly.
    int[] ultraTall =
        PhotoEdit.exportSourceDimensionsForBudget(
            1000, 80000, PhotoEdit.MAX_EXPORT_DIMENSION, 100_000_000L);
    assertEquals(PhotoEdit.MAX_EXPORT_DIMENSION, ultraTall[1]);
    assertEquals(Math.round(1000f * PhotoEdit.MAX_EXPORT_DIMENSION / 80000f), ultraTall[0]);
  }

  @Test
  public void computeExportOutputDimensionsCropsTallPhotoAtNativeResolution() {
    PhotoEdit edit = new PhotoEdit();
    edit.cropLeft = 0f;
    edit.cropRight = 1f;
    edit.cropTop = 0.10f;
    edit.cropBottom = 0.15f; // 5% slice of 1272x61826 = 1272x3091 native!
    int[] out =
        PhotoEdit.computeExportOutputDimensions(
            1272, 61826, edit, PhotoEdit.MAX_EXPORT_DIMENSION, 24_000_000L);
    assertArrayEquals(new int[] {1272, 3091}, out);

    // With 90-degree rotation, output axes swap cleanly.
    edit.rotate90();
    int[] rotated =
        PhotoEdit.computeExportOutputDimensions(
            1272, 61826, edit, PhotoEdit.MAX_EXPORT_DIMENSION, 24_000_000L);
    assertEquals(3091, rotated[0]);
    assertEquals(1272, rotated[1]);
  }

  @Test
  public void minCropSizeForLongestAxisAllowsFineCropsOnTallPhotos() {
    assertEquals(PhotoEdit.MIN_CROP_SIZE, PhotoEdit.minCropSizeForLongestAxis(1200), 0.0001f);
    assertEquals(PhotoEdit.MIN_CROP_SIZE, PhotoEdit.minCropSizeForLongestAxis(4000), 0.0001f);
    float tallMin = PhotoEdit.minCropSizeForLongestAxis(24901);
    assertTrue("tall photo min crop must be < 0.02, was " + tallMin, tallMin < 0.02f);
    assertTrue(tallMin >= 0.008f);
    float ultraTallMin = PhotoEdit.minCropSizeForLongestAxis(61826);
    assertEquals(0.008f, ultraTallMin, 0.0001f);

    // clampCropRect & dragCropRect respect sub-0.02 normalized minimum sizes.
    float[] clamped = PhotoEdit.clampCropRect(0.2f, 0.50f, 0.8f, 0.501f, 0.008f);
    assertEquals(0.008f, clamped[3] - clamped[1], 0.0001f);
  }

  @Test
  public void maxExportPixelsForHeapIsMonotonicAndClamped() {
    long tiny = PhotoEdit.maxExportPixelsForHeap(64L * 1024 * 1024, false);
    assertEquals(PhotoEdit.MIN_EXPORT_PIXEL_BUDGET, tiny);
    long huge = PhotoEdit.maxExportPixelsForHeap(4096L * 1024 * 1024, true);
    assertEquals(PhotoEdit.MAX_EXPORT_PIXEL_BUDGET, huge);
    long dual256 = PhotoEdit.maxExportPixelsForHeap(256L * 1024 * 1024, false);
    long single256 = PhotoEdit.maxExportPixelsForHeap(256L * 1024 * 1024, true);
    assertTrue(single256 > dual256);
    assertTrue(dual256 >= PhotoEdit.MIN_EXPORT_PIXEL_BUDGET);
    assertTrue(single256 <= PhotoEdit.MAX_EXPORT_PIXEL_BUDGET);
  }

  @Test
  public void computeSourceRegionForCropCoversAllRotationsFlipsAndStraighten() {
    int rawW = 1000;
    int rawH = 2000;
    int[] rotations = {0, 90, 180, 270};
    float[] straightens = {0f, -15f, 20f};
    boolean[] flips = {false, true};

    for (int rot : rotations) {
      for (boolean fh : flips) {
        for (boolean fv : flips) {
          for (float str : straightens) {
            PhotoEdit edit = new PhotoEdit();
            edit.rotationDegrees = rot;
            edit.flipHorizontal = fh;
            edit.flipVertical = fv;
            edit.straightenDegrees = str;
            edit.cropLeft = 0.15f;
            edit.cropTop = 0.20f;
            edit.cropRight = 0.65f;
            edit.cropBottom = 0.70f;
            int[] reg = PhotoEdit.computeSourceRegionForCrop(rawW, rawH, edit, 4);
            assertTrue(reg[0] >= 0 && reg[0] < reg[2] && reg[2] <= rawW);
            assertTrue(reg[1] >= 0 && reg[1] < reg[3] && reg[3] <= rawH);

            // Sample crop corners forward-check: every corner mapped backward must sit inside reg.
            boolean swapped = rot % 180 != 0;
            float ow = swapped ? rawH : rawW;
            float oh = swapped ? rawW : rawH;
            float fx = fh ? -1f : 1f;
            float fy = fv ? -1f : 1f;
            float strScale = Math.abs(str) > 0.01f ? PhotoEdit.straightenScale(ow, oh, str) : 1f;
            double rad = -Math.toRadians(str);
            double cos = Math.cos(rad);
            double sin = Math.sin(rad);
            float[] cxs = {edit.cropLeft * ow, edit.cropRight * ow, edit.cropRight * ow, edit.cropLeft * ow};
            float[] cys = {edit.cropTop * oh, edit.cropTop * oh, edit.cropBottom * oh, edit.cropBottom * oh};
            for (int k = 0; k < 4; k++) {
              double x = cxs[k] - ow * 0.5;
              double y = cys[k] - oh * 0.5;
              double ux = x * cos - y * sin;
              double uy = x * sin + y * cos;
              double sx = ux / (fx * strScale);
              double sy = uy / (fy * strScale);
              double rx = rot == 90 ? sy : rot == 180 ? -sx : rot == 270 ? -sy : sx;
              double ry = rot == 90 ? -sx : rot == 180 ? -sy : rot == 270 ? sx : sy;
              double srcX = rx + rawW * 0.5;
              double srcY = ry + rawH * 0.5;
              assertTrue("srcX outside reg", srcX >= reg[0] && srcX <= reg[2]);
              assertTrue("srcY outside reg", srcY >= reg[1] && srcY <= reg[3]);
            }
          }
        }
      }
    }
  }

  @Test
  public void brushWidthFracScalesConsistentlyAcrossResolutionsAndZoom() {
    float desiredPx = 24f;

    // Different aspect ratios at 1x zoom yield identical rendered screen stroke width.
    float frac43 = PhotoEdit.brushWidthFracForScreenSize(desiredPx, 1000f, 750f, 1f);
    float frac169 = PhotoEdit.brushWidthFracForScreenSize(desiredPx, 1200f, 675f, 1f);
    float fracSquare = PhotoEdit.brushWidthFracForScreenSize(desiredPx, 900f, 900f, 1f);
    assertEquals(desiredPx, frac43 * 750f, 0.001f);
    assertEquals(desiredPx, frac169 * 675f, 0.001f);
    assertEquals(desiredPx, fracSquare * 900f, 0.001f);

    // Zooming in reduces widthFrac proportionally and Stroke preserves fine sub-0.001 values.
    float fracZoom10 = PhotoEdit.brushWidthFracForScreenSize(desiredPx, 1000f, 750f, 10f);
    assertEquals(frac43 / 10f, fracZoom10, 0.00001f);
    float fineFrac = PhotoEdit.brushWidthFracForScreenSize(8f, 1000f, 1000f, 16f);
    assertTrue("fineFrac should be < 0.001, was " + fineFrac, fineFrac < 0.001f);
    PhotoEdit.Stroke fineStroke = new PhotoEdit.Stroke(0xFFFFFFFF, fineFrac, new float[] {0.5f, 0.5f});
    assertEquals(fineFrac, fineStroke.widthFrac, 0.000001f);

    // Extreme-aspect tall photo (1272x61826 fitted to 40x1950 px) at 31x zoom scales smoothly.
    float small = PhotoEdit.brushWidthFracForScreenSize(10f, 40f, 1950f, 31f);
    float med = PhotoEdit.brushWidthFracForScreenSize(42f, 40f, 1950f, 31f);
    float large = PhotoEdit.brushWidthFracForScreenSize(84f, 40f, 1950f, 31f);
    assertEquals(10f, small * 40f * 31f, 0.01f);
    assertEquals(42f, med * 40f * 31f, 0.01f);
    assertEquals(84f, large * 40f * 31f, 0.01f);
    assertTrue(small < med && med < large);
  }
}
