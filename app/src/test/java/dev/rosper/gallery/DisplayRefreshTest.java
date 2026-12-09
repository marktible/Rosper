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
}
