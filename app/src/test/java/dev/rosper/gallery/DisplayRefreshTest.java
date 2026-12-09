package dev.rosper.gallery;

import static org.junit.Assert.*;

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
}
