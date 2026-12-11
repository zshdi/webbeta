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
}
