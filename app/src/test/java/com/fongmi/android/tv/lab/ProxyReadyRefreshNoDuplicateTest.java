package com.fongmi.android.tv.lab;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

/**
 * 冷启动时 mihomo 代理就绪补刷不能把「已经拿到内容的源」再刷一次。
 *
 * <p>py / T4 短剧源常见「无首页、只有分类」：{@code homeContent} 返回空，
 * 内容都在 {@code categoryContent} 里。原来只靠 {@code homeContent} 的非空 list 标记就绪，
 * 这类源永远标记为未就绪，{@link LabAutoStart} 一探测到代理端口通就补刷首页，
 * 用户已经看到的内容被重置。本测试钉住两处就绪标记与刷新前的二次校验。
 */
public class ProxyReadyRefreshNoDuplicateTest {

    private static final String SITE_API = "app/src/main/java/com/fongmi/android/tv/api/SiteApi.java";
    private static final String AUTO_START = "app/src/main/java/com/fongmi/android/tv/lab/LabAutoStart.java";

    @Test
    public void homeWithTypesStillMarksReady() throws Exception {
        String home = methodBody(read(SITE_API), "public static Result homeContent(@NonNull Site site)");
        assertTrue("首页只有分类（types）没有 list 的源也必须标记就绪",
                home.contains("!result.getList().isEmpty() || !result.getTypes().isEmpty()")
                        && home.contains("VodConfig.get().markHomeReady()"));
    }

    @Test
    public void categoryContentAlsoMarksReady() throws Exception {
        String category = methodBody(read(SITE_API),
                "public static Result categoryContent(@NonNull String key, @NonNull String tid, @NonNull String page, boolean filter, @NonNull HashMap<String, String> extend)");
        assertTrue("无首页只有分类的 py 源，分类拿到内容后必须标记就绪",
                category.contains("if (!result.getList().isEmpty()) VodConfig.get().markHomeReady();"));
    }

    @Test
    public void refreshRechecksReadinessOnMainThread() throws Exception {
        String await = methodBody(read(AUTO_START), "private static void awaitProxyAndRefresh()");
        int post = await.indexOf("App.post(() -> {");
        assertTrue("补刷必须投递到主线程执行",
                post >= 0 && await.contains("RefreshEvent.home();"));
        assertTrue("补刷投递到主线程后必须再确认一次未就绪，消除判定到执行之间的竞态",
                await.indexOf("if (VodConfig.get().isHomeReady()) return;", post) > post);
        assertTrue("第一次就绪判定仍需保留，内容已加载时直接跳过探测",
                await.indexOf("if (VodConfig.get().isHomeReady()) return;") < post);
    }

    private static String read(String relative) throws Exception {
        Path path = Path.of(relative);
        if (!Files.exists(path) && relative.startsWith("app/")) path = Path.of(relative.substring(4));
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** 从方法签名开始按大括号配平取方法体。 */
    private static String methodBody(String source, String signature) {
        int start = source.indexOf(signature);
        assertTrue("源码里找不到方法：" + signature, start >= 0);
        int open = source.indexOf('{', start);
        assertTrue("方法没有方法体：" + signature, open >= 0);
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return source.substring(open, i + 1);
        }
        throw new AssertionError("方法体没有闭合：" + signature);
    }
}
