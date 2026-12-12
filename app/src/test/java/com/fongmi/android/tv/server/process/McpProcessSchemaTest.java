package com.fongmi.android.tv.server.process;
import static org.junit.Assert.assertTrue;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;
/**
 * MCP tools/list 的 inputSchema 必须与工具实际支持的参数一致：
 * - debug_set_category 支持 category / categories / all 三种互斥用法，schema 必须暴露 categories、all；
 * - 路径/内容类工具的必填参数必须进 required，AI 客户端才能正确生成调用。
 */
public class McpProcessSchemaTest {
    private static String source() throws Exception {
        // 测试工作目录为仓库根；兼容从 app/ 子目录起跑的情况。
        Path p = Paths.get("app/src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        if (!Files.exists(p)) p = Paths.get("src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
    @Test
    public void requiredDerivesFromPropDefs() throws Exception {
        String s = source();
        assertTrue("tool() must derive required from propDefs fourth element",
                s.contains("if (def.length > 3 && \"req\".equals(def[3])) requiredNames.add(def[0]);"));
        assertTrue("required must merge explicit and derived names",
                s.contains("for (String r : required) requiredNames.add(r);"));
    }
    @Test
    public void debugSetCategorySchemaMatchesImplementation() throws Exception {
        String s = source();
        int at = s.indexOf("case \"debug_set_category\":", s.indexOf("propDefs"));
        assertTrue("propDefs must have debug_set_category", at >= 0);
        int end = s.indexOf("break;", at);
        String body = s.substring(at, end);
        assertTrue("schema must expose categories array", body.contains("\"categories\", \"array\""));
        assertTrue("schema must expose all boolean", body.contains("\"all\", \"boolean\""));
        assertTrue("enabled must be required", body.contains("\"enabled\", \"boolean\", \"开关状态\", \"req\""));
    }
    @Test
    public void fileToolsRequiredParamsMarked() throws Exception {
        String s = source();
        int at = s.indexOf("case \"read_file\":", s.indexOf("propDefs"));
        int end = s.indexOf("case \"webview_run_js\":", at);
        String body = s.substring(at, end);
        assertTrue("write_file/create_file must require path and content",
                body.contains("\"content\", \"string\", \"写入内容\", \"req\""));
        assertTrue("edit_file must require edits", body.contains("\"edits\", \"array\"") && body.contains("\"req\""));
        assertTrue("move/rename must require from and to", body.contains("\"to\", \"string\", \"目标路径\", \"req\""));
    }
}
