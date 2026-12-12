package com.fongmi.android.tv.server.process;
import static org.junit.Assert.assertTrue;
import org.junit.Test;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
/** MCP tools/list 的 JSON Schema 合法性：type 必须是标准 JSON Schema 类型或 a|b 联合类型。 */
public class McpProcessSchemaTypeTest {
    @Test
    public void noLegacySlashSeparatedTypes() throws Exception {
        String src = read("src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        // propDefs 里不允许出现 "string/number"、"array/string" 这类非标准 type。
        Matcher m = Pattern.compile("a\\.add\\(new String\\[\\]\\{\"[^\"]+\", \"([^\"]+)\",").matcher(src);
        while (m.find()) {
            String type = m.group(1);
            assertTrue("非法 schema type: " + type,
                    isStandardType(type) || isUnionOfStandardTypes(type));
        }
    }
    private static boolean isStandardType(String t) {
        return "string".equals(t) || "number".equals(t) || "boolean".equals(t)
                || "object".equals(t) || "array".equals(t) || "integer".equals(t);
    }
    private static boolean isUnionOfStandardTypes(String t) {
        if (!t.contains("|")) return false;
        for (String one : t.split("\\|")) if (!isStandardType(one.trim())) return false;
        return true;
    }
    private static String read(String path) throws Exception {
        java.io.File f = new java.io.File(path);
        if (!f.exists()) f = new java.io.File("app", path);
        return new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
    }
}