package dev.rosper.gallery;

import static org.junit.Assert.*;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaMuxer;
import java.util.List;
import org.junit.Test;

public final class VideoEditTest {

  @Test
  public void defaultStateHasNoEditsAndInitializesRangeOnDuration() {
    VideoEdit edit = new VideoEdit(10_000L);
    assertEquals(10_000L, edit.durationMs);
    assertEquals(0L, edit.startMs);
    assertEquals(10_000L, edit.endMs);
    assertEquals(10_000L, edit.trimmedDurationMs());
    assertEquals(10_000L, edit.outputDurationMs());
    assertEquals(1.0f, edit.speed, 0.001f);
    assertEquals(0, edit.rotationDegrees);
    assertFalse(edit.flipHorizontal);
    assertFalse(edit.flipVertical);
    assertFalse(edit.isCropped());
    assertFalse(edit.muted);
    assertEquals(1.0f, edit.volume, 0.001f);
    assertFalse(edit.fadeIn);
    assertFalse(edit.fadeOut);
    assertFalse(edit.hasColorEdits());
    assertFalse(edit.isTrimmed());
    assertFalse(edit.hasEdits());
    assertFalse(edit.needsTranscode());
    assertTrue(edit.canRemuxFast());
  }

  @Test
  public void setDurationAfterEmptyConstructorInitializesEndToDuration() {
    VideoEdit edit = new VideoEdit();
    assertEquals(0L, edit.durationMs);
    assertFalse(edit.hasEdits());

    edit.setDuration(8_500L);
    assertEquals(0L, edit.startMs);
    assertEquals(8_500L, edit.endMs);
    assertFalse(edit.isTrimmed());
  }

  @Test
  public void setDurationPreservesExistingTrimAndClampsIfShorter() {
    VideoEdit edit = new VideoEdit(10_000L);
    edit.setTrimRange(2_000L, 8_000L);
    edit.setDuration(6_000L);
    assertEquals(2_000L, edit.startMs);
    assertEquals(6_000L, edit.endMs);
    assertTrue(edit.isTrimmed());
  }

  @Test
  public void trimClampingAndNudgeEnforceMinDurationAndBounds() {
    VideoEdit edit = new VideoEdit(5_000L);
    edit.setStartMs(-500L);
    assertEquals(0L, edit.startMs);

    edit.nudgeStartMs(100L);
    assertEquals(100L, edit.startMs);
    edit.nudgeStartMs(-500L);
    assertEquals(0L, edit.startMs);

    edit.nudgeEndMs(-100L);
    assertEquals(4_900L, edit.endMs);
    edit.nudgeEndMs(500L);
    assertEquals(5_000L, edit.endMs);

    edit.setStartMs(4_900L);
    assertEquals(5_000L - VideoEdit.MIN_TRIM_MS, edit.startMs);
    assertEquals(VideoEdit.MIN_TRIM_MS, edit.trimmedDurationMs());
    assertTrue(edit.isTrimmed());
    assertTrue(edit.hasEdits());

    edit.setStartMs(2_000L);
    edit.setEndMs(2_050L);
    assertEquals(2_000L + VideoEdit.MIN_TRIM_MS, edit.endMs);

    edit.setEndMs(9_999L);
    assertEquals(5_000L, edit.endMs);
  }

  @Test
  public void clampTrimRangeHandlesInvertedShortAndZeroDurations() {
    assertArrayEquals(new long[] {0L, 0L}, VideoEdit.clampTrimRange(0L, 100L, 500L, 250L));
    assertArrayEquals(new long[] {0L, 0L}, VideoEdit.clampTrimRange(-10L, 0L, 500L, 250L));
    assertArrayEquals(new long[] {0L, 120L}, VideoEdit.clampTrimRange(120L, 50L, 80L, 250L));
    assertArrayEquals(
        new long[] {2_000L, 4_000L}, VideoEdit.clampTrimRange(10_000L, 4_000L, 2_000L, 250L));
    assertArrayEquals(
        new long[] {9_750L, 10_000L}, VideoEdit.clampTrimRange(10_000L, 9_950L, 9_990L, 250L));
  }

