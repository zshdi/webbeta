package com.fongmi.android.tv.download;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 手机端内置下载的源码契约：电视端完全不编译该功能，主库 Room 不参与持久化。 */
public class MobileDownloadSourceTest {

    private static final String PACKAGE = "com/fongmi/android/tv/download";

    @Test
    public void mobileSourceSetOwnsTheWholeFeature() throws Exception {
        assertTrue(Files.isRegularFile(locate("app/src/mobile/java", PACKAGE, "DownloadTask.java")));
        assertTrue(Files.isRegularFile(locate("app/src/mobile/java", PACKAGE, "DownloadStore.java")));
        assertTrue(Files.isRegularFile(locate("app/src/mobile/java", PACKAGE, "DownloadManager.java")));
        assertTrue(Files.isRegularFile(locate("app/src/mobile/java", PACKAGE, "DownloadService.java")));
        assertTrue(Files.isRegularFile(locate("app/src/mobile/java", PACKAGE, "DownloadActivity.java")));
        assertTrue(Files.isRegularFile(locate("app/src/mobile/java", PACKAGE, "HlsPlaylist.java")));
        assertFalse("leanback must not ship any download class",
                Files.isRegularFile(locate("app/src/leanback/java", PACKAGE, "DownloadManager.java")));
        assertFalse("main must not ship any download class",
                Files.isRegularFile(locate("app/src/main/java", PACKAGE, "DownloadManager.java")));
    }

    @Test
    public void managerUsesRangeResumeAndJsonStoreNotRoom() throws Exception {
        String manager = read("app/src/mobile/java", PACKAGE, "DownloadManager.java");
        assertTrue(manager.contains("headers.put(\"Range\", \"bytes=\" + done + \"-\");"));
        assertTrue(manager.contains("new FileOutputStream(part, done > 0)"));
        assertTrue(manager.contains("response.code() == 200 && done > 0"));
        assertTrue(manager.contains("DownloadStore.save(tasks)"));
        assertTrue(manager.contains("running.remove(task.id)"));
        assertFalse("download feature must not touch AppDatabase", manager.contains("AppDatabase"));
        assertFalse("download feature must not add a Room entity", manager.contains("@Entity"));
        String store = read("app/src/mobile/java", PACKAGE, "DownloadStore.java");
        assertTrue(store.contains("App.gson()"));
        assertTrue(store.contains("new File(Path.files(), TASKS_FILE)"));
    }

    @Test
    public void m3u8IsDownloadedAsSegmentsWithLocalPlaylist() throws Exception {
        String manager = read("app/src/mobile/java", PACKAGE, "DownloadManager.java");
        assertTrue("m3u8 must be accepted, not rejected",
                method(manager, "public static boolean downloadable(String url)")
                        .contains("if (TextUtils.isEmpty(url) || !url.startsWith(\"http\")) return false;")
                        && !manager.contains("lower.contains(\".m3u8\")"));
        assertTrue(manager.contains("Task.submitLarge(() -> runHls(task, cancel));"));
        assertTrue(manager.contains("HLS_THREADS = 6"));
        assertTrue(manager.contains("HlsPlaylist.parse(response.body().string(), url)"));
        assertTrue(manager.contains("HlsPlaylist.localPlaylist(media, names)"));
        assertTrue(manager.contains("Cipher.getInstance(\"AES/CBC/PKCS5Padding\")"));
        assertTrue(manager.contains("直播 m3u8 不支持下载"));
        String parser = read("app/src/mobile/java", PACKAGE, "HlsPlaylist.java");
        assertTrue(parser.contains("#EXT-X-STREAM-INF"));
        assertTrue(parser.contains("#EXTINF:"));
        assertTrue(parser.contains("#EXT-X-KEY:"));
        assertTrue(parser.contains("#EXT-X-ENDLIST"));
        assertTrue(parser.contains("#EXT-X-DISCONTINUITY"));
        assertTrue(parser.contains("UrlUtil.resolve(baseUrl, line)"));
        assertTrue(parser.contains("AES-128"));
        assertFalse("local playlist must not keep network encryption keys",
                method(parser, "public static String localPlaylist(HlsPlaylist playlist, List<String> localNames)")
                        .contains("#EXT-X-KEY"));
    }

    @Test
    public void serviceStartsForegroundOnEveryStartCommand() throws Exception {
        String service = read("app/src/mobile/java", PACKAGE, "DownloadService.java");
        assertTrue(service.contains("startForeground(NOTIFY_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);"));
        assertTrue(service.contains("ACTION_REFRESH"));
        assertTrue(service.contains("ACTION_PAUSE"));
        assertTrue(service.contains("stopForeground(true);"));
        assertTrue("refresh must only dispatch an intent, never call startForeground itself",
                method(service, "public static void refresh(Context context)")
                        .contains("ContextCompat.startForegroundService(context, intent);"));
    }

    @Test
    public void onlyMobileManifestAndStringsDeclareTheFeature() throws Exception {
        String mobile = read("app/src/mobile", "", "AndroidManifest.xml");
        assertTrue(mobile.contains(".download.DownloadActivity"));
        assertTrue(mobile.contains(".download.DownloadService"));
        assertTrue(mobile.contains("android:foregroundServiceType=\"dataSync\""));
        String leanback = read("app/src/leanback", "", "AndroidManifest.xml");
        assertFalse("leanback manifest must not declare download components", leanback.contains(".download."));
        String main = read("app/src/main", "", "AndroidManifest.xml");
        assertFalse("main manifest must not declare download components", main.contains(".download."));
        String strings = read("app/src/mobile/res/values", "", "strings.xml");
        assertTrue(strings.contains("name=\"download_action\""));
        assertTrue(strings.contains("name=\"download_channel_name\""));
    }

    @Test
    public void mobileVideoActivityWiresTheDownloadButtonWithoutTouchingSharedCatalog() throws Exception {
        String video = read("app/src/mobile/java", "com/fongmi/android/tv/ui/activity", "VideoActivity.java");
        assertTrue(video.contains("setupDownloadButton();"));
        assertTrue(method(video, "private void setupDownloadButton()")
                .contains("mBinding.control.action.container.addView(button);"));
        assertTrue(method(video, "private void onDownloadAction()")
                .contains("DownloadManager.get()\n                .enqueue(name, pic, url, result.getHeader());"));
        assertTrue(method(video, "private void onDownloadAction()").contains("result.getRealUrl()"));
        assertFalse("download action must not be added to the shared player-button catalog",
                method(video, "private void setupDownloadButton()").contains("addActionButton("));
        String leanback = read("app/src/leanback/java", "com/fongmi/android/tv/ui/activity", "VideoActivity.java");
        assertFalse("leanback VideoActivity must not reference the download feature", leanback.contains("DownloadManager"));
    }

    private static Path locate(String root, String pkg, String name) {
        Path path = Path.of(root).resolve(Path.of(pkg)).resolve(name);
        return Files.isRegularFile(path) ? path : Path.of("app").resolve(path);
    }

    private static String read(String root, String pkg, String name) throws Exception {
        return new String(Files.readAllBytes(locate(root, pkg, name)), StandardCharsets.UTF_8);
    }

    private static String method(String source, String signature) {
        int start = source.indexOf(signature + " {");
        int end = start < 0 ? -1 : source.indexOf("\n    }", start);
        assertTrue("missing method: " + signature, start >= 0 && end > start);
        return source.substring(start, end);
    }
}