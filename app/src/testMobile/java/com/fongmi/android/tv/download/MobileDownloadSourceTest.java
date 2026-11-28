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
        assertTrue(Files.isRegularFile(locate("app/src/mobile/java", PACKAGE, "DownloadEnqueuer.java")));
        assertTrue(Files.isRegularFile(locate("app/src/mobile/java", "com/fongmi/android/tv/ui/dialog", "BatchDownloadDialog.java")));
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
    public void m3u8SegmentsAreMergedIntoOneTransportStream() throws Exception {
        String manager = read("app/src/mobile/java", PACKAGE, "DownloadManager.java");
        assertTrue("m3u8 must be accepted, not rejected",
                method(manager, "public static boolean downloadable(String url)")
                        .contains("if (TextUtils.isEmpty(url) || !url.startsWith(\"http\")) return false;")
                        && !manager.contains("lower.contains(\".m3u8\")"));
        assertTrue(manager.contains("Task.submitLarge(() -> runHls(task, cancel));"));
        assertTrue(manager.contains("HLS_THREADS = 6"));
        assertTrue(manager.contains("HlsPlaylist.parse(response.body().string(), url)"));
        assertTrue(manager.contains("Cipher.getInstance(\"AES/CBC/PKCS5Padding\")"));
        assertTrue(manager.contains("直播 m3u8 不支持下载"));
        assertTrue("segments must be concatenated in playlist order",
                method(manager, "private void runHls(DownloadTask task, AtomicBoolean cancel)")
                        .contains("for (String name : names)"));
        assertTrue("HLS must publish a local m3u8 manifest (no MP4 remux, no single-TS merge)",
                method(manager, "private void runHls(DownloadTask task, AtomicBoolean cancel)")
                        .contains("HlsPlaylist.localPlaylist(media, names, DownloadStore.segmentPrefix(task))")
                        && !method(manager, "private void runHls(DownloadTask task, AtomicBoolean cancel)")
                        .contains("HlsMp4Muxer.remux"));
        assertTrue("published manifest must be written to the task target",
                method(manager, "private void runHls(DownloadTask task, AtomicBoolean cancel)")
                        .contains("File target = DownloadStore.target(task)"));
        assertTrue("local manifest variable must not clash with the HlsPlaylist playlist variable",
                method(manager, "private void runHls(DownloadTask task, AtomicBoolean cancel)")
                        .contains("String localManifest = HlsPlaylist.localPlaylist(media, names, DownloadStore.segmentPrefix(task))"));
        assertTrue("downloaded segments must be kept on disk for local playback",
                !method(manager, "private void runHls(DownloadTask task, AtomicBoolean cancel)")
                        .contains("Path.clear(dir)"));
        String store = read("app/src/mobile/java", PACKAGE, "DownloadStore.java");
        assertTrue("m3u8 output must default to a .m3u8 manifest", store.contains("return base + \".m3u8\";"));
        assertTrue("series downloads must be stored under a per-series directory",
                store.contains("dir + \"/\" + leaf"));
        assertTrue("per-series parent directory must be created before writing",
                store.contains("public static void ensureParent(@NonNull File file)")
                        && manager.contains("DownloadStore.ensureParent(part);")
                        && manager.contains("DownloadStore.ensureParent(target);"));
        assertTrue("HLS segments must live beside the local manifest",
                method(store, "public static File segmentDir(@NonNull DownloadTask task)")
                        .contains("target(task).getParentFile()"));
        String parser = read("app/src/mobile/java", PACKAGE, "HlsPlaylist.java");
        assertTrue(parser.contains("#EXT-X-STREAM-INF"));
        assertTrue(parser.contains("#EXTINF:"));
        assertTrue(parser.contains("#EXT-X-KEY:"));
        assertTrue(parser.contains("#EXT-X-ENDLIST"));
        assertTrue(parser.contains("#EXT-X-DISCONTINUITY"));
        assertTrue(parser.contains("UrlUtil.resolve(baseUrl, line)"));
        assertTrue(parser.contains("AES-128"));
        String activity = read("app/src/mobile/java", PACKAGE, "DownloadActivity.java");
        assertTrue("legacy local playlists still get repaired before offline playback",
                activity.contains("task.hls && DownloadStore.isHls(task.fileName)")
                        && activity.contains("rewriteHlsUris(text, DownloadStore.segmentPrefix(task))"));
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
    public void downloadActivityClosesTheManagementAndOfflinePlaybackLoop() throws Exception {
        String activity = read("app/src/mobile/java", PACKAGE, "DownloadActivity.java");
        assertTrue(activity.contains("toggleSelectAll()"));
        assertTrue(activity.contains("confirmDeleteSelected()"));
        assertTrue(activity.contains("DownloadManager.get().delete(ids)"));
        assertTrue(activity.contains("case DownloadTask.STATE_RUNNING:"));
        assertTrue(activity.contains("DownloadManager.get().pause(task.id)"));
        assertTrue(activity.contains("DownloadManager.get().start(task.id)"));
        assertTrue(activity.contains("DownloadManager.get().retry(task.id)"));
        assertTrue(activity.contains("VideoActivity.startLocalFile(this, current, displayName(task), task.drmKey)"));
        assertTrue(activity.contains("rewriteHlsUris(text, DownloadStore.segmentPrefix(task))"));
        assertTrue("downloaded episodes of one series must be sorted together",
                activity.contains("a.seriesGroupKey().compareTo(b.seriesGroupKey())"));
        assertTrue("HLS (.m3u8) episodes must also join series aggregation",
                !method(activity, "private List<DownloadTask> collectSeries(DownloadTask task)")
                        .contains("DownloadStore.isHls(item.fileName)"));
        assertTrue("series playback must load all downloaded episodes together",
                activity.contains("VideoActivity.startLocalSeries(this, series, task)"));
        assertTrue("download list must collapse series by default",
                activity.contains("private final Set<String> expanded = new LinkedHashSet<>();"));
        assertTrue("group row must show episode count without expanding",
                method(activity, "private String groupStatus(List<DownloadTask> members)")
                        .contains("members.size()"));

        String video = read("app/src/mobile/java", "com/fongmi/android/tv/ui/activity", "VideoActivity.java");
        assertTrue("offline playback must force the direct runtime detail mode",
                method(video, "public static void startLocalFile(Activity activity, String path, String name, String drmKey)")
                        .contains("EXTRA_DETAIL_RUNTIME_MODE, Setting.DETAIL_OPEN_DIRECT"));
        assertTrue("local series must use LocalSeries id to keep real episode names",
                method(video, "public static void startLocalSeries(Activity activity, List<DownloadTask> series, DownloadTask current)")
                        .contains("LocalSeries.encode(seriesName, names, paths)"));
        assertTrue("offline playback must forward the saved ClearKey to the player",
                method(video, "public static void startLocalFile(Activity activity, String path, String name, String drmKey)")
                        .contains("EXTRA_LOCAL_DRM_KEY, drmKey"));
        assertTrue("local playback must restore the ClearKey onto the Result for decryption",
                method(video, "private void applyLocalDrmKey(Result result)")
                        .contains("result.setDrm(Drm.create(jwk"));
        assertTrue("local series must open the tapped episode by name and url",
                method(video, "public static void startLocalSeries(Activity activity, List<DownloadTask> series, DownloadTask current)")
                        .contains("putIntentPlaybackSelection(intent, \"\", \"\", currentName, currentUrl)"));

        String manager = read("app/src/mobile/java", PACKAGE, "DownloadManager.java");
        assertTrue(manager.contains("public synchronized void delete(Collection<String> ids)"));

        String setting = read("app/src/mobile/java", "com/fongmi/android/tv/ui/fragment", "SettingFragment.java");
        assertFalse("settings must not expose a downloads entry; home icon is the only entry",
                setting.contains("downloadEntry") || setting.contains("DownloadActivity"));
        String layout = read("app/src/mobile/res/layout", "", "fragment_setting.xml");
        assertFalse("settings layout must not contain the downloads row",
                layout.contains("android:id=\"@+id/downloadEntry\""));
        String vod = read("app/src/mobile/java", "com/fongmi/android/tv/ui/fragment", "VodFragment.java");
        assertTrue("home toolbar must keep the downloads icon entry",
                vod.contains("R.id.downloads") && vod.contains("DownloadActivity.start(requireActivity());"));
        String strings = read("app/src/mobile/res/values", "", "strings.xml");
        assertTrue(strings.contains("name=\"download_play\""));
    }

    @Test
    public void detailHeaderDownloadOpensEpisodeSelectionAndBatchEnqueue() throws Exception {
        String video = read("app/src/mobile/java", "com/fongmi/android/tv/ui/activity", "VideoActivity.java");
        assertTrue(video.contains("mBinding.downloadAction.setOnClickListener(view -> onDownloadAction());"));
        assertTrue(video.contains("mBinding.downloadAction.setOnLongClickListener"));
        assertTrue(video.contains("BatchDownloadDialog.REQUEST_KEY"));
        assertTrue(method(video, "private void onDownloadAction()").contains("BatchDownloadDialog.create()"));
        assertTrue(method(video, "private void onEpisodesDownload(ArrayList<Episode> items)")
                .contains("DownloadEnqueuer.enqueueEpisodes"));
        assertFalse("old control-bar download button must stay removed", video.contains("setupDownloadButton();"));
        String enqueuer = read("app/src/mobile/java", PACKAGE, "DownloadEnqueuer.java");
        assertTrue(enqueuer.contains("SiteApi.playerContentIsolated"));
        assertTrue(enqueuer.contains("DownloadManager.get().enqueue"));
        assertTrue("batch download must carry series grouping info",
                enqueuer.contains("DownloadManager.get().enqueue(name, pic, url, header, seriesKey, epName, drmKey)"));
        String manager = read("app/src/mobile/java", PACKAGE, "DownloadManager.java");
        assertTrue("enqueue must use per-series file paths",
                manager.contains("DownloadStore.fileName(displayName, url, seriesKey);"));
        assertTrue("series key must encode site+flag+name",
                enqueuer.contains("String seriesKey = (key == null"));
        assertTrue("batch download must persist the ClearKey JWK for local decryption",
                enqueuer.contains("result.getDrm().getKey()"));
        assertTrue("enqueue must store the drm key before its first persist",
                method(manager, "public synchronized DownloadTask enqueue(String displayName, String vodPic, String url, Map<String, String> header, String seriesKey, String episodeName, String drmKey)")
                        .contains("task.drmKey = drmKey == null ? \"\" : drmKey;"));
        assertTrue("DownloadTask must carry the saved drm key",
                read("app/src/mobile/java", PACKAGE, "DownloadTask.java").contains("public String drmKey = \"\";"));
        String localSeries = read("app/src/main/java", "com/fongmi/android/tv/api", "LocalSeries.java");
        assertTrue("LocalSeries must use a dedicated id scheme",
                localSeries.contains("SCHEME = \"local-series://\""));
        assertTrue("LocalSeries must preserve real episode names",
                localSeries.contains("Episode.create(item.name, item.url)"));
        String dialog = read("app/src/mobile/java", "com/fongmi/android/tv/ui/dialog", "BatchDownloadDialog.java");
        assertTrue(dialog.contains("setFragmentResult(REQUEST_KEY, bundle)"));
        assertTrue(dialog.contains("submit(Collections.singletonList(item))"));
        assertTrue(dialog.contains("DownloadActivity.start(activity)"));
        assertTrue(dialog.contains("GROUP_SIZE = 30"));
        assertTrue(dialog.contains("new GridLayoutManager(context, 3)"));
        assertTrue(dialog.contains("R.string.download_list"));
        assertTrue(dialog.contains("getString(R.string.download_group_range"));
        for (String layout : new String[]{"layout", "layout-land", "layout-sw600dp", "layout-sw600dp-land"}) {
            String xml = read("app/src/mobile/res/" + layout, "", "activity_video.xml");
            assertTrue(layout + " must expose the detail-header download action", xml.contains("@+id/downloadAction"));
        }
        String leanback = read("app/src/leanback/java", "com/fongmi/android/tv/ui/activity", "VideoActivity.java");
        assertFalse("leanback VideoActivity must not reference the download feature", leanback.contains("DownloadManager"));
    }

    @Test
    public void queueKeepsAtMostThreeRunningAndRefillsAfterEveryTerminalState() throws Exception {
        String manager = read("app/src/mobile/java", PACKAGE, "DownloadManager.java");
        assertTrue(manager.contains("MAX_RUNNING = 3"));
        assertTrue(manager.contains("task.state = DownloadTask.STATE_PENDING"));
        assertTrue(manager.contains("public synchronized void pumpQueue()"));
        assertTrue(manager.contains("private void launchLocked(DownloadTask task)"));
        assertTrue(manager.contains("pumpQueueAsync();"));
        assertTrue("cold start must requeue interrupted downloads",
                method(manager, "private static List<DownloadTask> normalize(List<DownloadTask> items)")
                        .contains("task.state = DownloadTask.STATE_PENDING"));
        String task = read("app/src/mobile/java", PACKAGE, "DownloadTask.java");
        assertTrue(task.contains("return \"排队中\";"));
    }

    @Test
    public void longPressGroupRowSelectsWholeSeries() throws Exception {
        String activity = read("app/src/mobile/java", PACKAGE, "DownloadActivity.java");
        assertTrue("long-pressing a collapsed group must act on the whole series",
                activity.contains("private void toggleGroupSelection(String key)"));
        assertTrue("group row must expose a long-press listener",
                activity.contains("itemView.setOnLongClickListener(longClick)"));
        assertTrue("group long-press must add every member when not all selected",
                activity.contains("else for (DownloadTask task : members) selected.add(task.id);"));
        assertTrue("group long-press must remove every member when all selected",
                activity.contains("if (all) for (DownloadTask task : members) selected.remove(task.id);"));
        assertTrue("group selection state must be visible in multi-select mode",
                activity.contains("R.string.download_group_selected_expandable"));
        assertTrue("toggle area must expand/collapse independently in multi-select mode",
                activity.contains("View.OnClickListener toggleClick = view -> toggleGroup(key);")
                        && activity.contains("toggle.setOnClickListener(toggleClick);"));
        String groupBind = method(activity, "void bind(String key, List<DownloadTask> members)");
        assertTrue("short press on the group row must always just toggle expand/collapse (original behavior unchanged)",
                groupBind.contains("itemView.setOnClickListener(toggleClick);")
                        && groupBind.contains("title.setOnClickListener(toggleClick);")
                        && groupBind.contains("poster.setOnClickListener(toggleClick);")
                        && groupBind.contains("status.setOnClickListener(toggleClick);")
                        && groupBind.contains("toggle.setOnClickListener(toggleClick);")
                        && !groupBind.contains("selectClick"));
        assertTrue("long press must enter multi-select from any child of the group row, not just itemView",
                groupBind.contains("itemView.setOnLongClickListener(longClick);")
                        && groupBind.contains("title.setOnLongClickListener(longClick);")
                        && groupBind.contains("poster.setOnLongClickListener(longClick);")
                        && groupBind.contains("status.setOnLongClickListener(longClick);")
                        && groupBind.contains("toggle.setOnLongClickListener(longClick);"));
        String strings = read("app/src/mobile/res/values", "", "strings.xml");
        assertTrue(strings.contains("name=\"download_group_selected_expandable\""));
    }

    @Test
    public void completedMp4MustKeepSeriesDirectoryPrefix() throws Exception {
        String manager = read("app/src/mobile/java", PACKAGE, "DownloadManager.java");
        String run = method(manager, "private void run(DownloadTask task)");
        assertFalse("单文件下载完成后不能把 fileName 回写成裸文件名，否则剧集目录前缀丢失、播放找不到文件",
                run.contains("task.fileName = target.getName()"));
        assertTrue("normalize 必须修复旧版本写坏的剧集 fileName",
                method(manager, "private static List<DownloadTask> normalize(List<DownloadTask> items)")
                        .contains("repairSeriesFileName(task)"));
        String repair = method(manager, "private static void repairSeriesFileName(DownloadTask task)");
        assertTrue("修复只能在新路径文件真实存在时回写，避免误伤正常任务",
                repair.contains("recovered.isFile() && recovered.length() > 0"));
        assertTrue("已有正确路径的任务不应被改动",
                repair.contains("if (DownloadStore.target(task).isFile()) return;"));
    }

    @Test
    public void h264ToAvccSubtractsStartCodesAndAllocatesExactSize() throws Exception {
        String muxer = read("app/src/mobile/java", PACKAGE, "HlsMp4Muxer.java");
        String toAvcc = method(muxer, "private static byte[] toAvcc(byte[] annexB) throws IOException");
        // 必须按起始码切分 NAL，且输出长度 = 4 字节前缀 + 去掉起始码后的 NAL 数据。
        assertTrue(toAvcc.contains("startCodeLength(annexB, i)"));
        assertTrue("AVCC length must subtract the removed start code, otherwise every sample throws",
                toAvcc.contains("total += 4 + (nalEnd - starts[k] - scLens[k]);"));
        assertTrue("AVCC conversion must be driven by the exact total, not annexB.length + nalCount*4",
                toAvcc.contains("byte[] result = new byte[total];"));
        // H264 csd 必须是去掉起始码的裸 SPS/PPS，sample 必须是 AVCC。
        assertTrue(muxer.contains("ByteBuffer.wrap(stripStartCode(initialization.get(0)))"));
        assertTrue(muxer.contains("track.isVideo() ? toAvcc(sample.bytes) : sample.bytes"));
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
