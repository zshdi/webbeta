package com.fongmi.android.tv.player.exo;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 片尾跳过提前量与切集判定（History.isEndingReached）必须同口径。
 *
 * <p>整剧共享的片尾值在短集上可能超过 {@code Constant.getOpEdLimit(duration)}：此时切集端判为
 * 跨集错配、永不切集；预载端若仍按该值提前，窗口恒真会白预载下一集。这里钉住预载提前量的口径。
 */
public class NextEpisodeEndingLeadTest {

    @Test
    public void noEndingOrUnknownDurationMeansNoLead() {
        assertEquals(0, NextEpisodePreload.effectiveEndingLead(0, 120_000));
        assertEquals(0, NextEpisodePreload.effectiveEndingLead(1_800_000, 0));
        assertEquals(0, NextEpisodePreload.effectiveEndingLead(-1, 120_000));
    }

    @Test
    public void inRangeEndingIsUsedAsLead() {
        // 3 分钟短集：getOpEdLimit=3min，设 1min 片尾合法，提前量即 1min。
        assertEquals(60_000, NextEpisodePreload.effectiveEndingLead(180_000, 60_000));
        // 45 分钟正片：getOpEdLimit=10min，设 10min 片尾合法，提前量即 10min。
        assertEquals(600_000, NextEpisodePreload.effectiveEndingLead(2_700_000, 600_000));
    }

    @Test
    public void sharedEndingOverTheEpisodeLimitIsIgnored() {
        // 整剧共享：45 分钟正片上设的 10min 片尾，切到 3 分钟短集时超限（limit=3min），
        // 切集端不会提前切集，预载提前量也必须归零，避免窗口恒真白预载。
        assertEquals(0, NextEpisodePreload.effectiveEndingLead(180_000, 600_000));
        // 同样，20 分钟集（limit=6min）上套 8min 片尾亦超限。
        assertEquals(0, NextEpisodePreload.effectiveEndingLead(1_200_000, 480_000));
    }

    @Test
    public void leadNeverEatsTheWholeEpisode() {
        // 极短片：合法 ending 接近整集时仍保留至少 5 秒切集点，避免窗口恒真。
        // 40 秒片 getOpEdLimit=3min，ending=40s 合法（<=limit），提前量被 duration-5s 收敛到 35s。
        assertEquals(35_000, NextEpisodePreload.effectiveEndingLead(40_000, 40_000));
    }
}