  @Test
  public void rotationCyclesAndCombinesWithSourceOrientationHint() {
    VideoEdit edit = new VideoEdit(4_000L);
    assertFalse(edit.hasEdits());
    edit.rotate90();
    assertEquals(90, edit.rotationDegrees);
    assertTrue(edit.hasEdits());
    edit.rotate90();
    assertEquals(180, edit.rotationDegrees);
    edit.rotate90();
    assertEquals(270, edit.rotationDegrees);
    edit.rotate90();
    assertEquals(0, edit.rotationDegrees);
    assertFalse(edit.hasEdits());

    assertEquals(270, VideoEdit.normalizeRotation(-90));
    assertEquals(90, VideoEdit.normalizeRotation(450));
    assertEquals(180, VideoEdit.outputOrientationHint(90, 90));
    assertEquals(0, VideoEdit.outputOrientationHint(270, 90));
    assertEquals(90, VideoEdit.outputOrientationHint(180, 270));
  }

  @Test
  public void dualPathExportRoutingMatchesFastRemuxVsTranscodeCapabilities() {
    VideoEdit edit = new VideoEdit(10_000L);

    // Trim + Rotate + Mute -> fast lossless remux
    edit.setTrimRange(1_000L, 8_000L);
    edit.rotate90();
    edit.setMuted(true);
    assertFalse(edit.needsTranscode());
    assertTrue(edit.canRemuxFast());

    // Muted + Speed -> still fast lossless timestamp-scaled remux
    edit.setSpeed(2.0f);
    assertFalse(edit.needsTranscode());

    // Unmuted + Speed -> needs transcode for smooth audio resampling
    edit.setMuted(false);
    assertTrue(edit.needsTranscode());
    edit.setSpeed(1.0f);
    assertFalse(edit.needsTranscode());

    // Flip H -> needs transcode
    edit.toggleFlipHorizontal();
    assertTrue(edit.needsTranscode());
    edit.toggleFlipHorizontal();
    assertFalse(edit.needsTranscode());

    // Flip V -> needs transcode
    edit.toggleFlipVertical();
    assertTrue(edit.needsTranscode());
    edit.toggleFlipVertical();
    assertFalse(edit.needsTranscode());

    // Crop -> needs transcode
    edit.applyAspectPreset(16f / 9f, VideoEdit.AspectPreset.SQUARE);
    assertTrue(edit.isCropped());
    assertTrue(edit.needsTranscode());
    edit.setCropRect(0f, 0f, 1f, 1f);
    assertFalse(edit.needsTranscode());

    // Audio volume / fades (only when unmuted) -> needs transcode
    edit.setVolume(1.5f);
    assertTrue(edit.needsTranscode());
    edit.setMuted(true);
    assertFalse(edit.needsTranscode());
    edit.setMuted(false);
    edit.setVolume(1.0f);
    edit.toggleFadeIn();
    assertTrue(edit.needsTranscode());
    edit.toggleFadeIn();
    edit.toggleFadeOut();
    assertTrue(edit.needsTranscode());
    edit.toggleFadeOut();
    assertFalse(edit.needsTranscode());

    // Color / Look -> needs transcode
    edit.setBrightness(0.2f);
    assertTrue(edit.needsTranscode());
    edit.setBrightness(0f);
    edit.setLook(VideoEdit.Look.BW);
    assertTrue(edit.needsTranscode());
  }

