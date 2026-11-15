package com.fongmi.android.tv.ui.activity;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Source-contract regression for TV episode segment focus on long dramas.
 *
 * <p>Ported from Silent1566/webhtv#563 (merged upstream). The segment row is a
 * {@code HorizontalGridView}: once there are enough segments (~300+ episodes at 40 per
 * segment) the row recycles, so a visible child index is no longer an adapter position.
 * Using {@code indexOfChild}/{@code getChildAt} drifts the focus ring by a screenful and
 * makes the highest segments unreachable from both directions.</p>
 *
 * <p>Upstream ships a Robolectric device test, but its generated
 * {@code ActivityVideoBinding} constructor assumes that fork's layout field order
 * ({@code views[3] = grid}); this fork's activity_video.xml has a different order, so
 * that fixture cannot be reused verbatim. These checks pin the production contract
 * without depending on generated bindings.</p>
 */
public class VideoActivityArrayFocusSourceTest {

    @Test
    public void focusedSegmentUsesAdapterPositionNotVisibleChildIndex() throws Exception {
        String source = source();
        int start = source.indexOf("private int focusedArrayPosition() {");
        assertTrue("VideoActivity must keep the focused-segment helper", start >= 0);
        String method = source.substring(start, source.indexOf("\n    }", start) + 6);

        assertTrue("focus must be resolved by adapter position (recycling-safe)",
                method.contains("mBinding.array.getChildAdapterPosition(focus)"));
        assertFalse("a visible child index drifts once the row recycles",
                method.contains("indexOfChild(focus)"));
    }

    @Test
    public void arrayFocusTargetsAdapterHolderAndGuardsStaleFallback() throws Exception {
        String source = source();
        int start = source.indexOf("private void applyArrayFocus(int position) {");
        assertTrue("VideoActivity must keep the focus-apply helper", start >= 0);
        String method = source.substring(start, source.indexOf("\n    }", start) + 6);

        assertTrue("immediate request must use the adapter-position holder",
                method.contains("mBinding.array.findViewHolderForAdapterPosition(position)"));
        assertFalse("getChildAt(position) is a visible index, not an adapter position",
                method.contains("getChildAt(position)"));
        assertTrue("posted fallback must not steal focus after the user leaves the row",
                method.contains("!isFocusInside(mBinding.array)"));
        assertTrue("posted fallback must not override a newer grid selection",
                method.contains("mBinding.array.getSelectedPosition() != position"));
        assertTrue("posted fallback must also use the adapter-position holder",
                method.contains("RecyclerView.ViewHolder next = mBinding.array.findViewHolderForAdapterPosition(position)"));
    }

    private String source() throws Exception {
        Path path = Path.of("src", "leanback", "java", "com", "fongmi", "android", "tv", "ui", "activity", "VideoActivity.java");
        if (!Files.isRegularFile(path)) path = Path.of("app").resolve(path);
        return Files.readString(path, StandardCharsets.UTF_8);
    }
}
