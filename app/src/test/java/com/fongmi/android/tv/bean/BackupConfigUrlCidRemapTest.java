package com.fongmi.android.tv.bean;
import org.junit.Test;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 同步观看历史（默认不带 config）时，cid 必须按 url 从发送端本机 id 迁到接收端本机 id。
 * 图片配置这类 url 相同但 Config 表主键漂移的场景，历史页按当前 cid 查库才不会落空。
 */
public class BackupConfigUrlCidRemapTest {
    private static Config config(int id, String url) {
        return config(id, 0, url);
    }
    private static Config config(int id, int type, String url) {
        Config c = new Config();
        c.setId(id);
        c.setType(type);
        c.setUrl(url);
        return c;
    }
    @Test
    public void remapsSenderCidToLocalCidBySameUrl() {
        String png = "https://cdn.example/a.png";
        Map<String, String> urls = Map.of("3", png, "7", "https://cdn.example/b.png");
        List<Config> local = List.of(config(11, png), config(23, "https://cdn.example/b.png"));
        Map<Integer, Integer> result = Backup.resolveCidsByUrl(urls, local);
        assertEquals(11, (int) result.get(3));
        assertEquals(23, (int) result.get(7));
    }
    @Test
    public void unmatchedOrInvalidEntriesAreIgnored() {
        String png = "https://cdn.example/a.png";
        Map<String, String> urls = Map.of(
                "3", png,          // 命中
                "9", "https://cdn.example/missing.png", // 本机无同 url
                "bad", png,       // 非数字 cid
                "4", "");        // 空 url
        List<Config> local = List.of(config(11, png));
        Map<Integer, Integer> result = Backup.resolveCidsByUrl(urls, local);
        assertEquals(1, result.size());
        assertEquals(11, (int) result.get(3));
    }
    /** 真实场景：手机图片配置 cid=7、电视 cid=4；同一 url 在两端还各有 LIVE 行，不能误配。 */
    @Test
    public void remapsVodOnly_evenWhenSameUrlAlsoUsedByLive() {
        String png = "https://cdn.example/2026-12-08-17:56:02/1796723762217/d3657d1f.png";
        Map<String, String> urls = Map.of("7", png);
        List<Config> local = List.of(
                config(1, 1, "https://cdn.example/catbox.json"), // LIVE，不同 url
                config(4, 0, png),                               // 电视端 VOD 图片配置
                config(5, 1, png));                              // 同 url 但 LIVE，必须跳过
        Map<Integer, Integer> result = Backup.resolveCidsByUrl(urls, local);
        assertEquals(1, result.size());
        assertEquals(4, (int) result.get(7));
    }

    @Test
    public void nullInputsReturnEmptyMap() {
        assertTrue(Backup.resolveCidsByUrl(null, List.of(config(1, "u"))).isEmpty());
        assertTrue(Backup.resolveCidsByUrl(Map.of("1", "u"), null).isEmpty());
    }
}
