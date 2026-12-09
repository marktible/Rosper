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
}
