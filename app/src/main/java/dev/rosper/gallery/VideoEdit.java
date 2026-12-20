package dev.rosper.gallery;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.view.Surface;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Non-destructive video edit state, pure trim/speed/transform/audio/color helpers, frame export,
 * and dual-path export engine (lossless remux + hardware MediaCodec/GLES20 transcode).
 */
final class VideoEdit {
  enum AspectPreset {
    FREE("Free", 0f),
    ORIGINAL("Original", 0f),
    SQUARE("1:1", 1f),
    WIDE_16_9("16:9", 16f / 9f),
    TALL_9_16("9:16", 9f / 16f),
    STANDARD_4_3("4:3", 4f / 3f),
    PORTRAIT_4_5("4:5", 4f / 5f);

    final String label;
    final float ratio;

    AspectPreset(String label, float ratio) {
      this.label = label;
      this.ratio = ratio;
    }
  }

  enum Look {
    ORIGINAL("Original"),
    VIVID("Vivid"),
    WARM("Warm"),
    COOL("Cool"),
    BW("B&W");

    final String label;

    Look(String label) {
      this.label = label;
    }
  }

  static final long MIN_TRIM_MS = 250L;
  static final float MIN_SPEED = 0.25f;
  static final float MAX_SPEED = 2.0f;
  static final float[] SPEED_PRESETS = {0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f};
  static final float MIN_CROP_SIZE = 0.12f;
  static final float MIN_VOLUME = 0f;
  static final float MAX_VOLUME = 2.0f;
  static final long AUDIO_FADE_MS = 500L;
  static final int MAX_TRANSCODE_EDGE = 1920;

  private static final int DEFAULT_BUFFER_SIZE = 1024 * 1024;
  private static final int MIN_BUFFER_SIZE = 256 * 1024;
  private static final int MAX_BUFFER_SIZE = 8 * 1024 * 1024;
  private static final long CODEC_TIMEOUT_US = 10_000L;
  private static final int AAC_BITRATE = 128_000;

  interface ExportCallback {
    void onProgress(int percent);
  }

  record OutputSpec(int muxerFormat, String mimeType, String extension) {}

  long durationMs;
  long startMs;
  long endMs;
  float speed = 1.0f;
  int rotationDegrees;
  boolean flipHorizontal;
  boolean flipVertical;
  float cropLeft = 0f;
  float cropTop = 0f;
  float cropRight = 1f;
  float cropBottom = 1f;
  boolean muted;
  float volume = 1.0f;
  boolean fadeIn;
  boolean fadeOut;
  float brightness = 0f;
  float contrast = 0f;
  float saturation = 0f;
  Look look = Look.ORIGINAL;

  VideoEdit() {}

  VideoEdit(long durationMs) {
    setDuration(durationMs);
  }

  void setDuration(long durationMs) {
    long safeDuration = Math.max(0L, durationMs);
    boolean wasUninitialized = this.durationMs <= 0L && this.startMs == 0L && this.endMs == 0L;
    this.durationMs = safeDuration;
    if (wasUninitialized) {
      this.startMs = 0L;
      this.endMs = safeDuration;
    } else {
      long[] clamped = clampTrimRange(safeDuration, this.startMs, this.endMs, MIN_TRIM_MS);
      this.startMs = clamped[0];
      this.endMs = clamped[1];
    }
  }

  long minTrimDurationMs() {
    return Math.min(MIN_TRIM_MS, Math.max(0L, durationMs));
  }

  void setStartMs(long proposedStartMs) {
    long minDur = minTrimDurationMs();
    long maxStart = Math.max(0L, endMs - minDur);
    startMs = Math.max(0L, Math.min(maxStart, proposedStartMs));
  }

  void setEndMs(long proposedEndMs) {
    long minDur = minTrimDurationMs();
    long minEnd = Math.min(durationMs, startMs + minDur);
    endMs = Math.max(minEnd, Math.min(durationMs, proposedEndMs));
  }

  void nudgeStartMs(long deltaMs) {
    setStartMs(startMs + deltaMs);
  }

  void nudgeEndMs(long deltaMs) {
    setEndMs(endMs + deltaMs);
  }

  void setTrimRange(long proposedStartMs, long proposedEndMs) {
    long[] clamped = clampTrimRange(durationMs, proposedStartMs, proposedEndMs, MIN_TRIM_MS);
    startMs = clamped[0];
    endMs = clamped[1];
  }

  void setSpeed(float speed) {
    this.speed = clampSpeed(speed);
  }

  void rotate90() {
    rotationDegrees = normalizeRotation(rotationDegrees + 90);
  }

  void setRotationDegrees(int degrees) {
    rotationDegrees = normalizeRotation(degrees);
  }

  void toggleFlipHorizontal() {
    flipHorizontal = !flipHorizontal;
  }

  void toggleFlipVertical() {
    flipVertical = !flipVertical;
  }

  void setCropRect(float left, float top, float right, float bottom) {
    float[] c = clampCropRect(left, top, right, bottom, MIN_CROP_SIZE);
    cropLeft = c[0];
    cropTop = c[1];
    cropRight = c[2];
    cropBottom = c[3];
  }

  void applyAspectPreset(float orientedAspect, AspectPreset preset) {
    float[] c = computeAspectCropRect(orientedAspect, preset);
    setCropRect(c[0], c[1], c[2], c[3]);
  }

  void setMuted(boolean muted) {
    this.muted = muted;
  }

  void toggleMuted() {
    this.muted = !this.muted;
  }

  void setVolume(float volume) {
    if (!Float.isFinite(volume)) return;
    this.volume = Math.max(MIN_VOLUME, Math.min(MAX_VOLUME, volume));
  }

  void toggleFadeIn() {
    fadeIn = !fadeIn;
  }

  void toggleFadeOut() {
    fadeOut = !fadeOut;
  }

  void setBrightness(float v) {
    if (Float.isFinite(v)) brightness = Math.max(-1f, Math.min(1f, v));
  }

  void setContrast(float v) {
    if (Float.isFinite(v)) contrast = Math.max(-1f, Math.min(1f, v));
  }

  void setSaturation(float v) {
    if (Float.isFinite(v)) saturation = Math.max(-1f, Math.min(1f, v));
  }

  void setLook(Look look) {
    this.look = look != null ? look : Look.ORIGINAL;
  }

  void reset() {
    startMs = 0L;
    endMs = Math.max(0L, durationMs);
    speed = 1.0f;
    rotationDegrees = 0;
    flipHorizontal = false;
    flipVertical = false;
    cropLeft = 0f;
    cropTop = 0f;
    cropRight = 1f;
    cropBottom = 1f;
    muted = false;
    volume = 1.0f;
    fadeIn = false;
    fadeOut = false;
    brightness = 0f;
    contrast = 0f;
    saturation = 0f;
    look = Look.ORIGINAL;
  }

  long trimmedDurationMs() {
    return Math.max(0L, endMs - startMs);
  }

  long outputDurationMs() {
    long trimmed = trimmedDurationMs();
    if (trimmed <= 0L) return 0L;
    return Math.max(1L, Math.round(trimmed / clampSpeed(speed)));
  }

  boolean isTrimmed() {
    return durationMs > 0L && (startMs > 0L || endMs < durationMs);
  }

  boolean hasSpeedEdit() {
    return Math.abs(speed - 1.0f) > 0.005f;
  }

  boolean isCropped() {
    return cropLeft > 0.002f || cropTop > 0.002f || cropRight < 0.998f || cropBottom < 0.998f;
  }

  boolean hasTransformTranscodeEdits() {
    return flipHorizontal || flipVertical || isCropped();
  }

  boolean hasAudioAdjustments() {
    return !muted && (Math.abs(volume - 1.0f) > 0.005f || fadeIn || fadeOut);
  }

  boolean hasColorEdits() {
    return Math.abs(brightness) > 0.005f
        || Math.abs(contrast) > 0.005f
        || Math.abs(saturation) > 0.005f
        || look != Look.ORIGINAL;
  }

  boolean hasEdits() {
    return isTrimmed()
        || hasSpeedEdit()
        || rotationDegrees != 0
        || flipHorizontal
        || flipVertical
        || isCropped()
        || muted
        || hasAudioAdjustments()
        || hasColorEdits();
  }

  /**
   * Returns true when lossless {@link MediaMuxer} remux can express all active edits (trim, 90°
   * rotation, mute, and muted-only speed scaling).
   */
  boolean canRemuxFast() {
    return !hasTransformTranscodeEdits()
        && !hasColorEdits()
        && !hasAudioAdjustments()
        && (!hasSpeedEdit() || muted);
  }

  /** Returns true when hardware MediaCodec + GLES transcode is required for export. */
  boolean needsTranscode() {
    return !canRemuxFast();
  }

  VideoEdit copy() {
    VideoEdit out = new VideoEdit();
    out.copyFrom(this);
    return out;
  }

  void copyFrom(VideoEdit other) {
    if (other == null) return;
    durationMs = other.durationMs;
    startMs = other.startMs;
    endMs = other.endMs;
    speed = other.speed;
    rotationDegrees = other.rotationDegrees;
    flipHorizontal = other.flipHorizontal;
    flipVertical = other.flipVertical;
    cropLeft = other.cropLeft;
    cropTop = other.cropTop;
    cropRight = other.cropRight;
    cropBottom = other.cropBottom;
    muted = other.muted;
    volume = other.volume;
    fadeIn = other.fadeIn;
    fadeOut = other.fadeOut;
    brightness = other.brightness;
    contrast = other.contrast;
    saturation = other.saturation;
    look = other.look != null ? other.look : Look.ORIGINAL;
  }

  boolean equalsEdit(VideoEdit other) {
    if (other == null) return false;
    return durationMs == other.durationMs
        && startMs == other.startMs
        && endMs == other.endMs
        && Math.abs(speed - other.speed) < 0.002f
        && rotationDegrees == other.rotationDegrees
        && flipHorizontal == other.flipHorizontal
        && flipVertical == other.flipVertical
        && Math.abs(cropLeft - other.cropLeft) < 0.001f
        && Math.abs(cropTop - other.cropTop) < 0.001f
        && Math.abs(cropRight - other.cropRight) < 0.001f
        && Math.abs(cropBottom - other.cropBottom) < 0.001f
        && muted == other.muted
        && Math.abs(volume - other.volume) < 0.002f
        && fadeIn == other.fadeIn
        && fadeOut == other.fadeOut
        && Math.abs(brightness - other.brightness) < 0.002f
        && Math.abs(contrast - other.contrast) < 0.002f
        && Math.abs(saturation - other.saturation) < 0.002f
        && look == other.look;
  }

  static float clampSpeed(float speed) {
    if (!Float.isFinite(speed) || speed <= 0f) return 1.0f;
    return Math.max(MIN_SPEED, Math.min(MAX_SPEED, speed));
  }

