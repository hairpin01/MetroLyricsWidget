package io.github.hairpin01.metrolistlyricswidget;

import static org.junit.Assert.assertEquals;
import java.util.Arrays;
import org.junit.Test;

public final class RealtimeLyricsTest {
    private final LyricLine line = new LyricLine(1000L, "one two", false, Arrays.asList(
            new LyricToken("one", 1000L, 1200L, 0, 3),
            new LyricToken("two", 1200L, 1500L, 4, 7)));

    private int activeStart(long realtimeMs) {
        long position = MetroBridge.positionOrFallback(realtimeMs, () -> 1000L);
        return MetroBridge.KaraokeFrame.at(line, position).activeStart;
    }

    @Test public void advancesWordsWhileBackgroundFlowStaysFrozen() {
        assertEquals(0, activeStart(1199L));
        assertEquals(4, activeStart(1200L));
        assertEquals(-1, activeStart(1500L));
    }

    @Test public void pauseAndBackwardSeekUseActualPosition() {
        assertEquals(4, activeStart(1350L));
        assertEquals(4, activeStart(1350L));
        assertEquals(0, activeStart(1020L));
        assertEquals(-1, activeStart(0L));
    }

    @Test public void validClockSkipsFallbackEvenAtZero() {
        assertEquals(0L, MetroBridge.positionOrFallback(0L, () -> { throw new AssertionError(); }));
    }

    @Test public void missingOrInvalidClockUsesFlow() {
        assertEquals(730L, MetroBridge.positionOrFallback(null, () -> 730L));
        assertEquals(840L, MetroBridge.positionOrFallback(-1L, () -> 840L));
    }
}
