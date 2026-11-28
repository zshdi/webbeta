package com.fongmi.android.tv.setting;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

/**
 * 搜索范围记忆契约（手机/TV 两端一致）：
 * <ol>
 *   <li>Setting 提供统一存储键，缺省行为 all（老用户零变化）；</li>
 *   <li>用户手动选范围时写入记忆（全部/当前站/分组）；</li>
 *   <li>进入搜索页时从记忆恢复，且当前站/分组失效时回退；</li>
 *   <li>带 siteKey 的「本站搜索」入口强制当前站但不得写记忆，避免污染下次普通搜索。</li>
 * </ol>
 */
public class SearchScopeMemoryContractTest {

    private static final String SETTING =
            "app/src/main/java/com/fongmi/android/tv/setting/Setting.java";
    private static final String MOBILE =
            "app/src/mobile/java/com/fongmi/android/tv/ui/fragment/SearchFragment.java";
    private static final String TV =
            "app/src/leanback/java/com/fongmi/android/tv/ui/activity/SearchActivity.java";

    @Test
    public void settingStoresScopeWithAllDefault() throws Exception {
        String s = read(SETTING);
        assertTrue(s.contains("public static String getSearchScope()"));
        assertTrue(s.contains("public static void putSearchScope(String scope)"));
        assertTrue(s.contains("SEARCH_SCOPE_ALL = \"all\""));
        assertTrue(s.contains("SEARCH_SCOPE_CURRENT = \"current\""));
        assertTrue(s.contains("SEARCH_SCOPE_GROUP_PREFIX = \"group=\""));
        assertTrue("缺省回退 all", s.contains("TextUtils.isEmpty(scope) ? SEARCH_SCOPE_ALL : scope"));
    }

    @Test
    public void bothEndsPersistOnManualSelection() throws Exception {
        for (String path : new String[]{MOBILE, TV}) {
            String s = withoutComments(read(path));
            assertTrue(path + " 须在手动选择时写记忆", s.contains("putSearchScope"));
            assertTrue(path + " 须写当前站", s.contains("putSearchScope(Setting.SEARCH_SCOPE_CURRENT)"));
            assertTrue(path + " 须写分组", s.contains("SEARCH_SCOPE_GROUP_PREFIX + "));
            assertTrue(path + " 须写全部", s.contains("putSearchScope(Setting.SEARCH_SCOPE_ALL)"));
        }
    }

    @Test
    public void bothEndsRestoreWithFallback() throws Exception {
        for (String path : new String[]{MOBILE, TV}) {
            String s = withoutComments(read(path));
            assertTrue(path + " 须恢复记忆", s.contains("restoreSearchScope()"));
            assertTrue(path + " 恢复时校验当前站可搜索", s.contains("site.isSearchable()"));
            assertTrue(path + " 恢复时校验分组仍存在", s.contains("groups.contains(group)"));
            int restore = s.indexOf("private void restoreSearchScope()");
            assertTrue(path + " 须有恢复方法", restore >= 0);
            int siteKeyGate = s.indexOf("mCurrentSite = !TextUtils.isEmpty(getSiteKey());");
            assertTrue(path + " 须按 siteKey 决定是否恢复", siteKeyGate >= 0 && siteKeyGate < restore);
        }
    }

    @Test
    public void siteKeyEntryMustNotWriteMemory() throws Exception {
        for (String path : new String[]{MOBILE, TV}) {
            String s = withoutComments(read(path));
            // 恢复/写入只在 !mCurrentSite（无 siteKey）分支之后触发，本站搜索入口不经过 selectScope 写记忆。
            assertTrue(path + " 须以无 siteKey 为前提恢复", s.contains("if (!mCurrentSite) restoreSearchScope();"));
        }
    }

    private static String withoutComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)//.*$", " ");
    }

    private static String read(String path) throws Exception {
        Path direct = Path.of(path);
        if (Files.exists(direct)) return Files.readString(direct, StandardCharsets.UTF_8);
        return Files.readString(Path.of("..").resolve(path), StandardCharsets.UTF_8);
    }
}