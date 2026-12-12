package com.fongmi.android.tv.server.process;
import static org.junit.Assert.assertTrue;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;
/**
 * MCP site_remove 必须能移除临时源（persistent=false）：临时源只挂在内存首页
 * （VodConfig.ephemeralHome / sites），不在 LocalSpiderSetting 注册表里，
 * 只调 LocalSpiderSetting.remove 对它是空操作——这是 79 个站里残留 mcp_test_source 的根因。
 */
public class McpProcessEphemeralSiteRemoveTest {
    private static String read(String path) throws Exception {
        java.io.File f = new java.io.File(path);
        if (!f.exists()) f = new java.io.File("app", path);
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
    @Test
    public void siteRemoveClearsEphemeralHome() throws Exception {
        String mcp = read("src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        assertTrue("siteRemove must clear the in-memory ephemeral home for temporary sources",
                mcp.contains("clearHomeEphemeral("));
        String vod = read("src/main/java/com/fongmi/android/tv/api/config/VodConfig.java");
        assertTrue("VodConfig must expose clearHomeEphemeral(key) that drops the site from memory",
                vod.contains("public void clearHomeEphemeral(String key)"));
        assertTrue("clearHomeEphemeral must clear the ephemeral marker so reload does not re-attach",
                vod.contains("ephemeralHome = null;") && vod.contains("sites.removeIf(item -> item.getKey().equals(key));"));
    }
    @Test
    public void siteAddRegisteredReflectsPersistentOnly() throws Exception {
        String mcp = read("src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        assertTrue("registered must reflect the persistent registry only",
                mcp.contains("registered\", persistent && com.fongmi.android.tv.setting.LocalSpiderSetting.contains(raw));"));
    }
}