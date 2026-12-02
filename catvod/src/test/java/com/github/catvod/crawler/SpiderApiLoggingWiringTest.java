package com.github.catvod.crawler;

import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

/**
 * Every spider bridge (Python/Chaquo and JS/QuickJS) must route its API methods through the
 * base-class logging wrapper, so a spider that emits no {@code print}/{@code console.log} of its
 * own still leaves a per-call detail line in the debug log.
 *
 * <p>Source-text assertions mirror {@code PyLoaderDiagnosticsWiringTest}: the bridge objects need a
 * live Python/QuickJS runtime that unit tests cannot provide, but losing the wiring is a silent
 * regression that the compiler will not catch.</p>
 */
public class SpiderApiLoggingWiringTest {

    private static String code(Path file) throws Exception {
        StringBuilder result = new StringBuilder();
        for (String line : Files.readString(file).replace("\r\n", "\n").split("\n", -1)) {
            if (!line.trim().startsWith("//") && !line.trim().startsWith("*")) result.append(line).append('\n');
        }
        return result.toString();
    }

    @Test
    public void baseSpiderExposesBothLoggingWrappers() throws Exception {
        String base = code(Path.of("src/main/java/com/github/catvod/crawler/Spider.java"));
        assertTrue("checked wrapper for bridges whose methods declare throws", base.contains("callLogged(String tag, String method, String args, Callable<T> callable) throws Exception"));
        assertTrue("unchecked wrapper for bridges whose method signatures are fixed", base.contains("callLoggedUnchecked(String tag, String method, String args, Callable<T> callable)"));
        assertTrue("success line records method, args, result and elapsed time", base.contains("%s done site=%s args=%s result=%s cost=%dms"));
        assertTrue("failure line records the exact exception", base.contains("%s failed site=%s args=%s error=%s:%s cost=%dms"));
    }

    @Test
    public void pythonBridgeLogsEveryApiMethod() throws Exception {
        String py = code(Path.of("../chaquo/src/main/java/com/fongmi/chaquo/Spider.java"));
        assertTrue(py.contains("callLoggedUnchecked(TAG, \"homeContent\""));
        assertTrue(py.contains("callLoggedUnchecked(TAG, \"homeVideoContent\""));
        assertTrue(py.contains("callLoggedUnchecked(TAG, \"categoryContent\""));
        assertTrue(py.contains("callLoggedUnchecked(TAG, \"detailContent\""));
        assertTrue(py.contains("callLoggedUnchecked(TAG, \"searchContent\""));
        assertTrue(py.contains("callLoggedUnchecked(TAG, \"playerContent\""));
        assertTrue(py.contains("callLoggedUnchecked(TAG, \"liveContent\""));
    }

    @Test
    public void jsBridgeLogsDestroyFailures() throws Exception {
        String js = code(Path.of("../quickjs/src/main/java/com/fongmi/quickjs/crawler/Spider.java"));
        int destroy = js.indexOf("call(\"destroy\")");
        int release = js.indexOf("releaseJS();");
        assertTrue("JS destroy failure must reach the diagnostic log, not only Logcat",
                destroy > 0 && js.indexOf("SpiderDebug.log(TAG, e);", destroy) > destroy);
        assertTrue("JS runtime release failure must reach the diagnostic log, not only Logcat",
                release > destroy && js.indexOf("SpiderDebug.log(TAG, e);", release) > release);
    }

    @Test
    public void jsBridgeLogsEveryApiMethod() throws Exception {
        String js = code(Path.of("../quickjs/src/main/java/com/fongmi/quickjs/crawler/Spider.java"));
        assertTrue(js.contains("callLogged(TAG, \"homeContent\""));
        assertTrue(js.contains("callLogged(TAG, \"homeVideoContent\""));
        assertTrue(js.contains("callLogged(TAG, \"categoryContent\""));
        assertTrue(js.contains("callLogged(TAG, \"detailContent\""));
        assertTrue(js.contains("callLogged(TAG, \"searchContent\""));
        assertTrue(js.contains("callLogged(TAG, \"playerContent\""));
        assertTrue(js.contains("callLogged(TAG, \"liveContent\""));
    }
}
