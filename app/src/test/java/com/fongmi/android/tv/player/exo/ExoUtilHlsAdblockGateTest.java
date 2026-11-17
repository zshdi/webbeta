package com.fongmi.android.tv.player.exo;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * HLS 去广告只能走 ExoHlsAdblockDataSource 一条路径：那里有结构化规则、legacy 兜底和
 * 超大清单尺寸保护。custom media3 的 HlsPlaylistParser 在 mediaItem.adblock=true 时会对同一
 * 份 manifest 再跑一遍无尺寸保护的 HlsAdsParser.process()，实测 10MB/7868 分片清单卡 13.5s，
 * 越过 15s 首帧超时。这个测试锁住 MediaItem 的 adblock 开关不再被打开。
 */
public class ExoUtilHlsAdblockGateTest {

    @Test
    public void mediaItemAdblockIsDisabledSoParserSkipsUnboundedLegacyScan() throws Exception {
        String body = stripComments(methodBody(readSource(), "public static MediaItem getMediaItem(PlaySpec spec, int decode, String mediaId)"));
        assertTrue("getMediaItem must explicitly disable the parser-level adblock flag",
                body.contains("builder.setAdblock(false);"));
        assertFalse("getMediaItem must never re-enable parser-level adblock",
                body.contains("setAdblock(Setting.isAdblock()"));
        assertFalse("getMediaItem must not reference HlsRuleConfig (parser gate must be gone)",
                body.contains("HlsRuleConfig"));
    }

    private static String stripComments(String body) {
        StringBuilder out = new StringBuilder(body.length());
        for (String line : body.split("\\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) continue;
            out.append(line).append('\n');
        }
        return out.toString();
    }

    private static String readSource() throws Exception {
        Path moduleRelative = Path.of("src", "main", "java", "com", "fongmi", "android", "tv", "player", "exo", "ExoUtil.java");
        Path path = Files.exists(moduleRelative) ? moduleRelative : Path.of("app").resolve(moduleRelative);
        return Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static String methodBody(String source, String signature) {
        int start = source.indexOf(signature);
        assertTrue("source is missing " + signature, start >= 0);
        int open = source.indexOf('{', start + signature.length());
        assertTrue("source is missing the body of " + signature, open > start);
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char current = source.charAt(i);
            if (current == '{') depth++;
            else if (current == '}' && --depth == 0) return source.substring(start, i + 1);
        }
        throw new AssertionError("unclosed body for " + signature);
    }
}