  @Test
  public void speedScalingOutputDurationAndFormatting() {
    VideoEdit edit = new VideoEdit(10_000L);
    edit.setTrimRange(2_000L, 6_000L); // 4s trimmed
    assertEquals(4_000L, edit.outputDurationMs());

    edit.setSpeed(2.0f);
    assertEquals(2_000L, edit.outputDurationMs());
    assertEquals(500_000L, VideoEdit.scaleTimestampForSpeedUs(1_000_000L, 2.0f));

    edit.setSpeed(0.5f);
    assertEquals(8_000L, edit.outputDurationMs());
    assertEquals(2_000_000L, VideoEdit.scaleTimestampForSpeedUs(1_000_000L, 0.5f));

    edit.setSpeed(0.01f);
    assertEquals(VideoEdit.MIN_SPEED, edit.speed, 0.001f);
    edit.setSpeed(10f);
    assertEquals(VideoEdit.MAX_SPEED, edit.speed, 0.001f);

    assertEquals("0.25×", VideoEdit.formatSpeed(0.25f));
    assertEquals("0.5×", VideoEdit.formatSpeed(0.5f));
    assertEquals("1×", VideoEdit.formatSpeed(1.0f));
    assertEquals("1.25×", VideoEdit.formatSpeed(1.25f));
    assertEquals("2×", VideoEdit.formatSpeed(2.0f));
  }

  @Test
  public void cropClampingAspectPresetsAndEncodedDimensions() {
    float[] sq = VideoEdit.computeAspectCropRect(16f / 9f, VideoEdit.AspectPreset.SQUARE);
    assertEquals(0f, sq[1], 0.001f);
    assertEquals(1f, sq[3], 0.001f);
    assertEquals(9f / 16f, sq[2] - sq[0], 0.001f);
    assertEquals(0.5f, (sq[0] + sq[2]) * 0.5f, 0.001f);

    float[] wide = VideoEdit.computeAspectCropRect(9f / 16f, VideoEdit.AspectPreset.WIDE_16_9);
    assertEquals(0f, wide[0], 0.001f);
    assertEquals(1f, wide[2], 0.001f);
    assertEquals((9f / 16f) / (16f / 9f), wide[3] - wide[1], 0.001f);

    // Inverted and tiny crops clamp cleanly within [0, 1] enforcing MIN_CROP_SIZE
    float[] clamped = VideoEdit.clampCropRect(0.6f, 0.98f, 0.58f, 0.99f, VideoEdit.MIN_CROP_SIZE);
    assertTrue(clamped[0] >= 0f && clamped[2] <= 1f);
    assertTrue(clamped[1] >= 0f && clamped[3] <= 1f);
    assertEquals(VideoEdit.MIN_CROP_SIZE, clamped[2] - clamped[0], 0.001f);
    assertEquals(VideoEdit.MIN_CROP_SIZE, clamped[3] - clamped[1], 0.001f);

    // Encoded dimensions are always even and capped at maxEdge
    int[] dims4k = VideoEdit.computeEncodedDimensions(3840, 2160, 0f, 0f, 1f, 1f, 1920);
    assertEquals(1920, dims4k[0]);
    assertEquals(1080, dims4k[1]);

    int[] dimsCropped = VideoEdit.computeEncodedDimensions(1081, 1921, 0.1f, 0.1f, 0.9f, 0.9f, 1920);
    assertEquals(0, dimsCropped[0] % 2);
    assertEquals(0, dimsCropped[1] % 2);
    assertTrue(dimsCropped[0] >= 64 && dimsCropped[1] >= 64);
  }

  @Test
  public void previewScaleXYMapsScreenFlipsAcrossRotations() {
    // 0° / 180°: flipH negates scaleX, flipV negates scaleY
    assertArrayEquals(new float[] {-1.5f, 1.5f}, VideoEdit.computePreviewScaleXY(1.5f, 0, true, false), 0.001f);
    assertArrayEquals(new float[] {1.5f, -1.5f}, VideoEdit.computePreviewScaleXY(1.5f, 180, false, true), 0.001f);

    // 90° / 270°: axes swap before View rotation, so flipH negates scaleY and flipV negates scaleX
    assertArrayEquals(new float[] {1.2f, -1.2f}, VideoEdit.computePreviewScaleXY(1.2f, 90, true, false), 0.001f);
    assertArrayEquals(new float[] {-1.2f, 1.2f}, VideoEdit.computePreviewScaleXY(1.2f, 270, false, true), 0.001f);
    assertArrayEquals(new float[] {-1.2f, -1.2f}, VideoEdit.computePreviewScaleXY(1.2f, 90, true, true), 0.001f);
  }