  static long scaleTimestampForSpeedUs(long rebasedUs, float speed) {
    if (rebasedUs <= 0L) return 0L;
    float s = clampSpeed(speed);
    if (Math.abs(s - 1.0f) < 0.001f) return rebasedUs;
    return Math.max(0L, Math.round(rebasedUs / (double) s));
  }

  static int normalizeRotation(int degrees) {
    int mod = ((degrees % 360) + 360) % 360;
    return (((mod + 45) / 90) * 90) % 360;
  }

  static int outputOrientationHint(int sourceRotation, int deltaRotation) {
    return normalizeRotation(normalizeRotation(sourceRotation) + normalizeRotation(deltaRotation));
  }

  static long[] clampTrimRange(long durationMs, long startMs, long endMs, long minDurationMs) {
    long safeDuration = Math.max(0L, durationMs);
    if (safeDuration == 0L) {
      return new long[] {0L, 0L};
    }
    long minDur = Math.max(0L, Math.min(safeDuration, minDurationMs));
    long s = Math.max(0L, Math.min(safeDuration, startMs));
    long e = Math.max(0L, Math.min(safeDuration, endMs));
    if (e < s) {
      long tmp = s;
      s = e;
      e = tmp;
    }
    if (e - s < minDur) {
      e = Math.min(safeDuration, s + minDur);
      if (e - s < minDur) {
        s = Math.max(0L, e - minDur);
      }
    }
    return new long[] {s, e};
  }

  static float[] clampCropRect(
      float left, float top, float right, float bottom, float minSize) {
    float min = Math.max(0.05f, Math.min(0.9f, minSize));
    float l = Float.isFinite(left) ? Math.max(0f, Math.min(1f, left)) : 0f;
    float t = Float.isFinite(top) ? Math.max(0f, Math.min(1f, top)) : 0f;
    float r = Float.isFinite(right) ? Math.max(0f, Math.min(1f, right)) : 1f;
    float b = Float.isFinite(bottom) ? Math.max(0f, Math.min(1f, bottom)) : 1f;
    if (r < l) {
      float tmp = l;
      l = r;
      r = tmp;
    }
    if (b < t) {
      float tmp = t;
      t = b;
      b = tmp;
    }
    if (r - l < min) {
      float cx = (l + r) * 0.5f;
      l = Math.max(0f, Math.min(1f - min, cx - min * 0.5f));
      r = l + min;
    }
    if (b - t < min) {
      float cy = (t + b) * 0.5f;
      t = Math.max(0f, Math.min(1f - min, cy - min * 0.5f));
      b = t + min;
    }
    return new float[] {l, t, r, b};
  }

  static float[] computeAspectCropRect(float orientedAspect, AspectPreset preset) {
    if (preset == null
        || preset.ratio <= 0f
        || !Float.isFinite(orientedAspect)
        || orientedAspect <= 0f) {
      return new float[] {0f, 0f, 1f, 1f};
    }
    float target = preset.ratio;
    if (orientedAspect > target) {
      float w = Math.max(MIN_CROP_SIZE, Math.min(1f, target / orientedAspect));
      float margin = (1f - w) * 0.5f;
      return new float[] {margin, 0f, 1f - margin, 1f};
    }
    float h = Math.max(MIN_CROP_SIZE, Math.min(1f, orientedAspect / target));
    float margin = (1f - h) * 0.5f;
    return new float[] {0f, margin, 1f, 1f - margin};
  }

  /**
   * Computes even encoded pixel dimensions for a cropped region in oriented space, capping the
   * longest edge at {@code maxEdge}.
   */
  static int[] computeEncodedDimensions(
      int orientedW,
      int orientedH,
      float cropL,
      float cropT,
      float cropR,
      float cropB,
      int maxEdge) {
    int safeW = Math.max(64, orientedW);
    int safeH = Math.max(64, orientedH);
    float[] c = clampCropRect(cropL, cropT, cropR, cropB, MIN_CROP_SIZE);
    float cw = Math.max(64f, safeW * (c[2] - c[0]));
    float ch = Math.max(64f, safeH * (c[3] - c[1]));
    int cap = Math.max(128, maxEdge);
    float longest = Math.max(cw, ch);
    if (longest > cap) {
      float scale = cap / longest;
      cw *= scale;
      ch *= scale;
    }
    int outW = Math.max(64, (Math.round(cw) / 2) * 2);
    int outH = Math.max(64, (Math.round(ch) / 2) * 2);
    return new int[] {outW, outH};
  }

  /**
   * Computes signed {@code (scaleX, scaleY)} for an Android {@code View} whose transform order is
   * {@code Rotate * Scale}, so {@code flipH}/{@code flipV} always flip horizontally/vertically in
   * screen space regardless of {@code deltaRotationDeg}.
   */
  static float[] computePreviewScaleXY(
      float fitScale, int deltaRotationDeg, boolean flipH, boolean flipV) {
    float s = Float.isFinite(fitScale) && fitScale > 0f ? fitScale : 1f;
    boolean swapped = normalizeRotation(deltaRotationDeg) % 180 != 0;
    boolean negX = swapped ? flipV : flipH;
    boolean negY = swapped ? flipH : flipV;
    return new float[] {negX ? -s : s, negY ? -s : s};
  }

  /**
   * Maps the 4 output quad corners (BL, BR, TL, TR) in display-oriented cropped space back to
   * OpenGL bottom-left texture coordinates in raw unrotated video buffer space (for multiplying by
   * {@code SurfaceTexture.getTransformMatrix}).
   */
  static float[] computeDisplayToRawGlTexCoords(
      float cropL,
      float cropT,
      float cropR,
      float cropB,
      int totalRotationDeg,
      boolean flipH,
      boolean flipV) {
    float[] c = clampCropRect(cropL, cropT, cropR, cropB, MIN_CROP_SIZE);
    int rot = normalizeRotation(totalRotationDeg);
    // Display-space top-left UV for quad corners: BL(0,1), BR(1,1), TL(0,0), TR(1,0)
    float[][] corners = {{0f, 1f}, {1f, 1f}, {0f, 0f}, {1f, 0f}};
    float[] out = new float[8];
    for (int i = 0; i < 4; i++) {
      float dx = c[0] + corners[i][0] * (c[2] - c[0]);
      float dy = c[1] + corners[i][1] * (c[3] - c[1]);
      if (flipH) dx = 1f - dx;
      if (flipV) dy = 1f - dy;
      float ru;
      float rv;
      switch (rot) {
        case 90 -> {
          ru = dy;
          rv = 1f - dx;
        }
        case 180 -> {
          ru = 1f - dx;
          rv = 1f - dy;
        }
        case 270 -> {
          ru = 1f - dy;
          rv = dx;
        }
        default -> {
          ru = dx;
          rv = dy;
        }
      }
      // OpenGL bottom-left UV for SurfaceTexture transform matrix
      out[i * 2] = ru;
      out[i * 2 + 1] = 1f - rv;
    }
    return out;
  }

  /**
   * Builds a 4x5 Android {@link ColorMatrix} array combining brightness, contrast, saturation, and
   * look preset, shared identically between live preview and GLES shader export.
   */
  static float[] buildColorMatrixValues(
      float brightness, float contrast, float saturation, Look look) {
    float[] m = identityMatrix();
    float b = Float.isFinite(brightness) ? Math.max(-1f, Math.min(1f, brightness)) : 0f;
    float c = Float.isFinite(contrast) ? Math.max(-1f, Math.min(1f, contrast)) : 0f;
    float s = Float.isFinite(saturation) ? Math.max(-1f, Math.min(1f, saturation)) : 0f;

    if (Math.abs(b) > 0.002f) {
      postConcat(m, brightnessMatrix(b * 64f));
    }
    if (Math.abs(c) > 0.002f) {
      float scale = c >= 0f ? (1f + c * 0.7f) : (1f + c * 0.55f);
      postConcat(m, contrastMatrix(scale));
    }
    if (Math.abs(s) > 0.002f) {
      float sat = s >= 0f ? (1f + s * 0.9f) : Math.max(0f, 1f + s);
      postConcat(m, saturationMatrix(sat));
    }
    if (look != null && look != Look.ORIGINAL) {
      switch (look) {
        case VIVID -> {
          postConcat(m, contrastMatrix(1.12f));
          postConcat(m, saturationMatrix(1.30f));
        }
        case WARM -> {
          postConcat(m, scaleMatrix(1.10f, 1.02f, 0.90f));
          postConcat(m, saturationMatrix(1.08f));
        }
        case COOL -> {
          postConcat(m, scaleMatrix(0.92f, 1.01f, 1.12f));
          postConcat(m, contrastMatrix(1.06f));
        }
        case BW -> {
          postConcat(m, saturationMatrix(0f));
          postConcat(m, contrastMatrix(1.12f));
        }
        default -> {}
      }
    }
    return m;
  }

  /** Computes instantaneous audio gain in {@code [0, 2]} including volume and fade ramps. */
  static float computeAudioGainAtUs(
      long outTimeUs,
      long totalOutDurationUs,
      float baseVolume,
      boolean fadeIn,
      boolean fadeOut) {
    float gain = Float.isFinite(baseVolume) ? Math.max(MIN_VOLUME, Math.min(MAX_VOLUME, baseVolume)) : 1f;
    if (totalOutDurationUs <= 0L || gain <= 0f) return gain;
    long maxFadeUs = Math.min(AUDIO_FADE_MS * 1000L, (totalOutDurationUs * 35L) / 100L);
    if (maxFadeUs <= 0L) return gain;
    long t = Math.max(0L, Math.min(totalOutDurationUs, outTimeUs));
    if (fadeIn && t < maxFadeUs) {
      gain *= (float) t / maxFadeUs;
    }
    if (fadeOut && (totalOutDurationUs - t) < maxFadeUs) {
      gain *= (float) (totalOutDurationUs - t) / maxFadeUs;
    }
    return Math.max(0f, Math.min(MAX_VOLUME, gain));
  }

  /** Applies volume gain and fade-in/fade-out in-place to interleaved 16-bit PCM samples. */
  static void applyAudioGainPcm16(
      short[] samples,
      int sampleCount,
      int channels,
      long startFrameIndex,
      int sampleRate,
      long totalOutDurationUs,
      float baseVolume,
      boolean fadeIn,
      boolean fadeOut) {
    if (samples == null || sampleCount <= 0 || channels <= 0 || sampleRate <= 0) return;
    int frames = Math.min(samples.length, sampleCount) / channels;
    for (int f = 0; f < frames; f++) {
      long outUs = ((startFrameIndex + f) * 1_000_000L) / sampleRate;
      float gain = computeAudioGainAtUs(outUs, totalOutDurationUs, baseVolume, fadeIn, fadeOut);
      int base = f * channels;
      for (int ch = 0; ch < channels; ch++) {
        int scaled = Math.round(samples[base + ch] * gain);
        if (scaled > Short.MAX_VALUE) scaled = Short.MAX_VALUE;
        else if (scaled < Short.MIN_VALUE) scaled = Short.MIN_VALUE;
        samples[base + ch] = (short) scaled;
      }
    }
  }

