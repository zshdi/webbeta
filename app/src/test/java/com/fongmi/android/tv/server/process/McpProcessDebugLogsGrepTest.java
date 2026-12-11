package com.fongmi.android.tv.server.process;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.regex.Pattern;
import java.nio.charset.StandardCharsets;

/** spider_get_debug_logs 服务端 grep 表达式编译：多关键词 OR、大小写不敏感、正则与字面量安全。 */
public class McpProcessDebugLogsGrepTest {

    @Test
    public void multipleKeywordsMatchAnyIgnoreCase() {
        Pattern p = McpProcess.compileLogPattern("EARLY_CUT|第2集");
        assertTrue(p.matcher("[exo-seek] early_cut begin").find());
        assertTrue(p.matcher("switched to 第2集").find());
        assertFalse(p.matcher("nothing relevant").find());
    }

    @Test
    public void literalKeywordsAreRegexSafe() {
        Pattern p = McpProcess.compileLogPattern("a.b");
        assertTrue(p.matcher("has a.b here").find());
        assertFalse(p.matcher("has axb here").find());
    }

    @Test
    public void regexPrefixUsesRegex() {
        Pattern p = McpProcess.compileLogPattern("regex:state changed \\d+=>\\d+");
        assertTrue(p.matcher("state changed 1=>3").find());
        assertFalse(p.matcher("state changed READY").find());
    }

    @Test
    public void invalidRegexFallsBackToLiteral() {
        Pattern p = McpProcess.compileLogPattern("regex:[invalid(");
        assertTrue(p.matcher("literal [invalid( text").find());
        assertFalse(p.matcher("no match").find());
    }

    @Test
    public void emptyExpressionsReturnNull() {
        assertNull(McpProcess.compileLogPattern(""));
        assertNull(McpProcess.compileLogPattern("regex:"));
    }

    @Test
    public void extractsTagFromLogLine() {
        org.junit.Assert.assertEquals("exo-seek", McpProcess.logLineTag("2026-12-11 10:00:00.123 [playback-thread] exo-seek: early_cut begin [logSeq=42]"));
        org.junit.Assert.assertEquals("av-diag", McpProcess.logLineTag("2026-12-11 10:00:00.123 [main] av-diag: {\"event\":\"x\",\"arr\":[1,2]} [logSeq=43]"));
        org.junit.Assert.assertEquals("", McpProcess.logLineTag("no structured prefix"));
        org.junit.Assert.assertEquals("", McpProcess.logLineTag(null));
    }

    @Test
    public void fullSourceUsesDiskExportAndTagFilter() throws Exception {
        java.nio.file.Path src = java.nio.file.Path.of("src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        if (!java.nio.file.Files.exists(src)) src = java.nio.file.Path.of("app/src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        String code = new String(java.nio.file.Files.readAllBytes(src), StandardCharsets.UTF_8);
        assertTrue("source=full must read disk export", code.contains("DebugLogStore.export()"));
        assertTrue("full must expose partial flag", code.contains("fullPartial"));
        assertTrue("tag filter must parse log line tag", code.contains("static String logLineTag"));
        assertTrue("tag must be extracted by first bracket", code.contains("line.indexOf(']')"));
    }
    @Test
    public void dedupKeepsFirstOccurrenceBySeq() throws Exception {
        java.lang.reflect.Method m = McpProcess.class.getDeclaredMethod("dedupLogLines", java.util.List.class);
        m.setAccessible(true);
        java.util.List<String> in = java.util.List.of(
                "2026-01-01 a] av-diag: {\"seq\":5} [logSeq=5]",
                "2026-01-01 a] mcp-probe: hit [logSeq=9]",
                "2026-01-01 a] av-diag: {\"seq\":5} [logSeq=5]",
                "2026-01-01 a] mcp-probe: hit [logSeq=9]",
                "# no seq line",
                "# no seq line");
        @SuppressWarnings("unchecked")
        java.util.List<String> out = (java.util.List<String>) m.invoke(null, in);
        org.junit.Assert.assertEquals(3, out.size());
        assertTrue(out.get(0).contains("seq\":5"));
        assertTrue(out.get(1).contains("logSeq=9"));
        org.junit.Assert.assertEquals("# no seq line", out.get(2)); // 无 seq 行不参与去重，保留原样
    }
    @Test
    public void negativeLinesClampedToAvoidSubListCrash() throws Exception {
        java.nio.file.Path src = java.nio.file.Path.of("src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        if (!java.nio.file.Files.exists(src)) src = java.nio.file.Path.of("app/src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        String code = new String(java.nio.file.Files.readAllBytes(src), StandardCharsets.UTF_8);
        // debugLogs 与 crashLogs 的 lines 都必须 clamp >=0，否则负 lines 导致 subList/copyOfRange 越界
        int c = 0;
        for (String line : code.split("\\R")) {
            if (line.contains("Math.max(0, parseInt(str(args, \"lines\"")) c++;
        }
        org.junit.Assert.assertEquals("debugLogs 和 crashLogs 两处 lines 都要 clamp", 2, c);
    }
    @Test
    public void toolErrorTextOmitsStackTraceButKeepsStructuredField() throws Exception {
        java.nio.file.Path src = java.nio.file.Path.of("src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        if (!java.nio.file.Files.exists(src)) src = java.nio.file.Path.of("app/src/main/java/com/fongmi/android/tv/server/process/McpProcess.java");
        String code = new String(java.nio.file.Files.readAllBytes(src), StandardCharsets.UTF_8);
        // catch 块主文本只回 message，不再拼 stackTrace；堆栈必须进 structuredContent.errorStack。
        assertTrue("error text must not append stackTrace",
                !code.contains("content(\"error: \" + e.getMessage() + \"\\n\" + stackTrace(e))"));
        assertTrue("structured errorStack must exist", code.contains("structured.addProperty(\"errorStack\", stackTrace(e))"));
        assertTrue("structured errorType must exist", code.contains("structured.addProperty(\"errorType\""));
    }
}