  @Test
  public void displayToRawGlTexCoordsMapsRotationsFlipsAndCrop() {
    // Identity (0°, no flip, full frame): BL(0,0), BR(1,0), TL(0,1), TR(1,1) in OpenGL bottom-left UV
    float[] id = VideoEdit.computeDisplayToRawGlTexCoords(0f, 0f, 1f, 1f, 0, false, false);
    assertArrayEquals(new float[] {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f}, id, 0.001f);

    // Horizontal flip at 0° swaps left and right U coordinates
    float[] flipH = VideoEdit.computeDisplayToRawGlTexCoords(0f, 0f, 1f, 1f, 0, true, false);
    assertArrayEquals(new float[] {1f, 0f, 0f, 0f, 1f, 1f, 0f, 1f}, flipH, 0.001f);

    // 90° CW: display TL(0,0) reads raw bottom-left (ru=0, rv=1 -> gu=0, gv=0)
    float[] rot90 = VideoEdit.computeDisplayToRawGlTexCoords(0f, 0f, 1f, 1f, 90, false, false);
    assertEquals(0f, rot90[4], 0.001f); // TL gu
    assertEquals(0f, rot90[5], 0.001f); // TL gv
    // display TR(1,0) reads raw top-left (ru=0, rv=0 -> gu=0, gv=1)
    assertEquals(0f, rot90[6], 0.001f); // TR gu
    assertEquals(1f, rot90[7], 0.001f); // TR gv

    // 180°: display BL(0,1) reads raw TR (ru=1, rv=0 -> gu=1, gv=1)
    float[] rot180 = VideoEdit.computeDisplayToRawGlTexCoords(0f, 0f, 1f, 1f, 180, false, false);
    assertEquals(1f, rot180[0], 0.001f);
    assertEquals(1f, rot180[1], 0.001f);

    // Center 50% crop at 0° spans [0.25, 0.75]
    float[] cropped = VideoEdit.computeDisplayToRawGlTexCoords(0.25f, 0.25f, 0.75f, 0.75f, 0, false, false);
    assertArrayEquals(new float[] {0.25f, 0.25f, 0.75f, 0.25f, 0.25f, 0.75f, 0.75f, 0.75f}, cropped, 0.001f);
  }

  @Test
  public void colorMatrixMatchesIdentityBrightnessAndBwGrayscale() {
    float[] id = VideoEdit.buildColorMatrixValues(0f, 0f, 0f, VideoEdit.Look.ORIGINAL);
    assertEquals(1f, id[0], 0.001f);
    assertEquals(1f, id[6], 0.001f);
    assertEquals(1f, id[12], 0.001f);
    assertEquals(0f, id[4], 0.001f);

    float[] bright = VideoEdit.buildColorMatrixValues(0.5f, 0f, 0f, VideoEdit.Look.ORIGINAL);
    assertEquals(32f, bright[4], 0.001f);
    assertEquals(32f, bright[9], 0.001f);
    assertEquals(32f, bright[14], 0.001f);

    // B&W produces identical RGB coefficients on all 3 color rows (grayscale invariant)
    float[] bw = VideoEdit.buildColorMatrixValues(0f, 0f, 0f, VideoEdit.Look.BW);
    assertEquals(bw[0], bw[5], 0.001f);
    assertEquals(bw[0], bw[10], 0.001f);
    assertEquals(bw[1], bw[6], 0.001f);
    assertEquals(bw[2], bw[12], 0.001f);
  }