  /**
   * Linearly resamples interleaved 16-bit PCM frames for playback {@code speed} while preserving
   * fractional phase across chunks via {@code phaseRef[0]}.
   */
  static short[] resamplePcm16Chunk(
      short[] input, int inputFrames, int channels, float speed, double[] phaseRef) {
    if (input == null || inputFrames <= 0 || channels <= 0) return new short[0];
    float s = clampSpeed(speed);
    if (Math.abs(s - 1.0f) < 0.001f) {
      short[] copy = new short[inputFrames * channels];
      System.arraycopy(input, 0, copy, 0, copy.length);
      return copy;
    }
    double pos = phaseRef != null && phaseRef.length > 0 ? phaseRef[0] : 0.0;
    int maxOut = Math.max(0, (int) Math.ceil((inputFrames - pos) / s) + 1);
    short[] tmp = new short[maxOut * channels];
    int outFrames = 0;
    while (pos < inputFrames) {
      int idx0 = (int) pos;
      int idx1 = Math.min(inputFrames - 1, idx0 + 1);
      double frac = pos - idx0;
      int inBase0 = idx0 * channels;
      int inBase1 = idx1 * channels;
      int outBase = outFrames * channels;
      for (int ch = 0; ch < channels; ch++) {
        double v = input[inBase0 + ch] * (1.0 - frac) + input[inBase1 + ch] * frac;
        int rounded = (int) Math.round(v);
        if (rounded > Short.MAX_VALUE) rounded = Short.MAX_VALUE;
        else if (rounded < Short.MIN_VALUE) rounded = Short.MIN_VALUE;
        tmp[outBase + ch] = (short) rounded;
      }
      outFrames++;
      pos += s;
    }
    if (phaseRef != null && phaseRef.length > 0) {
      phaseRef[0] = pos - inputFrames;
    }
    if (outFrames == maxOut) return tmp;
    short[] exact = new short[outFrames * channels];
    System.arraycopy(tmp, 0, exact, 0, exact.length);
    return exact;
  }

  static long alignStartToSyncSampleUs(long requestedStartUs, long syncSampleUs, long durationUs) {
    long safeDuration = Math.max(0L, durationUs);
    long clampedReq =
        Math.max(0L, safeDuration > 0L ? Math.min(requestedStartUs, safeDuration) : requestedStartUs);
    if (syncSampleUs < 0L) return clampedReq;
    if (syncSampleUs <= clampedReq) return syncSampleUs;
    return safeDuration > 0L ? Math.min(syncSampleUs, safeDuration) : syncSampleUs;
  }

  static long rebaseTimestampUs(long sampleTimeUs, long baseTimeUs) {
    return Math.max(0L, sampleTimeUs - Math.max(0L, baseTimeUs));
  }

  /**
   * Returns true for leading open-GOP non-sync video frames whose presentation time precedes the
   * aligned keyframe base timestamp (they reference frames before the trim start).
   */
  static boolean shouldSkipLeadingVideoFrame(long sampleTimeUs, long baseTimeUs, boolean isSync) {
    return !isSync && baseTimeUs > 0L && sampleTimeUs < baseTimeUs;
  }

  static long ensureMonotonicAudioPtsUs(long rebasedPtsUs, long lastAudioPtsUs) {
    long pts = Math.max(0L, rebasedPtsUs);
    if (lastAudioPtsUs >= 0L && pts <= lastAudioPtsUs) {
      return lastAudioPtsUs + 1L;
    }
    return pts;
  }

