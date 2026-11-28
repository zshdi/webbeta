package com.fongmi.android.tv.ui.adapter;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 原生播放页画质芯片当前生效环契约：必须与其他芯片一致走 state_activated。 */
public class QualityFocusRingTest {

    private static final String ADAPTER =
            "app/src/leanback/java/com/fongmi/android/tv/ui/adapter/QualityAdapter.java";
    private static final String SELECTOR =
            "app/src/leanback/res/drawable/selector_video_item.xml";

    @Test
    public void qualityMustMarkCurrentItemActivated() throws Exception {
        String source = read(ADAPTER);
        assertTrue("quality must compute current item", source.contains("boolean current = result.getUrl().getPosition() == position;"));
        assertTrue("current quality must set activated", source.contains("setActivated(current);"));
        assertTrue("selected must stay for marquee", source.contains("setSelected(current);"));
        int activated = source.indexOf("setActivated(current);");
        int selected = source.indexOf("setSelected(current);");
        assertTrue("activated should be set", activated >= 0);
        assertTrue("marquee selected should be set", selected >= 0);
    }

    @Test
    public void selectorMustRenderCurrentRingViaActivated() throws Exception {
        String selector = read(SELECTOR);
        assertTrue("selector must have state_activated ring", selector.contains("android:state_activated=\"true\""));
        assertTrue("activated ring must use tvCurrentRing", selector.contains("?attr/tvCurrentRing"));
        assertTrue("focused ring must use tvFocusRing", selector.contains("?attr/tvFocusRing"));
        // state_selected 必须无描边，否则跑马灯项会被误认成当前项。
        int selected = selector.indexOf("android:state_selected=\"true\"");
        int activated = selector.indexOf("android:state_activated=\"true\"");
        assertTrue("activated must precede selected", activated >= 0 && activated < selected);
    }

    private static String read(String path) throws Exception {
        Path direct = Path.of(path);
        if (Files.exists(direct)) return Files.readString(direct, StandardCharsets.UTF_8);
        return Files.readString(Path.of(path.substring("app/".length())), StandardCharsets.UTF_8);
    }
}