  @Test
  public void audioGainFadesAndPcm16ProcessingAndResampling() {
    long totalUs = 4_000_000L; // 4s
    assertEquals(0f, VideoEdit.computeAudioGainAtUs(0L, totalUs, 1.0f, true, false), 0.001f);
    assertEquals(0.5f, VideoEdit.computeAudioGainAtUs(250_000L, totalUs, 1.0f, true, false), 0.01f);
    assertEquals(1.0f, VideoEdit.computeAudioGainAtUs(1_000_000L, totalUs, 1.0f, true, true), 0.001f);
    assertEquals(0.5f, VideoEdit.computeAudioGainAtUs(3_750_000L, totalUs, 1.0f, false, true), 0.01f);
    assertEquals(0f, VideoEdit.computeAudioGainAtUs(4_000_000L, totalUs, 1.0f, false, true), 0.001f);

    // 200% volume clamps cleanly at Short.MAX_VALUE / MIN_VALUE without overflow wraparound
    short[] pcm = new short[] {20_000, -25_000, 1_000, -1_000};
    VideoEdit.applyAudioGainPcm16(pcm, pcm.length, 2, 0L, 48_000, totalUs, 2.0f, false, false);
    assertEquals(Short.MAX_VALUE, pcm[0]);
    assertEquals(Short.MIN_VALUE, pcm[1]);
    assertEquals(2_000, pcm[2]);
    assertEquals(-2_000, pcm[3]);

    // Resampling 2x speed halves frame count; 0.5x speed doubles frame count
    short[] ramp = new short[200]; // 100 stereo frames
    for (int i = 0; i < 100; i++) {
      ramp[i * 2] = (short) (i * 100);
      ramp[i * 2 + 1] = (short) (-i * 100);
    }
    double[] phase2x = {0.0};
    short[] fast = VideoEdit.resamplePcm16Chunk(ramp, 100, 2, 2.0f, phase2x);
    assertEquals(100, fast.length); // 50 stereo frames
    assertEquals(0, fast[0]);
    assertEquals(200, fast[2]);

    double[] phaseHalf = {0.0};
    short[] slow = VideoEdit.resamplePcm16Chunk(ramp, 100, 2, 0.5f, phaseHalf);
    assertEquals(400, slow.length); // 200 stereo frames
    assertEquals(0, slow[0]);
    assertEquals(50, slow[2]); // linear midpoint between 0 and 100
    assertEquals(100, slow[4]);
  }

  @Test
  public void copyEqualsAndResetCoverAllFields() {
    VideoEdit edit = new VideoEdit(12_000L);
    edit.setTrimRange(1_000L, 9_000L);
    edit.setSpeed(1.5f);
    edit.rotate90();
    edit.toggleFlipHorizontal();
    edit.toggleFlipVertical();
    edit.setCropRect(0.1f, 0.2f, 0.9f, 0.8f);
    edit.setVolume(1.4f);
    edit.toggleFadeIn();
    edit.toggleFadeOut();
    edit.setBrightness(0.3f);
    edit.setContrast(-0.2f);
    edit.setSaturation(0.4f);
    edit.setLook(VideoEdit.Look.WARM);
    assertTrue(edit.hasEdits());

    VideoEdit clone = edit.copy();
    assertTrue(edit.equalsEdit(clone));

    clone.setLook(VideoEdit.Look.COOL);
    assertFalse(edit.equalsEdit(clone));

    edit.copyFrom(clone);
    assertTrue(edit.equalsEdit(clone));

    edit.reset();
    assertEquals(0L, edit.startMs);
    assertEquals(12_000L, edit.endMs);
    assertEquals(1.0f, edit.speed, 0.001f);
    assertEquals(0, edit.rotationDegrees);
    assertFalse(edit.flipHorizontal);
    assertFalse(edit.flipVertical);
    assertFalse(edit.isCropped());
    assertFalse(edit.muted);
    assertEquals(1.0f, edit.volume, 0.001f);
    assertFalse(edit.fadeIn);
    assertFalse(edit.fadeOut);
    assertFalse(edit.hasColorEdits());
    assertFalse(edit.hasEdits());
  }