  /**
   * Maps {@link MediaExtractor#getSampleFlags()} bits to {@link MediaCodec.BufferInfo#flags} bits
   * without leaking {@code SAMPLE_FLAG_PARTIAL_FRAME} (4) into {@code BUFFER_FLAG_END_OF_STREAM}
   * (4).
   */
  static int extractorFlagsToCodecFlags(int extractorFlags) {
    int flags = 0;
    if ((extractorFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
      flags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
    }
    if ((extractorFlags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
      flags |= MediaCodec.BUFFER_FLAG_PARTIAL_FRAME;
    }
    return flags;
  }

  static boolean shouldIncludeTrack(String mime, boolean muted) {
    if (mime == null || mime.isEmpty()) return false;
    String lower = mime.toLowerCase(Locale.ROOT);
    if (lower.startsWith("video/")) return true;
    return !muted && lower.startsWith("audio/");
  }

  static OutputSpec selectOutputFormat(List<String> selectedTrackMimes) {
    if (selectedTrackMimes != null) {
      for (String raw : selectedTrackMimes) {
        if (raw == null) continue;
        String mime = raw.toLowerCase(Locale.ROOT);
        if (mime.contains("vp8")
            || mime.contains("vp9")
            || mime.contains("opus")
            || mime.contains("vorbis")) {
          return new OutputSpec(MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM, "video/webm", "webm");
        }
      }
    }
    return new OutputSpec(MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, "video/mp4", "mp4");
  }

  static int computeProgressPercent(long currentSampleUs, long startUs, long endUs) {
    long span = endUs - startUs;
    if (span <= 0L) return 100;
    long elapsed = Math.max(0L, currentSampleUs - startUs);
    long pct = (elapsed * 100L) / span;
    return (int) Math.max(0L, Math.min(100L, pct));
  }

  static String editedFileName(String originalName, long epochSec, String extension) {
    String base = sanitizeBaseName(originalName, "video");
    String ext =
        extension == null || extension.isBlank()
            ? "mp4"
            : extension.replaceAll("[^A-Za-z0-9]+", "").toLowerCase(Locale.ROOT);
    if (ext.isEmpty()) ext = "mp4";
    return base + "_edited_" + Math.max(0L, epochSec) + "." + ext;
  }

  static String frameFileName(String originalName, long frameMs, long epochSec) {
    String base = sanitizeBaseName(originalName, "video");
    return base + "_frame_" + Math.max(0L, frameMs) + "ms_" + Math.max(0L, epochSec) + ".jpg";
  }

  private static String sanitizeBaseName(String originalName, String fallback) {
    String base = originalName == null ? "" : originalName.trim();
    int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
    if (slash >= 0) base = base.substring(slash + 1);
    int dot = base.lastIndexOf('.');
    if (dot > 0) base = base.substring(0, dot);
    base = base.replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^_+|_+$", "");
    if (base.isEmpty()) base = fallback;
    if (base.toLowerCase(Locale.ROOT).endsWith("_edited")) {
      base = base.substring(0, base.length() - "_edited".length());
      if (base.isEmpty()) base = fallback;
    }
    return base;
  }

  static String formatTimeMs(long ms, boolean showTenths) {
    long safe = Math.max(0L, ms);
    if (showTenths) {
      long tenthsTotal = (safe + 50L) / 100L;
      long tenths = tenthsTotal % 10L;
      long totalSec = tenthsTotal / 10L;
      long hours = totalSec / 3600L;
      long minutes = (totalSec % 3600L) / 60L;
      long seconds = totalSec % 60L;
      if (hours > 0L) {
        return String.format(Locale.US, "%d:%02d:%02d.%d", hours, minutes, seconds, tenths);
      }
      return String.format(Locale.US, "%d:%02d.%d", minutes, seconds, tenths);
    }
    long totalSec = (safe + 500L) / 1000L;
    long hours = totalSec / 3600L;
    long minutes = (totalSec % 3600L) / 60L;
    long seconds = totalSec % 60L;
    if (hours > 0L) {
      return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
    }
    return String.format(Locale.US, "%d:%02d", minutes, seconds);
  }

  static String formatSpeed(float speed) {
    float s = clampSpeed(speed);
    if (Math.abs(s - Math.round(s)) < 0.01f) {
      return String.format(Locale.US, "%d×", Math.round(s));
    }
    if (Math.abs(s * 10f - Math.round(s * 10f)) < 0.01f) {
      return String.format(Locale.US, "%.1f×", s);
    }
    return String.format(Locale.US, "%.2f×", s);
  }

  static long[] filmstripTimestampsUs(long durationUs, int count) {
    int n = Math.max(0, count);
    long[] out = new long[n];
    if (n == 0 || durationUs <= 0L) return out;
    for (int i = 0; i < n; i++) {
      out[i] = Math.round(((i + 0.5d) / n) * durationUs);
    }
    return out;
  }

  /**
   * Computes uniform scale for a preview view fitted to {@code (videoW, videoH)} inside {@code
   * (viewW, viewH)} when rotated by {@code deltaRotationDegrees}.
   */
  static float computeRotatedFitScale(
      int viewW, int viewH, int videoW, int videoH, int deltaRotationDegrees) {
    if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return 1f;
    if (normalizeRotation(deltaRotationDegrees) % 180 == 0) return 1f;
    float baseScale = Math.min((float) viewW / videoW, (float) viewH / videoH);
    float fittedW = videoW * baseScale;
    float fittedH = videoH * baseScale;
    if (fittedW <= 0f || fittedH <= 0f) return 1f;
    return Math.min((float) viewW / fittedH, (float) viewH / fittedW);
  }

  /** Parses Android {@link MediaMetadataRetriever#METADATA_KEY_LOCATION} ISO-6709 string. */
  static float[] parseIso6709Location(String iso6709) {
    if (iso6709 == null) return null;
    String s = iso6709.trim();
    if (s.endsWith("/")) s = s.substring(0, s.length() - 1);
    if (s.length() < 4 || (s.charAt(0) != '+' && s.charAt(0) != '-')) return null;
    int split = -1;
    for (int i = 1; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '+' || c == '-') {
        split = i;
        break;
      }
    }
    if (split <= 1 || split >= s.length() - 1) return null;
    int endLon = s.length();
    for (int i = split + 1; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '+' || c == '-') {
        endLon = i;
        break;
      }
    }
    try {
      float lat = Float.parseFloat(s.substring(0, split));
      float lon = Float.parseFloat(s.substring(split, endLon));
      if (!Float.isFinite(lat) || !Float.isFinite(lon)) return null;
      if (lat < -90f || lat > 90f || lon < -180f || lon > 180f) return null;
      return new float[] {lat, lon};
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  /** Unified export entry point routing between fast lossless remux and hardware GLES transcode. */
  static Uri export(
      Context ctx,
      Uri sourceUri,
      String sourceDisplayName,
      VideoEdit edit,
      AtomicBoolean cancelled,
      ExportCallback callback)
      throws IOException {
    if (edit != null && edit.needsTranscode()) {
      return exportTranscode(ctx, sourceUri, sourceDisplayName, edit, cancelled, callback);
    }
    return exportRemux(ctx, sourceUri, sourceDisplayName, edit, cancelled, callback);
  }

  /**
   * Captures the exact video frame at {@code frameTimeMs}, applies current transform (rotate,
   * flip, crop) and color/look edits, and writes a crisp JPEG to {@code Pictures/Rosper}.
   */
  static Uri saveFrameJpeg(
      Context ctx, Uri sourceUri, String sourceDisplayName, long frameTimeMs, VideoEdit edit)
      throws IOException {
    if (ctx == null || sourceUri == null) {
      throw new IOException("Missing video frame parameters");
    }
    Bitmap raw = null;
    Bitmap rendered = null;
    ContentResolver resolver = ctx.getContentResolver();
    Uri pendingUri = null;
    boolean committed = false;
    try {
      try (MediaMetadataRetriever mmr = new MediaMetadataRetriever()) {
        mmr.setDataSource(ctx, sourceUri);
        long timeUs = Math.max(0L, frameTimeMs) * 1000L;
        raw = mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST);
        if (raw == null) {
          raw = mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
        }
      } catch (RuntimeException e) {
        throw new IOException("Couldn’t decode frame", e);
      }
      if (raw == null) {
        throw new IOException("Couldn’t decode video frame");
      }
      rendered = renderEditedFrame(raw, edit);

      String displayName =
          frameFileName(sourceDisplayName, frameTimeMs, System.currentTimeMillis() / 1000L);
      ContentValues values = new ContentValues();
      values.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
      values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
      values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Rosper");
      values.put(MediaStore.Images.Media.IS_PENDING, 1);

      pendingUri =
          resolver.insert(
              MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
      if (pendingUri == null) {
        throw new IOException("MediaStore insert returned null");
      }
      try (OutputStream out = resolver.openOutputStream(pendingUri)) {
        if (out == null || !rendered.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
          throw new IOException("Failed to write frame JPEG");
        }
      }
      ContentValues ready = new ContentValues(1);
      ready.put(MediaStore.Images.Media.IS_PENDING, 0);
      resolver.update(pendingUri, ready, null, null);
      committed = true;
      return pendingUri;
    } finally {
      if (rendered != null && rendered != raw && !rendered.isRecycled()) rendered.recycle();
      if (raw != null && !raw.isRecycled()) raw.recycle();
      if (!committed && pendingUri != null) {
        try {
          resolver.delete(pendingUri, null, null);
        } catch (RuntimeException ignored) {
        }
      }
    }
  }

  private static Bitmap renderEditedFrame(Bitmap src, VideoEdit edit) {
    if (edit == null) return src;
    int rot = normalizeRotation(edit.rotationDegrees);
    boolean swap = rot % 180 != 0;
    int orientedW = swap ? src.getHeight() : src.getWidth();
    int orientedH = swap ? src.getWidth() : src.getHeight();
    float[] c =
        clampCropRect(edit.cropLeft, edit.cropTop, edit.cropRight, edit.cropBottom, MIN_CROP_SIZE);
    int outW = Math.max(1, Math.round(orientedW * (c[2] - c[0])));
    int outH = Math.max(1, Math.round(orientedH * (c[3] - c[1])));

    Bitmap out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(out);
    Matrix m = new Matrix();
    m.postTranslate(-src.getWidth() * 0.5f, -src.getHeight() * 0.5f);
    if (rot != 0) m.postRotate(rot);
    m.postScale(edit.flipHorizontal ? -1f : 1f, edit.flipVertical ? -1f : 1f);
    m.postTranslate(orientedW * 0.5f - c[0] * orientedW, orientedH * 0.5f - c[1] * orientedH);

    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    if (edit.hasColorEdits()) {
      ColorMatrix cm =
          new ColorMatrix(
              buildColorMatrixValues(
                  edit.brightness, edit.contrast, edit.saturation, edit.look));
      paint.setColorFilter(new ColorMatrixColorFilter(cm));
    }
    canvas.drawBitmap(src, m, paint);
    return out;
  }

  /**
   * Losslessly remuxes the source video to a new MediaStore entry under {@code Movies/Rosper},
   * trimming to {@code [startMs, endMs]} on a keyframe boundary, rebasing timestamps to {@code 0}
   * (with speed scaling when muted), updating the orientation hint, and optionally dropping audio.
   * Returns {@code null} if cancelled.
   */
  static Uri exportRemux(
      Context ctx,
      Uri sourceUri,
      String sourceDisplayName,
      VideoEdit edit,
      AtomicBoolean cancelled,
      ExportCallback callback)
      throws IOException {
    if (ctx == null || sourceUri == null || edit == null) {
      throw new IOException("Missing video export parameters");
    }
    if (isCancelled(cancelled)) return null;

    int sourceRotation = 0;
    boolean hasRetrieverRotation = false;
    long probedDurationMs = edit.durationMs;
    float[] location = null;
    try (MediaMetadataRetriever mmr = new MediaMetadataRetriever()) {
      mmr.setDataSource(ctx, sourceUri);
      String rotStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
      if (rotStr != null) {
        try {
          sourceRotation = normalizeRotation(Integer.parseInt(rotStr.trim()));
          hasRetrieverRotation = true;
        } catch (NumberFormatException ignored) {
        }
      }
      String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
      if (durStr != null) {
        try {
          long d = Long.parseLong(durStr.trim());
          if (d > 0L) probedDurationMs = d;
        } catch (NumberFormatException ignored) {
        }
      }
      location =
          parseIso6709Location(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION));
    } catch (IOException | RuntimeException ignored) {
    }

    if (isCancelled(cancelled)) return null;

    long effectiveDurationMs = Math.max(probedDurationMs, edit.durationMs);
    long[] clampedMs = clampTrimRange(effectiveDurationMs, edit.startMs, edit.endMs, MIN_TRIM_MS);
    long requestedStartUs = clampedMs[0] * 1000L;
    long requestedEndUs =
        (effectiveDurationMs > 0L && clampedMs[1] < effectiveDurationMs)
            ? clampedMs[1] * 1000L
            : -1L;
    long progressEndUs =
        requestedEndUs > 0L
            ? requestedEndUs
            : Math.max(requestedStartUs + 1L, effectiveDurationMs * 1000L);
    float speedScale = edit.muted ? clampSpeed(edit.speed) : 1.0f;

    MediaExtractor extractor = new MediaExtractor();
    MediaMuxer muxer = null;
    ParcelFileDescriptor outPfd = null;
    ContentResolver resolver = ctx.getContentResolver();
    Uri pendingUri = null;
    boolean muxerStarted = false;
    boolean committed = false;

    try {
      extractor.setDataSource(ctx, sourceUri, null);
      int trackCount = extractor.getTrackCount();
      int videoTrackIndex = -1;
      int audioTrackIndex = -1;
      MediaFormat videoFormat = null;
      MediaFormat audioFormat = null;
      String videoMime = null;
      String audioMime = null;
      int maxInputSize = DEFAULT_BUFFER_SIZE;

      for (int i = 0; i < trackCount; i++) {
        MediaFormat fmt = extractor.getTrackFormat(i);
        String mime = fmt.getString(MediaFormat.KEY_MIME);
        if (!shouldIncludeTrack(mime, edit.muted)) continue;
        String lower = mime.toLowerCase(Locale.ROOT);
        if (lower.startsWith("video/") && videoTrackIndex < 0) {
          videoTrackIndex = i;
          videoFormat = fmt;
          videoMime = mime;
          maxInputSize = Math.max(maxInputSize, readMaxInputSize(fmt));
        } else if (lower.startsWith("audio/") && audioTrackIndex < 0) {
          audioTrackIndex = i;
          audioFormat = fmt;
          audioMime = mime;
          maxInputSize = Math.max(maxInputSize, readMaxInputSize(fmt));
        }
      }

      if (videoTrackIndex < 0 || videoFormat == null) {
        throw new IOException("No video track found");
      }
      if (!hasRetrieverRotation && videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
        try {
          sourceRotation = normalizeRotation(videoFormat.getInteger(MediaFormat.KEY_ROTATION));
        } catch (RuntimeException ignored) {
        }
      }

      if (isCancelled(cancelled)) return null;

      extractor.selectTrack(videoTrackIndex);
      extractor.seekTo(
          Math.max(0L, requestedStartUs),
          requestedStartUs > 0L
              ? MediaExtractor.SEEK_TO_PREVIOUS_SYNC
              : MediaExtractor.SEEK_TO_CLOSEST_SYNC);
      long syncSampleUs = -1L;
      boolean videoHasSyncFlags = false;
      long firstVideoSampleUs = extractor.getSampleTime();
      if (firstVideoSampleUs >= 0L) {
        if ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
          syncSampleUs = firstVideoSampleUs;
          videoHasSyncFlags = true;
        } else {
          for (int probe = 0; probe < 120; probe++) {
            long t = extractor.getSampleTime();
            if (t < 0L || (requestedEndUs > 0L && t > requestedEndUs)) break;
            if ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
              syncSampleUs = t;
              videoHasSyncFlags = true;
              break;
            }
            if (!extractor.advance()) break;
          }
        }
      }
      long baseTimeUs =
          videoHasSyncFlags
              ? alignStartToSyncSampleUs(requestedStartUs, syncSampleUs, effectiveDurationMs * 1000L)
              : Math.max(0L, firstVideoSampleUs);

      OutputSpec spec =
          selectOutputFormat(
              audioMime != null ? List.of(videoMime, audioMime) : List.of(videoMime));
      String displayName =
          editedFileName(sourceDisplayName, System.currentTimeMillis() / 1000L, spec.extension());

      ContentValues values = new ContentValues();
      values.put(MediaStore.Video.Media.DISPLAY_NAME, displayName);
      values.put(MediaStore.Video.Media.MIME_TYPE, spec.mimeType());
      values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Rosper");
      values.put(MediaStore.Video.Media.IS_PENDING, 1);

      pendingUri =
          resolver.insert(
              MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
      if (pendingUri == null) {
        throw new IOException("MediaStore insert returned null");
      }

      outPfd = resolver.openFileDescriptor(pendingUri, "rw");
      if (outPfd == null) {
        throw new IOException("Could not open output video descriptor");
      }

      muxer = new MediaMuxer(outPfd.getFileDescriptor(), spec.muxerFormat());
      muxer.setOrientationHint(outputOrientationHint(sourceRotation, edit.rotationDegrees));
      if (location != null) {
        try {
          muxer.setLocation(location[0], location[1]);
        } catch (IllegalArgumentException ignored) {
        }
      }

      int muxerVideoTrack = muxer.addTrack(videoFormat);
      int muxerAudioTrack = -1;
      if (audioTrackIndex >= 0 && audioFormat != null) {
        try {
          muxerAudioTrack = muxer.addTrack(audioFormat);
        } catch (IllegalArgumentException e) {
          throw new IOException("Unsupported audio format for fast export", e);
        }
      }

      muxer.start();
      muxerStarted = true;

      if (muxerAudioTrack >= 0) {
        extractor.selectTrack(audioTrackIndex);
      }
      extractor.seekTo(baseTimeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

      int bufCap = Math.max(MIN_BUFFER_SIZE, Math.min(MAX_BUFFER_SIZE, maxInputSize));
      ByteBuffer[] bufRef = new ByteBuffer[] {ByteBuffer.allocateDirect(bufCap)};
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      boolean videoStarted = !videoHasSyncFlags;
      boolean videoDone = false;
      boolean audioDone = muxerAudioTrack < 0;
      long writtenVideoSamples = 0L;
      long lastAudioPtsUs = -1L;
      int lastReportedPct = -1;

      if (callback != null) callback.onProgress(0);

      while (!videoDone || !audioDone) {
        if (isCancelled(cancelled)) return null;

        int sampleTrack = extractor.getSampleTrackIndex();
        if (sampleTrack < 0) break;

        long sampleTimeUs = extractor.getSampleTime();
        if (sampleTimeUs < 0L) {
          if (!extractor.advance()) break;
          continue;
        }

        if (sampleTrack == videoTrackIndex) {
          if (videoDone) {
            if (!extractor.advance()) break;
            continue;
          }
          int rawFlags = extractor.getSampleFlags();
          boolean isSync = (rawFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
          if (!videoStarted) {
            if (sampleTimeUs + 1_000L < baseTimeUs || !isSync) {
              if (!extractor.advance()) break;
              continue;
            }
            if (sampleTimeUs < baseTimeUs) {
              baseTimeUs = sampleTimeUs;
            }
            videoStarted = true;
          } else if (shouldSkipLeadingVideoFrame(sampleTimeUs, baseTimeUs, isSync)) {
            if (!extractor.advance()) break;
            continue;
          }
          if (requestedEndUs > 0L && sampleTimeUs > requestedEndUs) {
            videoDone = true;
            extractor.unselectTrack(videoTrackIndex);
            continue;
          }
          int sampleSize = readSampleWithResize(extractor, bufRef);
          if (sampleSize < 0) {
            videoDone = true;
            extractor.unselectTrack(videoTrackIndex);
            continue;
          }
          info.offset = 0;
          info.size = sampleSize;
          info.presentationTimeUs =
              scaleTimestampForSpeedUs(rebaseTimestampUs(sampleTimeUs, baseTimeUs), speedScale);
          info.flags = extractorFlagsToCodecFlags(rawFlags);
          muxer.writeSampleData(muxerVideoTrack, bufRef[0], info);
          writtenVideoSamples++;

          if (callback != null) {
            int pct =
                Math.min(99, computeProgressPercent(sampleTimeUs, baseTimeUs, progressEndUs));
            if (pct != lastReportedPct) {
              lastReportedPct = pct;
              callback.onProgress(pct);
            }
          }
          if (!extractor.advance()) break;
        } else if (sampleTrack == audioTrackIndex && muxerAudioTrack >= 0) {
          if (audioDone) {
            if (!extractor.advance()) break;
            continue;
          }
          if (sampleTimeUs < baseTimeUs) {
            if (!extractor.advance()) break;
            continue;
          }
          if (requestedEndUs > 0L && sampleTimeUs > requestedEndUs) {
            audioDone = true;
            extractor.unselectTrack(audioTrackIndex);
            continue;
          }
          int rawFlags = extractor.getSampleFlags();
          int sampleSize = readSampleWithResize(extractor, bufRef);
          if (sampleSize < 0) {
            audioDone = true;
            extractor.unselectTrack(audioTrackIndex);
            continue;
          }
          long outPts =
              ensureMonotonicAudioPtsUs(
                  rebaseTimestampUs(sampleTimeUs, baseTimeUs), lastAudioPtsUs);
          lastAudioPtsUs = outPts;
          info.offset = 0;
          info.size = sampleSize;
          info.presentationTimeUs = outPts;
          info.flags = extractorFlagsToCodecFlags(rawFlags);
          muxer.writeSampleData(muxerAudioTrack, bufRef[0], info);
          if (!extractor.advance()) break;
        } else {
          if (!extractor.advance()) break;
        }
      }

      if (isCancelled(cancelled)) return null;
      if (writtenVideoSamples <= 0L) {
        throw new IOException("No video frames found in selected trim range");
      }

      muxer.stop();
      muxerStarted = false;
      muxer.release();
      muxer = null;
      outPfd.close();
      outPfd = null;

      ContentValues ready = new ContentValues(1);
      ready.put(MediaStore.Video.Media.IS_PENDING, 0);
      resolver.update(pendingUri, ready, null, null);
      committed = true;
      if (callback != null) callback.onProgress(100);
      return pendingUri;
    } catch (RuntimeException e) {
      throw new IOException(e.getMessage() != null ? e.getMessage() : "Video export failed", e);
    } finally {
      try {
        extractor.release();
      } catch (RuntimeException ignored) {
      }
      if (muxer != null) {
        if (muxerStarted) {
          try {
            muxer.stop();
          } catch (RuntimeException ignored) {
          }
        }
        try {
          muxer.release();
        } catch (RuntimeException ignored) {
        }
      }
      if (outPfd != null) {
        try {
          outPfd.close();
        } catch (IOException | RuntimeException ignored) {
        }
      }
      if (!committed && pendingUri != null) {
        try {
          resolver.delete(pendingUri, null, null);
        } catch (RuntimeException ignored) {
        }
      }
    }
  }

  /**
   * Hardware {@link MediaCodec} + EGL/GLES 2.0 Surface transcode pipeline supporting crop, flip,
   * 90° rotation, color/look grading, playback speed, and audio volume/fade/resampling.
   */
  static Uri exportTranscode(
      Context ctx,
      Uri sourceUri,
      String sourceDisplayName,
      VideoEdit edit,
      AtomicBoolean cancelled,
      ExportCallback callback)
      throws IOException {
    if (ctx == null || sourceUri == null || edit == null) {
      throw new IOException("Missing video export parameters");
    }
    if (isCancelled(cancelled)) return null;

    int sourceRotation = 0;
    boolean hasRetrieverRotation = false;
    long probedDurationMs = edit.durationMs;
    float[] location = null;
    try (MediaMetadataRetriever mmr = new MediaMetadataRetriever()) {
      mmr.setDataSource(ctx, sourceUri);
      String rotStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
      if (rotStr != null) {
        try {
          sourceRotation = normalizeRotation(Integer.parseInt(rotStr.trim()));
          hasRetrieverRotation = true;
        } catch (NumberFormatException ignored) {
        }
      }
      String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
      if (durStr != null) {
        try {
          long d = Long.parseLong(durStr.trim());
          if (d > 0L) probedDurationMs = d;
        } catch (NumberFormatException ignored) {
        }
      }
      location =
          parseIso6709Location(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION));
    } catch (IOException | RuntimeException ignored) {
    }

    if (isCancelled(cancelled)) return null;

    long effectiveDurationMs = Math.max(probedDurationMs, edit.durationMs);
    long[] clampedMs = clampTrimRange(effectiveDurationMs, edit.startMs, edit.endMs, MIN_TRIM_MS);
    long startUs = clampedMs[0] * 1000L;
    long endUs =
        (effectiveDurationMs > 0L && clampedMs[1] < effectiveDurationMs)
            ? clampedMs[1] * 1000L
            : Math.max(startUs + 1_000L, effectiveDurationMs * 1000L);
    float speed = clampSpeed(edit.speed);
    long expectedOutDurUs = scaleTimestampForSpeedUs(Math.max(1_000L, endUs - startUs), speed);

    if (callback != null) callback.onProgress(0);

    // Inspect tracks first
    MediaExtractor probeExtractor = new MediaExtractor();
    int videoTrackIndex = -1;
    int audioTrackIndex = -1;
    MediaFormat srcVideoFormat = null;
    MediaFormat srcAudioFormat = null;
    try {
      probeExtractor.setDataSource(ctx, sourceUri, null);
      int n = probeExtractor.getTrackCount();
      for (int i = 0; i < n; i++) {
        MediaFormat fmt = probeExtractor.getTrackFormat(i);
        String mime = fmt.getString(MediaFormat.KEY_MIME);
        if (!shouldIncludeTrack(mime, edit.muted)) continue;
        String lower = mime.toLowerCase(Locale.ROOT);
        if (lower.startsWith("video/") && videoTrackIndex < 0) {
          videoTrackIndex = i;
          srcVideoFormat = fmt;
        } else if (lower.startsWith("audio/") && audioTrackIndex < 0) {
          audioTrackIndex = i;
          srcAudioFormat = fmt;
        }
      }
    } finally {
      probeExtractor.release();
    }

    if (videoTrackIndex < 0 || srcVideoFormat == null) {
      throw new IOException("No video track found");
    }
    if (!hasRetrieverRotation && srcVideoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
      try {
        sourceRotation = normalizeRotation(srcVideoFormat.getInteger(MediaFormat.KEY_ROTATION));
      } catch (RuntimeException ignored) {
      }
    }

    int rawW = srcVideoFormat.getInteger(MediaFormat.KEY_WIDTH);
    int rawH = srcVideoFormat.getInteger(MediaFormat.KEY_HEIGHT);
    int totalRot = outputOrientationHint(sourceRotation, edit.rotationDegrees);
    int orientedW = (totalRot % 180 != 0) ? rawH : rawW;
    int orientedH = (totalRot % 180 != 0) ? rawW : rawH;
    int[] outDims =
        computeEncodedDimensions(
            orientedW,
            orientedH,
            edit.cropLeft,
            edit.cropTop,
            edit.cropRight,
            edit.cropBottom,
            MAX_TRANSCODE_EDGE);
    int outW = outDims[0];
    int outH = outDims[1];

    int srcFps = 30;
    try {
      if (srcVideoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
        srcFps = Math.max(15, Math.min(120, srcVideoFormat.getInteger(MediaFormat.KEY_FRAME_RATE)));
      }
    } catch (RuntimeException ignored) {
    }
    int targetBitrate =
        Math.max(
            2_500_000,
            Math.min(20_000_000, Math.round(outW * outH * Math.min(60, srcFps) * 0.14f)));

    // Step 1: Prepare audio if kept and modified (volume/fade/speed) into a temp AAC .m4a file
    File tempAudioFile = null;
    boolean needsAudioTranscode =
        audioTrackIndex >= 0 && (edit.hasAudioAdjustments() || edit.hasSpeedEdit());
    boolean copyOriginalAudio = audioTrackIndex >= 0 && !needsAudioTranscode;

    ContentResolver resolver = ctx.getContentResolver();
    Uri pendingUri = null;
    ParcelFileDescriptor outPfd = null;
    MediaMuxer muxer = null;
    boolean muxerStarted = false;
    boolean committed = false;

    MediaExtractor videoExtractor = null;
    MediaExtractor audioCopyExtractor = null;
    MediaCodec videoDecoder = null;
    MediaCodec videoEncoder = null;
    GlTranscodeSurface glSurface = null;
    Surface encoderInputSurface = null;
    Surface decoderOutputSurface = null;
    HandlerThread frameThread = null;

    try {
      if (needsAudioTranscode) {
        tempAudioFile = File.createTempFile("rosper_audio_", ".m4a", ctx.getCacheDir());
        boolean ok =
            transcodeAudioToTempM4a(
                ctx,
                sourceUri,
                audioTrackIndex,
                startUs,
                endUs,
                expectedOutDurUs,
                speed,
                edit.volume,
                edit.fadeIn,
                edit.fadeOut,
                tempAudioFile,
                cancelled,
                pct -> {
                  if (callback != null) callback.onProgress(Math.min(15, (pct * 15) / 100));
                });
        if (!ok || isCancelled(cancelled)) return null;
      }

      MediaFormat readyAudioFormat = null;
      int audioCopyTrackIdx = -1;
      if (tempAudioFile != null && tempAudioFile.length() > 0L) {
        audioCopyExtractor = new MediaExtractor();
        audioCopyExtractor.setDataSource(tempAudioFile.getAbsolutePath());
        for (int i = 0; i < audioCopyExtractor.getTrackCount(); i++) {
          MediaFormat f = audioCopyExtractor.getTrackFormat(i);
          String m = f.getString(MediaFormat.KEY_MIME);
          if (m != null && m.toLowerCase(Locale.ROOT).startsWith("audio/")) {
            audioCopyTrackIdx = i;
            readyAudioFormat = f;
            break;
          }
        }
      } else if (copyOriginalAudio && srcAudioFormat != null) {
        audioCopyExtractor = new MediaExtractor();
        audioCopyExtractor.setDataSource(ctx, sourceUri, null);
        audioCopyTrackIdx = audioTrackIndex;
        readyAudioFormat = srcAudioFormat;
      }

      if (isCancelled(cancelled)) return null;

      // Step 2: Create pending MediaStore MP4 entry
      String displayName =
          editedFileName(sourceDisplayName, System.currentTimeMillis() / 1000L, "mp4");
      ContentValues values = new ContentValues();
      values.put(MediaStore.Video.Media.DISPLAY_NAME, displayName);
      values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
      values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Rosper");
      values.put(MediaStore.Video.Media.IS_PENDING, 1);

      pendingUri =
          resolver.insert(
              MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
      if (pendingUri == null) throw new IOException("MediaStore insert returned null");

      outPfd = resolver.openFileDescriptor(pendingUri, "rw");
      if (outPfd == null) throw new IOException("Could not open output video descriptor");

      muxer = new MediaMuxer(outPfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
      // Orientation is baked upright into the GLES-rendered frames.
      muxer.setOrientationHint(0);
      if (location != null) {
        try {
          muxer.setLocation(location[0], location[1]);
        } catch (IllegalArgumentException ignored) {
        }
      }

      // Step 3: Configure H.264 hardware encoder + EGL/GLES 2.0 Surface
      videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
      try {
        MediaCodecInfo.VideoCapabilities caps =
            videoEncoder
                .getCodecInfo()
                .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                .getVideoCapabilities();
        if (caps != null && !caps.isSizeSupported(outW, outH)) {
          int wAlign = Math.max(2, caps.getWidthAlignment());
          int hAlign = Math.max(2, caps.getHeightAlignment());
          int maxW = caps.getSupportedWidths().getUpper();
          int maxH = caps.getSupportedHeights().getUpper();
          float down = Math.min(1f, Math.min((float) maxW / outW, (float) maxH / outH));
          outW = Math.max(64, (Math.round(outW * down) / wAlign) * wAlign);
          outH = Math.max(64, (Math.round(outH * down) / hAlign) * hAlign);
        }
      } catch (RuntimeException ignored) {
      }

      MediaFormat encFormat =
          MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH);
      encFormat.setInteger(
          MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
      encFormat.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate);
      encFormat.setInteger(MediaFormat.KEY_FRAME_RATE, Math.min(60, srcFps));
      encFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
      videoEncoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
      encoderInputSurface = videoEncoder.createInputSurface();
      videoEncoder.start();

      frameThread = new HandlerThread("rosper-gl-frame");
      frameThread.start();
      Handler frameHandler = new Handler(frameThread.getLooper());

      float[] texCoords =
          computeDisplayToRawGlTexCoords(
              edit.cropLeft,
              edit.cropTop,
              edit.cropRight,
              edit.cropBottom,
              totalRot,
              edit.flipHorizontal,
              edit.flipVertical);
      float[] colorMat =
          buildColorMatrixValues(edit.brightness, edit.contrast, edit.saturation, edit.look);
      glSurface = new GlTranscodeSurface(encoderInputSurface, texCoords, colorMat, frameHandler);
      decoderOutputSurface = glSurface.decoderSurface();

      // Step 4: Configure video decoder with rotation cleared so GLES controls orientation cleanly
      videoExtractor = new MediaExtractor();
      videoExtractor.setDataSource(ctx, sourceUri, null);
      videoExtractor.selectTrack(videoTrackIndex);
      MediaFormat decFormat = videoExtractor.getTrackFormat(videoTrackIndex);
      decFormat.setInteger(MediaFormat.KEY_ROTATION, 0);
      String videoMime = decFormat.getString(MediaFormat.KEY_MIME);
      if (videoMime == null) throw new IOException("Missing video MIME type");

      videoDecoder = MediaCodec.createDecoderByType(videoMime);
      videoDecoder.configure(decFormat, decoderOutputSurface, null, 0);
      videoDecoder.start();

      videoExtractor.seekTo(
          Math.max(0L, startUs),
          startUs > 0L
              ? MediaExtractor.SEEK_TO_PREVIOUS_SYNC
              : MediaExtractor.SEEK_TO_CLOSEST_SYNC);

      // Step 5: Decode -> GLES Render -> Encode -> Mux loop
      MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
      MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
      int muxerVideoTrack = -1;
      int muxerAudioTrack = -1;
      boolean inputDone = false;
      boolean decoderDone = false;
      boolean encoderDone = false;
      long renderedFrames = 0L;
      long lastOutPtsUs = -1L;
      int progressBase = needsAudioTranscode ? 15 : 0;
      int progressSpan = readyAudioFormat != null ? (92 - progressBase) : (99 - progressBase);
      int lastReportedPct = -1;

      while (!encoderDone) {
        if (isCancelled(cancelled)) return null;

        // 5a. Feed decoder input
        if (!inputDone) {
          int inIdx = videoDecoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
          if (inIdx >= 0) {
            ByteBuffer inBuf = videoDecoder.getInputBuffer(inIdx);
            if (inBuf != null) {
              inBuf.clear();
              int size = videoExtractor.readSampleData(inBuf, 0);
              long sampleTimeUs = videoExtractor.getSampleTime();
              if (size < 0 || (endUs > 0L && sampleTimeUs > endUs + 500_000L)) {
                videoDecoder.queueInputBuffer(
                    inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                inputDone = true;
              } else {
                int flags = extractorFlagsToCodecFlags(videoExtractor.getSampleFlags());
                videoDecoder.queueInputBuffer(inIdx, 0, size, sampleTimeUs, flags);
                if (!videoExtractor.advance()) {
                  // Next dequeue will send EOS cleanly
                }
              }
            }
          }
        }

        // 5b. Drain decoder output -> render via GLES onto encoder Surface
        if (!decoderDone) {
          int outIdx = videoDecoder.dequeueOutputBuffer(decInfo, CODEC_TIMEOUT_US);
          if (outIdx >= 0) {
            boolean eos = (decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            boolean inRange =
                decInfo.size > 0
                    && decInfo.presentationTimeUs >= startUs
                    && decInfo.presentationTimeUs <= endUs;
            if (inRange) {
              long outPtsUs =
                  scaleTimestampForSpeedUs(decInfo.presentationTimeUs - startUs, speed);
              if (outPtsUs <= lastOutPtsUs) {
                outPtsUs = lastOutPtsUs + 1L;
              }
              lastOutPtsUs = outPtsUs;
              videoDecoder.releaseOutputBuffer(outIdx, true);
              if (glSurface.awaitAndDrawFrame(outW, outH, outPtsUs * 1000L)) {
                renderedFrames++;
              }
              if (callback != null) {
                int rawPct = computeProgressPercent(decInfo.presentationTimeUs, startUs, endUs);
                int pct = Math.min(92, progressBase + (rawPct * progressSpan) / 100);
                if (pct != lastReportedPct) {
                  lastReportedPct = pct;
                  callback.onProgress(pct);
                }
              }
            } else {
              videoDecoder.releaseOutputBuffer(outIdx, false);
            }
            if (eos || decInfo.presentationTimeUs > endUs) {
              videoEncoder.signalEndOfInputStream();
              decoderDone = true;
            }
          }
        }

        // 5c. Drain encoder output -> MediaMuxer
        while (true) {
          int encIdx =
              videoEncoder.dequeueOutputBuffer(encInfo, decoderDone ? CODEC_TIMEOUT_US : 0L);
          if (encIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
            break;
          } else if (encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            if (!muxerStarted) {
              muxerVideoTrack = muxer.addTrack(videoEncoder.getOutputFormat());
              if (readyAudioFormat != null && audioCopyTrackIdx >= 0) {
                try {
                  muxerAudioTrack = muxer.addTrack(readyAudioFormat);
                } catch (IllegalArgumentException ignored) {
                  muxerAudioTrack = -1;
                }
              }
              muxer.start();
              muxerStarted = true;
            }
          } else if (encIdx >= 0) {
            ByteBuffer encBuf = videoEncoder.getOutputBuffer(encIdx);
            boolean config = (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            if (!config && encInfo.size > 0 && encBuf != null && muxerStarted) {
              encBuf.position(encInfo.offset);
              encBuf.limit(encInfo.offset + encInfo.size);
              muxer.writeSampleData(muxerVideoTrack, encBuf, encInfo);
            }
            videoEncoder.releaseOutputBuffer(encIdx, false);
            if (eos) {
              encoderDone = true;
              break;
            }
          }
        }
      }

      if (isCancelled(cancelled)) return null;
      if (renderedFrames <= 0L || !muxerStarted) {
        throw new IOException("No video frames rendered in selected trim range");
      }

      // Step 6: Mux audio track (either transcoded temp M4A or lossless original audio)
      if (muxerAudioTrack >= 0 && audioCopyExtractor != null && audioCopyTrackIdx >= 0) {
        audioCopyExtractor.selectTrack(audioCopyTrackIdx);
        long audioBaseUs = tempAudioFile != null ? 0L : startUs;
        long audioLimitUs = tempAudioFile != null ? -1L : endUs;
        if (audioBaseUs > 0L) {
          audioCopyExtractor.seekTo(audioBaseUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        }
        ByteBuffer[] audioBufRef = new ByteBuffer[] {ByteBuffer.allocateDirect(MIN_BUFFER_SIZE)};
        MediaCodec.BufferInfo aInfo = new MediaCodec.BufferInfo();
        long lastAudioPtsUs = -1L;
        while (true) {
          if (isCancelled(cancelled)) return null;
          long pts = audioCopyExtractor.getSampleTime();
          if (pts < 0L) break;
          if (pts < audioBaseUs) {
            if (!audioCopyExtractor.advance()) break;
            continue;
          }
          if (audioLimitUs > 0L && pts > audioLimitUs) break;
          int size = readSampleWithResize(audioCopyExtractor, audioBufRef);
          if (size < 0) break;
          long outPts =
              ensureMonotonicAudioPtsUs(rebaseTimestampUs(pts, audioBaseUs), lastAudioPtsUs);
          lastAudioPtsUs = outPts;
          aInfo.offset = 0;
          aInfo.size = size;
          aInfo.presentationTimeUs = outPts;
          aInfo.flags = extractorFlagsToCodecFlags(audioCopyExtractor.getSampleFlags());
          muxer.writeSampleData(muxerAudioTrack, audioBufRef[0], aInfo);
          if (!audioCopyExtractor.advance()) break;
        }
      }

      if (isCancelled(cancelled)) return null;

      muxer.stop();
      muxerStarted = false;
      muxer.release();
      muxer = null;
      outPfd.close();
      outPfd = null;

      ContentValues ready = new ContentValues(1);
      ready.put(MediaStore.Video.Media.IS_PENDING, 0);
      resolver.update(pendingUri, ready, null, null);
      committed = true;
      if (callback != null) callback.onProgress(100);
      return pendingUri;
    } catch (RuntimeException e) {
      throw new IOException(e.getMessage() != null ? e.getMessage() : "Video export failed", e);
    } finally {
      releaseCodecQuietly(videoDecoder);
      releaseCodecQuietly(videoEncoder);
      if (glSurface != null) glSurface.release();
      if (decoderOutputSurface != null) {
        try {
          decoderOutputSurface.release();
        } catch (RuntimeException ignored) {
        }
      }
      if (encoderInputSurface != null) {
        try {
          encoderInputSurface.release();
        } catch (RuntimeException ignored) {
        }
      }
      if (frameThread != null) {
        frameThread.quitSafely();
      }
      if (videoExtractor != null) {
        try {
          videoExtractor.release();
        } catch (RuntimeException ignored) {
        }
      }
      if (audioCopyExtractor != null) {
        try {
          audioCopyExtractor.release();
        } catch (RuntimeException ignored) {
        }
      }
      if (muxer != null) {
        if (muxerStarted) {
          try {
            muxer.stop();
          } catch (RuntimeException ignored) {
          }
        }
        try {
          muxer.release();
        } catch (RuntimeException ignored) {
        }
      }
      if (outPfd != null) {
        try {
          outPfd.close();
        } catch (IOException | RuntimeException ignored) {
        }
      }
      if (tempAudioFile != null) {
        //noinspection ResultOfMethodCallIgnored
        tempAudioFile.delete();
      }
      if (!committed && pendingUri != null) {
        try {
          resolver.delete(pendingUri, null, null);
        } catch (RuntimeException ignored) {
        }
      }
    }
  }

  private static boolean transcodeAudioToTempM4a(
      Context ctx,
      Uri sourceUri,
      int audioTrackIndex,
      long startUs,
      long endUs,
      long totalOutDurationUs,
      float speed,
      float volume,
      boolean fadeIn,
      boolean fadeOut,
      File outFile,
      AtomicBoolean cancelled,
      ExportCallback callback)
      throws IOException {
    MediaExtractor extractor = new MediaExtractor();
    MediaCodec decoder = null;
    MediaCodec encoder = null;
    MediaMuxer audioMuxer = null;
    boolean muxerStarted = false;
    try {
      extractor.setDataSource(ctx, sourceUri, null);
      extractor.selectTrack(audioTrackIndex);
      MediaFormat inFmt = extractor.getTrackFormat(audioTrackIndex);
      String inMime = inFmt.getString(MediaFormat.KEY_MIME);
      if (inMime == null) return false;
      int sampleRate = inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
      int channels = inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);

      decoder = MediaCodec.createDecoderByType(inMime);
      decoder.configure(inFmt, null, null, 0);
      decoder.start();

      MediaFormat encFmt =
          MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels);
      encFmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
      encFmt.setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE);
      encFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024);
      encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
      encoder.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
      encoder.start();

      audioMuxer =
          new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
      extractor.seekTo(Math.max(0L, startUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

      MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
      MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
      boolean inputDone = false;
      boolean decoderDone = false;
      boolean encoderInputDone = false;
      boolean encoderDone = false;
      int muxerTrack = -1;
      long outFramesWritten = 0L;
      double[] phaseRef = {0.0};
      short[] pendingPcm = null;
      int pendingOffset = 0;

      while (!encoderDone) {
        if (isCancelled(cancelled)) return false;

        if (!inputDone) {
          int inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
          if (inIdx >= 0) {
            ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
            if (inBuf != null) {
              inBuf.clear();
              int size = extractor.readSampleData(inBuf, 0);
              long pts = extractor.getSampleTime();
              if (size < 0 || (endUs > 0L && pts > endUs)) {
                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                inputDone = true;
              } else {
                decoder.queueInputBuffer(
                    inIdx, 0, size, pts, extractorFlagsToCodecFlags(extractor.getSampleFlags()));
                extractor.advance();
              }
            }
          }
        }

        // Decode PCM when we don't have leftover samples waiting for encoder input
        if (!decoderDone && (pendingPcm == null || pendingOffset >= pendingPcm.length)) {
          int outIdx = decoder.dequeueOutputBuffer(decInfo, CODEC_TIMEOUT_US);
          if (outIdx >= 0) {
            boolean eos = (decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            ByteBuffer outBuf = decoder.getOutputBuffer(outIdx);
            if (decInfo.size > 0
                && outBuf != null
                && decInfo.presentationTimeUs >= startUs
                && decInfo.presentationTimeUs <= endUs) {
              outBuf.position(decInfo.offset);
              outBuf.limit(decInfo.offset + decInfo.size);
              int sampleCount = decInfo.size / 2;
              short[] pcm = new short[sampleCount];
              ShortBuffer sb = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
              sb.get(pcm);
              int inFrames = sampleCount / Math.max(1, channels);
              short[] processed =
                  resamplePcm16Chunk(pcm, inFrames, channels, speed, phaseRef);
              applyAudioGainPcm16(
                  processed,
                  processed.length,
                  channels,
                  outFramesWritten,
                  sampleRate,
                  totalOutDurationUs,
                  volume,
                  fadeIn,
                  fadeOut);
              pendingPcm = processed;
              pendingOffset = 0;
              if (callback != null) {
                callback.onProgress(
                    computeProgressPercent(decInfo.presentationTimeUs, startUs, endUs));
              }
            }
            decoder.releaseOutputBuffer(outIdx, false);
            if (eos || decInfo.presentationTimeUs > endUs) {
              decoderDone = true;
            }
          }
        }

        // Feed encoder input from pendingPcm
        if (!encoderInputDone) {
          if (pendingPcm != null && pendingOffset < pendingPcm.length) {
            int encInIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
            if (encInIdx >= 0) {
              ByteBuffer encInBuf = encoder.getInputBuffer(encInIdx);
              if (encInBuf != null) {
                encInBuf.clear();
                int maxShorts = encInBuf.remaining() / 2;
                int availShorts = pendingPcm.length - pendingOffset;
                int toWrite = Math.min(maxShorts, availShorts);
                // Keep whole frames aligned to channel count
                toWrite = (toWrite / Math.max(1, channels)) * Math.max(1, channels);
                if (toWrite > 0) {
                  encInBuf
                      .order(ByteOrder.LITTLE_ENDIAN)
                      .asShortBuffer()
                      .put(pendingPcm, pendingOffset, toWrite);
                  long ptsUs = (outFramesWritten * 1_000_000L) / Math.max(1, sampleRate);
                  encoder.queueInputBuffer(encInIdx, 0, toWrite * 2, ptsUs, 0);
                  pendingOffset += toWrite;
                  outFramesWritten += toWrite / Math.max(1, channels);
                } else {
                  pendingOffset = pendingPcm.length;
                }
              }
            }
          } else if (decoderDone) {
            int encInIdx = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US);
            if (encInIdx >= 0) {
              long ptsUs = (outFramesWritten * 1_000_000L) / Math.max(1, sampleRate);
              encoder.queueInputBuffer(
                  encInIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
              encoderInputDone = true;
            }
          }
        }

        // Drain encoder output
        while (true) {
          int encOutIdx =
              encoder.dequeueOutputBuffer(encInfo, encoderInputDone ? CODEC_TIMEOUT_US : 0L);
          if (encOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
            break;
          } else if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            if (!muxerStarted) {
              muxerTrack = audioMuxer.addTrack(encoder.getOutputFormat());
              audioMuxer.start();
              muxerStarted = true;
            }
          } else if (encOutIdx >= 0) {
            ByteBuffer encOutBuf = encoder.getOutputBuffer(encOutIdx);
            boolean config = (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            if (!config && encInfo.size > 0 && encOutBuf != null && muxerStarted) {
              encOutBuf.position(encInfo.offset);
              encOutBuf.limit(encInfo.offset + encInfo.size);
              audioMuxer.writeSampleData(muxerTrack, encOutBuf, encInfo);
            }
            encoder.releaseOutputBuffer(encOutIdx, false);
            if (eos) {
              encoderDone = true;
              break;
            }
          }
        }
      }

      if (muxerStarted) {
        audioMuxer.stop();
        muxerStarted = false;
      }
      return outFramesWritten > 0L;
    } catch (RuntimeException e) {
      throw new IOException("Audio processing failed", e);
    } finally {
      releaseCodecQuietly(decoder);
      releaseCodecQuietly(encoder);
      try {
        extractor.release();
      } catch (RuntimeException ignored) {
      }
      if (audioMuxer != null) {
        if (muxerStarted) {
          try {
            audioMuxer.stop();
          } catch (RuntimeException ignored) {
          }
        }
        try {
          audioMuxer.release();
        } catch (RuntimeException ignored) {
        }
      }
    }
  }

  /** Lightweight EGL14 + GLES 2.0 SurfaceTexture renderer for MediaCodec transcode. */
  private static final class GlTranscodeSurface implements SurfaceTexture.OnFrameAvailableListener {
    private static final String VERTEX_SHADER =
        "uniform mat4 uSTMatrix;\n"
            + "attribute vec4 aPosition;\n"
            + "attribute vec4 aTexCoord;\n"
            + "varying vec2 vTexCoord;\n"
            + "void main() {\n"
            + "  gl_Position = aPosition;\n"
            + "  vTexCoord = (uSTMatrix * aTexCoord).xy;\n"
            + "}\n";

    private static final String FRAGMENT_SHADER =
        "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\n"
            + "varying vec2 vTexCoord;\n"
            + "uniform samplerExternalOES sTexture;\n"
            + "uniform mat4 uColorMat;\n"
            + "uniform vec4 uColorOffset;\n"
            + "void main() {\n"
            + "  vec4 c = texture2D(sTexture, vTexCoord);\n"
            + "  vec3 rgb = clamp((uColorMat * vec4(c.rgb, 1.0)).rgb + uColorOffset.rgb, 0.0, 1.0);\n"
            + "  gl_FragColor = vec4(rgb, 1.0);\n"
            + "}\n";

    private static final float[] QUAD_POSITIONS = {
      -1f, -1f,
      1f, -1f,
      -1f, 1f,
      1f, 1f
    };

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int program;
    private int textureId;
    private int aPositionLoc;
    private int aTexCoordLoc;
    private int uSTMatrixLoc;
    private int uColorMatLoc;
    private int uColorOffsetLoc;
    private final FloatBuffer posBuffer;
    private final FloatBuffer texBuffer;
    private final float[] stMatrix = new float[16];
    private final float[] glColorMat = new float[16];
    private final float[] glColorOffset = new float[4];
    private final Object frameSync = new Object();
    private boolean frameAvailable;
    private SurfaceTexture surfaceTexture;
    private Surface decoderSurface;

    GlTranscodeSurface(
        Surface encoderSurface, float[] texCoords, float[] colorMatrix20, Handler frameHandler)
        throws IOException {
      posBuffer = toDirectFloatBuffer(QUAD_POSITIONS);
      texBuffer = toDirectFloatBuffer(texCoords);
      // Convert row-major 4x5 Android ColorMatrix into column-major GLSL mat4 + normalized vec4 offset
      for (int row = 0; row < 4; row++) {
        for (int col = 0; col < 4; col++) {
          glColorMat[col * 4 + row] = colorMatrix20[row * 5 + col];
        }
        glColorOffset[row] = colorMatrix20[row * 5 + 4] / 255f;
      }

      display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
      if (display == EGL14.EGL_NO_DISPLAY) throw new IOException("No EGL display");
      int[] version = new int[2];
      if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
        throw new IOException("EGL init failed");
      }
      int[] attribList = {
        EGL14.EGL_RED_SIZE, 8,
        EGL14.EGL_GREEN_SIZE, 8,
        EGL14.EGL_BLUE_SIZE, 8,
        EGL14.EGL_ALPHA_SIZE, 8,
        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
        0x3142, 1, // EGL_RECORDABLE_ANDROID
        EGL14.EGL_NONE
      };
      EGLConfig[] configs = new EGLConfig[1];
      int[] numConfigs = new int[1];
      if (!EGL14.eglChooseConfig(display, attribList, 0, configs, 0, 1, numConfigs, 0)
          || numConfigs[0] <= 0) {
        throw new IOException("No recordable EGL config");
      }
      int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
      context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
      if (context == EGL14.EGL_NO_CONTEXT) throw new IOException("EGL context failed");
      int[] surfAttribs = {EGL14.EGL_NONE};
      eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], encoderSurface, surfAttribs, 0);
      if (eglSurface == EGL14.EGL_NO_SURFACE) throw new IOException("EGL window surface failed");
      if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
        throw new IOException("eglMakeCurrent failed");
      }

      int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
      int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
      program = GLES20.glCreateProgram();
      GLES20.glAttachShader(program, vs);
      GLES20.glAttachShader(program, fs);
      GLES20.glLinkProgram(program);
      GLES20.glDeleteShader(vs);
      GLES20.glDeleteShader(fs);
      int[] linkStatus = new int[1];
      GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0);
      if (linkStatus[0] != GLES20.GL_TRUE) {
        throw new IOException("GL shader link failed");
      }

      aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition");
      aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord");
      uSTMatrixLoc = GLES20.glGetUniformLocation(program, "uSTMatrix");
      uColorMatLoc = GLES20.glGetUniformLocation(program, "uColorMat");
      uColorOffsetLoc = GLES20.glGetUniformLocation(program, "uColorOffset");

      int[] textures = new int[1];
      GLES20.glGenTextures(1, textures, 0);
      textureId = textures[0];
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
      GLES20.glTexParameterf(
          GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
      GLES20.glTexParameterf(
          GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
      GLES20.glTexParameteri(
          GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
      GLES20.glTexParameteri(
          GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

      surfaceTexture = new SurfaceTexture(textureId);
      surfaceTexture.setOnFrameAvailableListener(this, frameHandler);
      decoderSurface = new Surface(surfaceTexture);
    }

    Surface decoderSurface() {
      return decoderSurface;
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
      synchronized (frameSync) {
        frameAvailable = true;
        frameSync.notifyAll();
      }
    }

    boolean awaitAndDrawFrame(int width, int height, long presentationTimeNs) {
      synchronized (frameSync) {
        long deadline = System.currentTimeMillis() + 2500L;
        while (!frameAvailable) {
          long rem = deadline - System.currentTimeMillis();
          if (rem <= 0L) return false;
          try {
            frameSync.wait(rem);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
          }
        }
        frameAvailable = false;
      }

      surfaceTexture.updateTexImage();
      surfaceTexture.getTransformMatrix(stMatrix);

      GLES20.glViewport(0, 0, width, height);
      GLES20.glClearColor(0f, 0f, 0f, 1f);
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
      GLES20.glUseProgram(program);

      GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);

      posBuffer.position(0);
      GLES20.glEnableVertexAttribArray(aPositionLoc);
      GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, posBuffer);

      texBuffer.position(0);
      GLES20.glEnableVertexAttribArray(aTexCoordLoc);
      GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texBuffer);

      GLES20.glUniformMatrix4fv(uSTMatrixLoc, 1, false, stMatrix, 0);
      GLES20.glUniformMatrix4fv(uColorMatLoc, 1, false, glColorMat, 0);
      GLES20.glUniform4fv(uColorOffsetLoc, 1, glColorOffset, 0);

      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

      EGLExt.eglPresentationTimeANDROID(display, eglSurface, presentationTimeNs);
      EGL14.eglSwapBuffers(display, eglSurface);
      return true;
    }

    void release() {
      if (surfaceTexture != null) {
        try {
          surfaceTexture.release();
        } catch (RuntimeException ignored) {
        }
        surfaceTexture = null;
      }
      if (display != EGL14.EGL_NO_DISPLAY) {
        EGL14.eglMakeCurrent(
            display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (program != 0) {
          GLES20.glDeleteProgram(program);
          program = 0;
        }
        if (textureId != 0) {
          GLES20.glDeleteTextures(1, new int[] {textureId}, 0);
          textureId = 0;
        }
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
          EGL14.eglDestroySurface(display, eglSurface);
          eglSurface = EGL14.EGL_NO_SURFACE;
        }
        if (context != EGL14.EGL_NO_CONTEXT) {
          EGL14.eglDestroyContext(display, context);
          context = EGL14.EGL_NO_CONTEXT;
        }
        EGL14.eglTerminate(display);
        display = EGL14.EGL_NO_DISPLAY;
      }
    }

    private static int compileShader(int type, String src) throws IOException {
      int shader = GLES20.glCreateShader(type);
      GLES20.glShaderSource(shader, src);
      GLES20.glCompileShader(shader);
      int[] compiled = new int[1];
      GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
      if (compiled[0] == 0) {
        String log = GLES20.glGetShaderInfoLog(shader);
        GLES20.glDeleteShader(shader);
        throw new IOException("GL shader compile failed: " + log);
      }
      return shader;
    }

    private static FloatBuffer toDirectFloatBuffer(float[] data) {
      FloatBuffer fb =
          ByteBuffer.allocateDirect(data.length * 4)
              .order(ByteOrder.nativeOrder())
              .asFloatBuffer();
      fb.put(data);
      fb.position(0);
      return fb;
    }
  }

  private static void releaseCodecQuietly(MediaCodec codec) {
    if (codec == null) return;
    try {
      codec.stop();
    } catch (RuntimeException ignored) {
    }
    try {
      codec.release();
    } catch (RuntimeException ignored) {
    }
  }

  private static boolean isCancelled(AtomicBoolean cancelled) {
    return cancelled != null && cancelled.get();
  }

  private static int readMaxInputSize(MediaFormat fmt) {
    try {
      if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
        int val = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE);
        if (val > 0) return val;
      }
    } catch (RuntimeException ignored) {
    }
    return DEFAULT_BUFFER_SIZE;
  }

  private static int readSampleWithResize(MediaExtractor extractor, ByteBuffer[] bufRef) {
    while (true) {
      ByteBuffer buf = bufRef[0];
      buf.clear();
      try {
        return extractor.readSampleData(buf, 0);
      } catch (IllegalArgumentException tooSmall) {
        long needed = extractor.getSampleSize();
        int nextCap;
        if (needed > buf.capacity() && needed <= MAX_BUFFER_SIZE) {
          nextCap = (int) needed;
        } else if (buf.capacity() < MAX_BUFFER_SIZE) {
          nextCap = Math.min(MAX_BUFFER_SIZE, buf.capacity() * 2);
        } else {
          throw tooSmall;
        }
        bufRef[0] = ByteBuffer.allocateDirect(nextCap);
      }
    }
  }

  private static float[] identityMatrix() {
    return new float[] {
      1f, 0f, 0f, 0f, 0f,
      0f, 1f, 0f, 0f, 0f,
      0f, 0f, 1f, 0f, 0f,
      0f, 0f, 0f, 1f, 0f
    };
  }

  private static float[] scaleMatrix(float r, float g, float b) {
    return new float[] {
      r, 0f, 0f, 0f, 0f,
      0f, g, 0f, 0f, 0f,
      0f, 0f, b, 0f, 0f,
      0f, 0f, 0f, 1f, 0f
    };
  }

  private static float[] brightnessMatrix(float offset) {
    return new float[] {
      1f, 0f, 0f, 0f, offset,
      0f, 1f, 0f, 0f, offset,
      0f, 0f, 1f, 0f, offset,
      0f, 0f, 0f, 1f, 0f
    };
  }

  private static float[] contrastMatrix(float scale) {
    float t = 127.5f * (1f - scale);
    return new float[] {
      scale, 0f, 0f, 0f, t,
      0f, scale, 0f, 0f, t,
      0f, 0f, scale, 0f, t,
      0f, 0f, 0f, 1f, 0f
    };
  }

  private static float[] saturationMatrix(float sat) {
    float invSat = 1f - sat;
    float r = 0.213f * invSat;
    float g = 0.715f * invSat;
    float b = 0.072f * invSat;
    return new float[] {
      r + sat, g, b, 0f, 0f,
      r, g + sat, b, 0f, 0f,
      r, g, b + sat, 0f, 0f,
      0f, 0f, 0f, 1f, 0f
    };
  }

  private static void postConcat(float[] dst, float[] left) {
    float[] right = dst.clone();
    for (int row = 0; row < 4; row++) {
      int ro = row * 5;
      for (int col = 0; col < 5; col++) {
        float sum =
            left[ro] * right[col]
                + left[ro + 1] * right[col + 5]
                + left[ro + 2] * right[col + 10]
                + left[ro + 3] * right[col + 15];
        if (col == 4) sum += left[ro + 4];
        dst[ro + col] = sum;
      }
    }
  }
}
