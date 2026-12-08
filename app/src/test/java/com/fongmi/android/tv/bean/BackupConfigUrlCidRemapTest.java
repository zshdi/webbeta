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
        Config c = new Config();
        c.setId(id);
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
    @Test
    public void nullInputsReturnEmptyMap() {
        assertTrue(Backup.resolveCidsByUrl(null, List.of(config(1, "u"))).isEmpty());
        assertTrue(Backup.resolveCidsByUrl(Map.of("1", "u"), null).isEmpty());
    }
}