  @Test
  public void keyframeAlignmentAndTimestampRebasing() {
    assertEquals(
        4_000_000L, VideoEdit.alignStartToSyncSampleUs(4_500_000L, 4_000_000L, 10_000_000L));
    assertEquals(0L, VideoEdit.alignStartToSyncSampleUs(500_000L, 0L, 10_000_000L));
    assertEquals(4_500_000L, VideoEdit.alignStartToSyncSampleUs(4_500_000L, -1L, 10_000_000L));
    assertEquals(33_333L, VideoEdit.alignStartToSyncSampleUs(0L, 33_333L, 10_000_000L));

    assertEquals(0L, VideoEdit.rebaseTimestampUs(4_000_000L, 4_000_000L));
    assertEquals(500_000L, VideoEdit.rebaseTimestampUs(4_500_000L, 4_000_000L));
    assertEquals(0L, VideoEdit.rebaseTimestampUs(3_900_000L, 4_000_000L));

    assertTrue(VideoEdit.shouldSkipLeadingVideoFrame(3_966_667L, 4_000_000L, false));
    assertFalse(VideoEdit.shouldSkipLeadingVideoFrame(4_000_000L, 4_000_000L, true));
    assertFalse(VideoEdit.shouldSkipLeadingVideoFrame(4_033_333L, 4_000_000L, false));
    assertFalse(VideoEdit.shouldSkipLeadingVideoFrame(0L, 0L, false));

    assertEquals(0L, VideoEdit.ensureMonotonicAudioPtsUs(0L, -1L));
    assertEquals(21_333L, VideoEdit.ensureMonotonicAudioPtsUs(21_333L, 0L));
    assertEquals(21_334L, VideoEdit.ensureMonotonicAudioPtsUs(21_333L, 21_333L));
    assertEquals(21_334L, VideoEdit.ensureMonotonicAudioPtsUs(10_000L, 21_333L));
  }

  @Test
  public void extractorFlagsMapSafelyWithoutEndOfStreamCollision() {
    assertEquals(0, VideoEdit.extractorFlagsToCodecFlags(0));
    assertEquals(
        MediaCodec.BUFFER_FLAG_KEY_FRAME,
        VideoEdit.extractorFlagsToCodecFlags(MediaExtractor.SAMPLE_FLAG_SYNC));
    int partialMapped =
        VideoEdit.extractorFlagsToCodecFlags(MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME);
    assertEquals(MediaCodec.BUFFER_FLAG_PARTIAL_FRAME, partialMapped);
    assertEquals(0, partialMapped & MediaCodec.BUFFER_FLAG_END_OF_STREAM);
  }

  @Test
  public void trackFilteringAndOutputContainerSelection() {
    assertTrue(VideoEdit.shouldIncludeTrack("video/avc", false));
    assertTrue(VideoEdit.shouldIncludeTrack("video/hevc", true));
    assertTrue(VideoEdit.shouldIncludeTrack("audio/mp4a-latm", false));
    assertFalse(VideoEdit.shouldIncludeTrack("audio/mp4a-latm", true));
    assertFalse(VideoEdit.shouldIncludeTrack("application/octet-stream", false));
    assertFalse(VideoEdit.shouldIncludeTrack(null, false));

    VideoEdit.OutputSpec mp4 =
        VideoEdit.selectOutputFormat(List.of("video/avc", "audio/mp4a-latm"));
    assertEquals(MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, mp4.muxerFormat());
    assertEquals("video/mp4", mp4.mimeType());
    assertEquals("mp4", mp4.extension());

    VideoEdit.OutputSpec webm =
        VideoEdit.selectOutputFormat(List.of("video/x-vnd.on2.vp9", "audio/opus"));
    assertEquals(MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM, webm.muxerFormat());
    assertEquals("video/webm", webm.mimeType());
    assertEquals("webm", webm.extension());
  }

