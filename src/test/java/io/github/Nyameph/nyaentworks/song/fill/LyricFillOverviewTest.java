package io.github.Nyameph.nyaentworks.song.fill;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 填词概述的落库口径：首尾空白折掉、空串存 null、最多 511 个字。 */
class LyricFillOverviewTest {

    @Test
    void normalizeOverview_trimsAndKeepsInnerLineBreaks() {
        assertEquals("第一行\n第二行", LyricFillService.normalizeOverview(" \n第一行\n第二行 \n"));
    }

    @Test
    void normalizeOverview_blankBecomesNull() {
        assertNull(LyricFillService.normalizeOverview(null));
        assertNull(LyricFillService.normalizeOverview(" \r\n\t "));
    }

    @Test
    void normalizeOverview_accepts511AndRejects512() {
        String max = "字".repeat(LyricFillService.OVERVIEW_MAX_CHARS);
        assertEquals(max, LyricFillService.normalizeOverview(max));
        assertThrows(IllegalArgumentException.class,
                () -> LyricFillService.normalizeOverview(max + "多"));
    }
}
