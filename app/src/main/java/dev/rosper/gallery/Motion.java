package dev.rosper.gallery;

import android.view.animation.Interpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;

/** Shared Material 3 motion curves and velocity-preserving physical helpers. */
final class Motion {
  static final Interpolator EMPHASIZED = new PathInterpolator(0.2f, 0f, 0f, 1f);
  static final Interpolator EMPHASIZED_DECELERATE = new PathInterpolator(0.05f, 0.7f, 0.1f, 1f);
  static final Interpolator EMPHASIZED_ACCELERATE = new PathInterpolator(0.3f, 0f, 0.8f, 0.15f);
  static final Interpolator DECELERATE = new PathInterpolator(0f, 0f, 0.2f, 1f);
  static final Interpolator SPRING_POP = new OvershootInterpolator(1.6f);

  private static final float RUBBER_BAND_SLOPE = 1.8f;
  private static final float SPRING_OMEGA = 6.5f;
  private static final float MOMENTUM_DECAY = 5.0f;
  private static final float MOMENTUM_PEAK = 0.0605f;

  private Motion() {}

  /**
   * Hyperbolic edge resistance that starts responsive and asymptotically approaches {@code limit}.
   */
  static float rubberBand(float offset, float limit) {
    if (offset == 0f || limit <= 0f) return 0f;
    float abs = Math.abs(offset);
    float pulled = limit * (1f - 1f / (1f + abs / (limit * RUBBER_BAND_SLOPE)));
    return Math.copySign(pulled, offset);
  }

  /** Inverse of {@link #rubberBand(float, float)} for resuming an interrupted edge drag. */
  static float unRubberBand(float shown, float limit) {
    if (shown == 0f || limit <= 0f) return 0f;
    float abs = Math.min(Math.abs(shown), limit * 0.94f);
    float ratio = abs / limit;
    float raw = limit * RUBBER_BAND_SLOPE * (ratio / (1f - ratio));
    return Math.copySign(raw, shown);
  }

  /**
   * Critically damped progress curve in {@code [0, 1]} that preserves initial release velocity
   * without overshooting the target.
   */
  static Interpolator settle(float distance, float velocity, int durationMs) {
    if (Math.abs(distance) < 0.001f || durationMs <= 0) return EMPHASIZED;
    float durationSec = durationMs / 1000f;
    float vNorm = Math.max(-2.5f, Math.min(6.2f, velocity * durationSec / distance));
    float endResidual = (float) (Math.exp(-SPRING_OMEGA) * (1.0 + (SPRING_OMEGA - vNorm)));
    return u -> {
      if (u <= 0f) return 0f;
      if (u >= 1f) return 1f;
      float residual =
          (float) (Math.exp(-SPRING_OMEGA * u) * (1.0 + (SPRING_OMEGA - vNorm) * u))
              - endResidual * u * u;
      return 1f - residual;
    };
  }

  /**
   * Smooth exponential velocity carry offset that starts with exact release velocity and lands at
   * 0.
   */
  static float momentumDrift(float u, float velocity, float durationSec, float maxDrift) {
    if (u <= 0f || u >= 1f || velocity == 0f || durationSec <= 0f || maxDrift <= 0f) return 0f;
    float maxLead = maxDrift / MOMENTUM_PEAK;
    float lead = Math.max(-maxLead, Math.min(maxLead, velocity * durationSec));
    return lead * u * (float) Math.exp(-MOMENTUM_DECAY * u) * (1f - u);
  }

  /** Smoothstep easing for continuous alpha/blend transitions. */
  static float smoothstep(float t) {
    float clamped = Math.max(0f, Math.min(1f, t));
    return clamped * clamped * (3f - 2f * clamped);
  }
}