  @Test
  public void progressPercentClampsCleanly() {
    assertEquals(0, VideoEdit.computeProgressPercent(1_000L, 1_000L, 5_000L));
    assertEquals(50, VideoEdit.computeProgressPercent(3_000L, 1_000L, 5_000L));
    assertEquals(100, VideoEdit.computeProgressPercent(6_000L, 1_000L, 5_000L));
    assertEquals(0, VideoEdit.computeProgressPercent(500L, 1_000L, 5_000L));
    assertEquals(100, VideoEdit.computeProgressPercent(1_000L, 1_000L, 1_000L));
  }

  @Test
  public void editedAndFrameFileNamesSanitizeAndDeduplicate() {
    assertEquals(
        "VID_001_edited_1700000000.mp4",
        VideoEdit.editedFileName("VID_001.mp4", 1_700_000_000L, "mp4"));
    assertEquals(
        "clip_edited_42.webm", VideoEdit.editedFileName("/DCIM/clip_edited.mov", 42L, "webm"));
    assertEquals("video_edited_10.mp4", VideoEdit.editedFileName("   ", 10L, null));
    assertEquals("My_Clip_edited_5.mp4", VideoEdit.editedFileName("My Clip!.mp4", 5L, ".MP4"));

    assertEquals(
        "VID_001_frame_2450ms_99.jpg", VideoEdit.frameFileName("VID_001.mp4", 2450L, 99L));
    assertEquals("video_frame_0ms_10.jpg", VideoEdit.frameFileName(null, -5L, 10L));
  }

  @Test
  public void formatTimeMsAndFilmstripTimestamps() {
    assertEquals("0:00.0", VideoEdit.formatTimeMs(0L, true));
    assertEquals("0:04.2", VideoEdit.formatTimeMs(4_210L, true));
    assertEquals("1:02:05.5", VideoEdit.formatTimeMs(3_725_500L, true));
    assertEquals("0:05", VideoEdit.formatTimeMs(4_800L, false));
    assertEquals("1:00:00", VideoEdit.formatTimeMs(3_600_000L, false));

    long[] slots = VideoEdit.filmstripTimestampsUs(9_000_000L, 9);
    assertEquals(9, slots.length);
    assertEquals(500_000L, slots[0]);
    assertEquals(4_500_000L, slots[4]);
    assertEquals(8_500_000L, slots[8]);
    assertEquals(0, VideoEdit.filmstripTimestampsUs(9_000_000L, 0).length);
  }

  @Test
  public void computeRotatedFitScaleFitsPortraitAndLandscapeCleanly() {
    assertEquals(1f, VideoEdit.computeRotatedFitScale(1000, 1500, 1920, 1080, 0), 0.001f);
    assertEquals(1f, VideoEdit.computeRotatedFitScale(1000, 1500, 1920, 1080, 180), 0.001f);
    assertEquals(1.5f, VideoEdit.computeRotatedFitScale(1000, 1500, 1920, 1080, 90), 0.001f);
    assertEquals(1.5f, VideoEdit.computeRotatedFitScale(1000, 1500, 1920, 1080, 270), 0.001f);
    assertEquals(
        1000f / 1500f, VideoEdit.computeRotatedFitScale(1000, 1500, 1080, 1920, 90), 0.001f);
  }

  @Test
  public void parseIso6709LocationHandlesValidAndInvalidInputs() {
    float[] mtv = VideoEdit.parseIso6709Location("+37.4220-122.0841/");
    assertNotNull(mtv);
    assertEquals(37.4220f, mtv[0], 0.0001f);
    assertEquals(-122.0841f, mtv[1], 0.0001f);

    float[] withAlt = VideoEdit.parseIso6709Location("-33.8688+151.2093+58.0/");
    assertNotNull(withAlt);
    assertEquals(-33.8688f, withAlt[0], 0.0001f);
    assertEquals(151.2093f, withAlt[1], 0.0001f);

    assertNull(VideoEdit.parseIso6709Location(null));
    assertNull(VideoEdit.parseIso6709Location("invalid"));
    assertNull(VideoEdit.parseIso6709Location("+95.0000+10.0000/"));
    assertNull(VideoEdit.parseIso6709Location("+10.0000+200.0000/"));
  }
}
