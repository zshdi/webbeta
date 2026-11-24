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
 * 内容都在 {@code categoryContent} 里。只在拿到真实视频 list 时才标记就绪：
 * 首页有 list 由 {@code homeContent} 标记，无首页的源由 {@code categoryContent} 标记。
 * 绝不能仅凭 types（不少 py 源写死的分类标题）标记，否则会把还没拉到内容的源误判为就绪。
 * 本测试钉住这两处就绪标记与刷新前的二次校验。
 */
public class ProxyReadyRefreshNoDuplicateTest {

    private static final String SITE_API = "app/src/main/java/com/fongmi/android/tv/api/SiteApi.java";
    private static final String AUTO_START = "app/src/main/java/com/fongmi/android/tv/lab/LabAutoStart.java";

    @Test
    public void homeWithOnlyTypesDoesNotMarkReady() throws Exception {
        String home = methodBody(read(SITE_API), "public static Result homeContent(@NonNull Site site)");
        assertTrue("只有拿到真实视频 list 才算就绪，仅凭 types（固定分类标题）不得标记就绪",
                home.contains("if (!result.getList().isEmpty()) VodConfig.get().markHomeReady();"));
        assertTrue("绝不能用 types 判据误把未拉到内容的源标记为就绪",
                !home.contains("!result.getTypes().isEmpty()"));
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
                post >= 0 && await.contains("RefreshEvent.homeReload();"));
        assertTrue("代理就绪补刷必须先清 spider 缓存再重建，避免复用旧缓存导致首页显示分类页内容",
                await.contains("homeReload()"));
        assertTrue("补刷投递到主线程后必须再确认一次未就绪，消除判定到执行之间的竞态",
                await.indexOf("if (VodConfig.get().isHomeReady()) return;", post) > post);
        assertTrue("第一次就绪判定仍需保留，内容已加载时直接跳过探测",
                await.indexOf("if (VodConfig.get().isHomeReady()) return;") < post);
    }

    @Test
    public void refreshRequiresActualProxyUsage() throws Exception {
        String await = methodBody(read(AUTO_START), "private static void awaitProxyAndRefresh()");
        assertTrue("补刷必须先判断本轮是否有请求真正命中代理规则（方案 C：按实际使用而非仅端口）",
                await.contains("com.github.catvod.net.OkHttp.selector().isProxyUsed()"));
        assertTrue("补刷判定必须保留端口连通检查，确认代理进程真的起来了",
                await.contains("portOpen(port)"));
    }

    @Test
    public void selectorMarksProxyUsedOnHitAndVodConfigResetsIt() throws Exception {
        String selector = read("catvod/src/main/java/com/github/catvod/net/OkProxySelector.java");
        String select = methodBody(selector, "public List<java.net.Proxy> select(URI uri)");
        assertTrue("代理规则命中且存在可用代理时必须记录 proxyUsed",
                select.contains("proxyUsed = true;"));
        assertTrue("空代理回退不得记为已使用代理",
                select.contains("getProxies().isEmpty()"));
        String beforeLoad = methodBody(read("app/src/main/java/com/fongmi/android/tv/api/config/VodConfig.java"), "protected void beforeLoad()");
        assertTrue("每轮配置加载前必须重置 proxyUsed，界定统计窗口",
                beforeLoad.contains("resetProxyUsed()"));
    }

    private static String read(String relative) throws Exception {
        Path path = Path.of(relative);
        if (!Files.exists(path) && relative.startsWith("app/")) path = Path.of(relative.substring(4));
        if (!Files.exists(path) && !relative.startsWith("app/")) path = Path.of("..", relative);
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
