package com.fongmi.android.tv.ui.custom;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.theme.ThemeController;
import com.fongmi.android.tv.theme.ThemeTokens;
import com.fongmi.android.tv.ui.dialog.LightDialog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.github.catvod.crawler.DebugLogStore;
import com.github.catvod.crawler.diagnostics.DiagnosticLogBuffer;
import com.github.catvod.crawler.diagnostics.DiagnosticReport;
import com.github.catvod.utils.Path;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 应用内调试日志悬浮面板。
 *
 * <p>从「调试日志」设置项打开后，日志以面板形式浮在当前页面上方；可收成可拖动的悬浮按钮，
 * 需要时再点开，避免面板长期挡住屏幕。面板内容实时读取 {@link DebugLogStore}，不依赖浏览器。
 * 悬浮层挂在 Activity 的 {@code android.R.id.content} 上，属于应用内浮层，不需要系统悬浮窗权限。
 */
public final class DebugLogOverlay {
    private static final int TAB_ALL = 0;
    private static final int TAB_CONSOLE = 1;
    private static final int TAB_API = 2;
    private static final int TAB_SYSTEM = 3;
    private static final long REFRESH_MS = 800L;
    private static final int MAX_CARDS = 150;
    private static final DebugLogOverlay INSTANCE = new DebugLogOverlay();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refreshRunnable = this::refresh;
    private Activity activity;
    private View panel;
    private View fab;
    private LinearLayout logList;
    private ScrollView logScroll;
    private EditText filterEdit;
    private TextView[] tabViews;
    private boolean active;
    private boolean expanded = true;
    private boolean autoScroll = false;
    private boolean paused;
    private boolean fabMoved;
    private int tab = TAB_ALL;
    private String filter = "";
    private String lastSignature = "";
    private final Set<String> expandedKeys = new HashSet<>();
    private float touchX, touchY;
    private int fabLeft = -1, fabTop = -1;
    private int panelW = -1, panelH = -1;
    private int panelLeft = -1, panelTop = -1;
    private boolean panelMoved;
    private ScaleGestureDetector scaleDetector;
    private GestureDetector gestureDetector;
    private boolean scaling;
    private int[] tagColors;

    /** 卡片标题中文映射，与网页端 DebugLogs.titleOf 保持一致；未收录 tag 保留英文原样。 */
    private static final Map<String, String> TAG_TITLES = buildTagTitles();

    private static Map<String, String> buildTagTitles() {
        Map<String, String> m = new HashMap<>();
        String[][] pairs = {
                {"exo-hls-adblock", "HLS广告过滤"}, {"exo-hls-detector", "HLS广告检测"}, {"exo-source", "媒体源创建"},
                {"exo-audio", "Exo音频"}, {"exo-audio-direct", "Exo音频直出"}, {"exo-buffer", "Exo缓冲"},
                {"exo-cache", "Exo缓存"}, {"exo-capability", "Exo能力探测"}, {"exo-decoder-profile", "Exo解码配置"},
                {"exo-dv", "Exo杜比视界"}, {"exo-enhance", "Exo画质增强"}, {"exo-frame", "Exo帧率"},
                {"exo-network", "Exo网络"}, {"exo-output", "Exo输出"}, {"exo-preload", "Exo预加载"},
                {"exo-tunnel", "Exo隧道解码"},
                {"tmdb", "TMDB元数据"}, {"TmdbService", "TMDB服务"}, {"tmdb-credential", "TMDB鉴权"},
                {"tmdb-detail-flow", "TMDB详情链路"}, {"tmdb-episode-sort", "TMDB集数排序"}, {"tmdb-inline", "TMDB内嵌"},
                {"tmdb-language-cache", "TMDB语言缓存"}, {"tmdb-match", "TMDB匹配"}, {"tmdb-prefetch", "TMDB预取"},
                {"tmdb-season", "TMDB剧集"}, {"tmdb-tv", "TMDB电视"}, {"tmdb-video", "TMDB视频"}, {"tmdb_image_save", "TMDB图片保存"},
                {"mpv", "MPV内核"}, {"mpv-anr", "MPV卡死检测"}, {"mpv-audio", "MPV音频"}, {"mpv-output", "MPV输出"},
                {"mpv-preload-cache", "MPV预载缓存"}, {"mpv-proxy", "MPV代理"}, {"mpv-recovery", "MPV恢复"},
                {"ijk", "IJK内核"}, {"ijk-buffer", "IJK缓冲"}, {"ijk-decode", "IJK解码"}, {"ijk-realtime", "IJK实时流"},
                {"ijk-runtime-profile", "IJK运行状态"}, {"ijk-subtitle", "IJK字幕"},
                {"lut", "画质增强"}, {"lut-exo", "Exo画质增强"}, {"lut-gl", "OpenGL画质增强"},
                {"lut-mpv", "MPV画质增强"}, {"lut-ui", "画质增强界面"},
                {"danmaku", "弹幕"}, {"danmaku-ws", "弹幕连接"}, {"danmaku-ws-metrics", "弹幕连接统计"},
                {"lyrics", "歌词"}, {"lyrics-loop", "歌词循环"}, {"lyrics-ui", "歌词界面"}, {"desktop-lyrics", "桌面歌词"},
                {"karaoke-pitch", "卡拉OK音高"}, {"audio-lyric", "音频歌词"}, {"audio-comment", "音频评论"},
                {"audio-auto-next", "音频自动连播"},
                {"ai-rec", "AI推荐"}, {"ai-title", "AI标题"}, {"ai-subtitle", "AI字幕"}, {"ai-group-rule", "AI分组规则"},
                {"ai-ad-detection", "AI广告识别"}, {"ai-diagnosis", "AI诊断"}, {"ai-episode-season", "AI剧集季数"},
                {"ai-report", "AI报告"}, {"ai-unavailable", "AI不可用"}, {"personal-rec", "个性化推荐"},
                {"intro-skip", "片头跳过"}, {"parse-job", "解析任务"}, {"parse-super", "超级解析"},
                {"playback-disk-buffer", "播放磁盘缓冲"}, {"playback-identity-resolve", "播放源识别"},
                {"playback-remote-sync", "播放远程同步"}, {"playback-webhook", "播放回调"},
                {"origin-play", "源播放"}, {"origin-detail", "源详情"}, {"origin-node", "源节点"}, {"origin-route", "源路由"},
                {"clearkey", "ClearKey解密"}, {"mpd-edl", "MPD编辑"}, {"mpd-sanitizer", "MPD修正"},
                {"hls-rule", "HLS规则"}, {"live-m3u8", "直播HLS"}, {"iso-source", "ISO媒体源"},
                {"iso-track", "ISO轨道"}, {"iso-cache", "ISO缓存"}, {"iso-native", "ISO原生"}, {"ad-block-stats", "广告拦截统计"},
                {"cache-scheduler", "缓存调度"}, {"detail-cache", "详情缓存"}, {"backup", "备份"},
                {"crash-recovery", "崩溃恢复"}, {"permission", "权限"}, {"jar-loader", "插件加载"},
                {"node", "Node运行时"}, {"plugin-js", "JS插件"}, {"plugin-panel", "插件面板"},
                {"git-cloud", "Git云"}, {"local-proxy", "本地代理"}, {"apk-push", "APK推送"},
                {"apk-push-url", "APK推送地址"}, {"csp-warmup", "CSP预热"}, {"custom-csp", "自定义CSP"},
                {"database", "数据库"}, {"resources", "资源"}, {"remote", "远程"}, {"subtitle-restore", "字幕恢复"},
                {"surface-size", "画面尺寸"}, {"webtheme-runtime", "网页主题"}, {"youtube-iframe", "YouTube内嵌"},
                {"process-exit", "进程退出"}, {"base-loader", "基础加载"}, {"manage-webview", "WebView管理"},
                {"webview-probe", "WebView探测"}, {"webview-sniff", "WebView嗅探"}, {"webview-parse", "WebView解析"},
                {"cat-source", "站源"}, {"cat-spider", "站源爬虫"}, {"cat-web", "站源网络"},
                {"cat-action", "站源动作"}, {"cat-msg", "站源消息"},
                {"JsLoader", "JS加载器"}, {"ad", "广告配置"}, {"app-exit", "应用退出"},
                {"audio-artwork", "音频封面"}, {"audio-mode", "音频模式"}, {"audio-playlist", "音频播放列表"},
                {"backdrop", "背景图"}, {"collect-flow", "收藏链路"}, {"config-cache", "配置缓存"},
                {"download-drm", "DRM下载"}, {"enhance", "画质设置"}, {"karaoke-result", "卡拉OK识别结果"},
                {"pan-diagnostic", "网盘诊断"}, {"short-drama-queue", "短剧队列"}, {"site-dialog", "站点选择弹窗"},
                {"video-episode", "视频选集"}, {"video-flow", "视频详情页链路"}, {"vod-api", "点播接口"}
        };
        for (String[] pair : pairs) m.put(pair[0], pair[1]);
        return m;
    }

    /** 与网页端 titleOf 相同的前缀兜底：映射未命中时按前缀给中文分类标题。 */
    private static String titleOf(String tag) {
        if (TextUtils.isEmpty(tag)) return "LOG";
        String exact = TAG_TITLES.get(tag);
        if (exact != null) return exact;
        String t = tag.toLowerCase(Locale.ROOT);
        if (t.startsWith("exo-")) return "ExoPlayer事件";
        if (t.startsWith("tmdb")) return "TMDB元数据";
        if (t.startsWith("mpv")) return "MPV内核";
        if (t.startsWith("ijk")) return "IJK内核";
        if (t.startsWith("lut")) return "画质增强";
        if (t.startsWith("ai-")) return "AI智能";
        if (t.startsWith("danmaku")) return "弹幕";
        if (t.startsWith("lyrics")) return "歌词";
        if (t.startsWith("cache")) return "缓存";
        if (t.startsWith("config")) return "配置";
        if (t.startsWith("audio")) return "音频";
        if (t.startsWith("video")) return "视频";
        if (t.startsWith("nsd")) return "局域网发现";
        if (t.startsWith("webhome")) return "WebHome";
        if (t.startsWith("webview")) return "WebView";
        if (t.startsWith("proxy")) return "代理";
        if (t.startsWith("crash")) return "崩溃处理";
        if (t.startsWith("iso-")) return "ISO文件";
        if (t.startsWith("hls-")) return "HLS播放";
        if (t.startsWith("playback")) return "播放链路";
        return tag;
    }

    private DebugLogOverlay() {
    }

    public static DebugLogOverlay get() {
        return INSTANCE;
    }

    public boolean isActive() {
        return active;
    }

    /** 从设置入口打开，默认收成悬浮球；用户点开后再切页面会保留展开状态。 */
    public void show(Activity activity) {
        mount(activity, false);
    }

    /** 从首页快捷入口直接展开面板，省去再点一次悬浮球。 */
    public void showExpanded(Activity activity) {
        mount(activity, true);
    }

    /** Activity 回到前台时把悬浮层迁移到当前页面，保证跨页面仍然可用。 */
    public void onResume(Activity activity) {
        if (!active || this.activity == activity) return;
        mount(activity, expanded);
    }

    public void onDestroy(Activity activity) {
        if (this.activity == activity) unmount();
    }

    /** 完全关闭：移除悬浮层、停止刷新，并关闭调试日志总开关（否则日志仍在后台记录，设置页仍显示开启）。 */
    public void hide() {
        Setting.putDebugLog(false);
        unmount();
        active = false;
        activity = null;
    }

    private void mount(Activity a, boolean exp) {
        unmount();
        activity = a;
        expanded = exp;
        build(a);
        addCurrentView();
        active = true;
        handler.post(refreshRunnable);
    }

    private void unmount() {
        handler.removeCallbacks(refreshRunnable);
        removeCurrentView();
        panel = null;
        fab = null;
        logList = null;
        logScroll = null;
        filterEdit = null;
        tabViews = null;
    }

    private void removeCurrentView() {
        View v = expanded ? panel : fab;
        if (v != null && v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
    }

    private void addCurrentView() {
        if (activity == null) return;
        ViewGroup content = activity.findViewById(android.R.id.content);
        View v = expanded ? panel : fab;
        if (v == null || content == null) return;
        FrameLayout.LayoutParams lp;
        if (expanded) {
            int screenW = ResUtil.getScreenWidth(activity);
            int screenH = ResUtil.getScreenHeight(activity);
            if (panelW <= 0) panelW = Math.min(screenW - dp(16), dp(560));
            if (panelH <= 0) panelH = Math.round(screenH * 0.72f);
            panelW = Math.max(dp(240), Math.min(panelW, screenW - dp(16)));
            panelH = Math.max(dp(200), Math.min(panelH, screenH - dp(48)));
            lp = new FrameLayout.LayoutParams(panelW, panelH);
            if (panelLeft >= 0 && panelTop >= 0) {
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.leftMargin = panelLeft;
                lp.topMargin = panelTop;
            } else {
                lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                lp.bottomMargin = ResUtil.dp2px(24);
            }
        } else {
            int size = ResUtil.dp2px(56);
            int screenW = ResUtil.getScreenWidth(activity);
            int screenH = ResUtil.getScreenHeight(activity);
            lp = new FrameLayout.LayoutParams(size, size);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.leftMargin = fabLeft >= 0 ? fabLeft : screenW - size - ResUtil.dp2px(16);
            lp.topMargin = fabTop >= 0 ? fabTop : screenH / 2;
        }
        v.setLayoutParams(lp);
        content.addView(v);
    }

    private void setExpanded(boolean exp) {
        removeCurrentView();
        expanded = exp;
        addCurrentView();
        if (exp) handler.post(refreshRunnable);
    }

    private void applyPanelSize() {
        if (panel == null || !(panel.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) panel.getLayoutParams();
        lp.width = panelW;
        lp.height = panelH;
        panel.setLayoutParams(lp);
    }

    private void applyPanelPosition() {
        if (panel == null || !(panel.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) panel.getLayoutParams();
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = panelLeft;
        lp.topMargin = panelTop;
        lp.bottomMargin = 0;
        panel.setLayoutParams(lp);
    }

    private int firstPanelLeft() {
        if (panel != null && panel.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) panel.getLayoutParams();
            if (lp.leftMargin > 0) return lp.leftMargin;
        }
        int screenW = activity == null ? 0 : ResUtil.getScreenWidth(activity);
        return Math.max(0, (screenW - panelW) / 2);
    }

    private int firstPanelTop() {
        if (panel != null && panel.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) panel.getLayoutParams();
            if (lp.topMargin > 0) return lp.topMargin;
        }
        int screenH = activity == null ? 0 : ResUtil.getScreenHeight(activity);
        return Math.max(0, screenH - panelH - dp(24));
    }

    private void build(Activity a) {
        ThemeTokens tokens = ThemeController.current();
        final int onSurface = tokens.colorOnSurface();
        int onSurfaceVariant = tokens.colorOnSurfaceVariant();
        int surfaceDim = tokens.colorSurfaceDim();
        final int primaryContainer = tokens.colorPrimaryContainer();
        int primary = tokens.colorPrimary();
        int onPrimary = tokens.colorOnPrimary();
        tagColors = new int[]{primary, tokens.colorSecondary(), tokens.colorTertiary(),
                tokens.colorError(), tokens.colorPrimaryContainer()};

        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(LightDialog.shell(a));
        root.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout titleRow = row(a);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(a);
        title.setText("调试日志");
        title.setTextColor(onSurface);
        title.setTextSize(16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        titleRow.addView(actionText(a, "收起", onSurfaceVariant, v -> setExpanded(false)));
        titleRow.addView(actionText(a, "关闭", onSurfaceVariant, v -> hide()));
        root.addView(titleRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        LinearLayout tabRow = row(a);
        final String[] labels = {"全部", "控制台", "接口", "系统"};
        final int[] tabIds = {TAB_ALL, TAB_CONSOLE, TAB_API, TAB_SYSTEM};
        tabViews = new TextView[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final int which = tabIds[i];
            TextView chip = chip(a, labels[i], onSurface);
            chip.setOnClickListener(v -> {
                tab = which;
                updateTabStyles(onSurface, primaryContainer);
                forceRefresh();
            });
            tabViews[i] = chip;
            tabRow.addView(chip, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        }
        root.addView(tabRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        updateTabStyles(onSurface, primaryContainer);

        LinearLayout filterRow = row(a);
        filterRow.setGravity(Gravity.CENTER_VERTICAL);
        filterEdit = new EditText(a);
        filterEdit.setHint("输入关键词过滤");
        filterEdit.setTextColor(onSurface);
        filterEdit.setSingleLine(true);
        filterEdit.setTextSize(13);
        filterRow.addView(filterEdit, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        filterRow.addView(actionText(a, "清空过滤", onSurfaceVariant, v -> {
            filterEdit.setText("");
            filter = "";
            forceRefresh();
        }));
        filterEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                filter = s == null ? "" : s.toString();
                forceRefresh();
            }
            @Override public void afterTextChanged(Editable e) { }
        });
        root.addView(filterRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        logList = new LinearLayout(a);
        logList.setOrientation(LinearLayout.VERTICAL);
        logList.setPadding(dp(4), dp(4), dp(4), dp(4));
        logScroll = new ScrollView(a);
        logScroll.setBackgroundColor(surfaceDim);
        logScroll.addView(logList, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        root.addView(logScroll, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f));

        LinearLayout bottom = row(a);
        final TextView scrollToggle = actionText(a, "自动滚动:关", onSurfaceVariant, v -> {
            autoScroll = !autoScroll;
            ((TextView) v).setText(autoScroll ? "自动滚动:开" : "自动滚动:关");
            if (autoScroll) logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
        bottom.addView(actionText(a, "全部展开", onSurfaceVariant, v -> {
            boolean allExpanded = toggleExpandAll();
            ((TextView) v).setText(allExpanded ? "全部收起" : "全部展开");
        }), actionParam());
        bottom.addView(actionText(a, "复制全部", onSurfaceVariant, v -> copyAll()), actionParam());
        bottom.addView(actionText(a, "下载全部", onSurfaceVariant, v -> downloadAll()), actionParam());
        root.addView(bottom, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        LinearLayout bottom2 = row(a);
        final TextView pauseToggle = actionText(a, "暂停", onSurfaceVariant, v -> {
            paused = !paused;
            ((TextView) v).setText(paused ? "继续" : "暂停");
            if (!paused) forceRefresh();
        });
        bottom2.addView(pauseToggle, actionParam());
        bottom2.addView(actionText(a, "清空", onSurfaceVariant, v -> {
            DebugLogStore.clear();
            forceRefresh();
        }), actionParam());
        bottom2.addView(scrollToggle, actionParam());
        bottom2.addView(actionText(a, a.getString(R.string.debug_log_open_browser), onSurfaceVariant, v -> openBrowser()), actionParam());
        root.addView(bottom2, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        panel = root;
        scaleDetector = new ScaleGestureDetector(a, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                int screenW = ResUtil.getScreenWidth(activity);
                int screenH = ResUtil.getScreenHeight(activity);
                panelW = Math.max(dp(240), Math.min(Math.round(panelW * factor), screenW - dp(16)));
                panelH = Math.max(dp(200), Math.min(Math.round(panelH * factor), screenH - dp(48)));
                applyPanelSize();
                return true;
            }
        });
        gestureDetector = new GestureDetector(a, new GestureDetector.SimpleOnGestureListener() {
            @Override public void onLongPress(MotionEvent e) {
                if (scaling) return;
                panelMoved = true;
                panelLeft = firstPanelLeft();
                panelTop = firstPanelTop();
            }
            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                if (!panelMoved) return false;
                panelLeft -= Math.round(dx);
                panelTop -= Math.round(dy);
                panelLeft = Math.max(0, Math.min(panelLeft, ResUtil.getScreenWidth(activity) - panelW));
                panelTop = Math.max(0, Math.min(panelTop, ResUtil.getScreenHeight(activity) - panelH));
                applyPanelPosition();
                return true;
            }
        });
        titleRow.setOnTouchListener((v, event) -> {
            if (event.getPointerCount() > 1) scaling = true;
            scaleDetector.onTouchEvent(event);
            gestureDetector.onTouchEvent(event);
            if (event.getAction() == MotionEvent.ACTION_UP || event.getAction() == MotionEvent.ACTION_CANCEL) {
                scaling = false;
                panelMoved = false;
            }
            // 不拦截子 view（收起/关闭按钮）的点击
            return panelMoved || scaling;
        });

        TextView ball = new TextView(a);
        ball.setText("日志");
        ball.setTextColor(onPrimary);
        ball.setTextSize(13);
        ball.setGravity(Gravity.CENTER);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(primary);
        ball.setBackground(gd);
        ball.setOnTouchListener(this::dragFab);
        fab = ball;
    }

    private boolean dragFab(View v, MotionEvent event) {
        int action = event.getAction();
        if (action == MotionEvent.ACTION_DOWN) {
            touchX = event.getRawX();
            touchY = event.getRawY();
            fabMoved = false;
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            int dx = (int) (event.getRawX() - touchX);
            int dy = (int) (event.getRawY() - touchY);
            if (Math.abs(dx) + Math.abs(dy) < 6) return true;
            fabMoved = true;
            if (v.getLayoutParams() instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
                fabLeft = lp.leftMargin + dx;
                fabTop = lp.topMargin + dy;
                lp.leftMargin = fabLeft;
                lp.topMargin = fabTop;
                v.setLayoutParams(lp);
            }
            touchX = event.getRawX();
            touchY = event.getRawY();
            return true;
        }
        if (action == MotionEvent.ACTION_UP) {
            if (!fabMoved) setExpanded(true);
            return true;
        }
        return true;
    }

    private void updateTabStyles(int onSurface, int primaryContainer) {
        if (tabViews == null) return;
        int[] tabIds = {TAB_ALL, TAB_CONSOLE, TAB_API, TAB_SYSTEM};
        for (int i = 0; i < tabViews.length; i++) {
            GradientDrawable gd = new GradientDrawable();
            gd.setCornerRadius(dp(10));
            gd.setColor(tabIds[i] == tab ? primaryContainer : Color.TRANSPARENT);
            tabViews[i].setBackground(gd);
        }
    }

    private void forceRefresh() {
        lastSignature = "";
        refresh(true);
    }

    private void refresh() {
        refresh(false);
    }

    private void refresh(boolean forced) {
        if (activity == null || logList == null) return;
        if (paused && !forced) { handler.postDelayed(refreshRunnable, REFRESH_MS); return; }
        List<String> lines = DebugLogStore.snapshot();
        List<String> shown = new java.util.ArrayList<>();
        for (String line : lines) {
            if (!matchesTab(line) || !matchesFilter(line)) continue;
            shown.add(line);
        }
        if (shown.size() > MAX_CARDS) shown = shown.subList(shown.size() - MAX_CARDS, shown.size());
        String signature = shown.size() + "|" + (shown.isEmpty() ? "" : shown.get(0)) + "|" + (shown.isEmpty() ? "" : shown.get(shown.size() - 1));
        if (!signature.equals(lastSignature)) {
            lastSignature = signature;
            renderCards(shown);
        }
        handler.postDelayed(refreshRunnable, REFRESH_MS);
    }

    /** 把日志渲染成可折叠卡片：摘要行常显，展开后显示完整内容，每条独立复制。 */
    private void renderCards(List<String> lines) {
        int scrollY = logScroll.getScrollY();
        logList.removeAllViews();
        if (lines.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("暂无匹配的日志（请确认调试日志已开启）");
            empty.setTextColor(tagColors[0]);
            empty.setTextSize(12);
            empty.setPadding(dp(8), dp(12), dp(8), dp(12));
            logList.addView(empty);
            return;
        }
        int onSurfaceVariant = ThemeController.current().colorOnSurfaceVariant();
        for (String line : lines) renderCard(line, onSurfaceVariant);
        if (autoScroll) logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        else logScroll.post(() -> logScroll.scrollTo(0, scrollY));
    }

    private void renderCard(final String line, int onSurfaceVariant) {
        String tag = tagOf(line);
        int color = tagColors[TextUtils.isEmpty(tag) ? 0 : Math.abs(tag.hashCode()) % tagColors.length];
        final boolean expandedCard = expandedKeys.contains(line);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(ThemeController.current().colorSurfaceContainerHigh());
        card.setBackground(bg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        cardLp.bottomMargin = dp(6);
        card.setLayoutParams(cardLp);

        LinearLayout head = row(activity);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(8), dp(6), dp(6), dp(6));
        TextView arrow = new TextView(activity);
        arrow.setText(expandedCard ? "▼" : "▶");
        arrow.setTextColor(color);
        arrow.setTextSize(12);
        head.addView(arrow, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));

        TextView summary = new TextView(activity);
        String time = timeOf(line);
        summary.setText(titleOf(tag) + (TextUtils.isEmpty(time) ? "" : "  " + time));
        summary.setTextColor(color);
        summary.setTextSize(12);
        summary.setTypeface(Typeface.DEFAULT_BOLD);
        summary.setSingleLine(true);
        summary.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(summary, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

        TextView copyBtn = actionText(activity, "复制", color, v -> copy(line));
        head.addView(copyBtn, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        card.addView(head, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        if (expandedCard) {
            TextView detail = new TextView(activity);
            String full = line.length() > 2000 ? line.substring(0, 2000) + "\n…(已截断)" : line;
            detail.setText(full);
            detail.setTextColor(onSurfaceVariant);
            detail.setTextSize(11);
            detail.setTypeface(Typeface.MONOSPACE);
            detail.setTextIsSelectable(true);
            detail.setPadding(dp(12), dp(2), dp(8), dp(8));
            card.addView(detail, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        }

        card.setOnClickListener(v -> {
            if (expandedKeys.contains(line)) expandedKeys.remove(line);
            else expandedKeys.add(line);
            renderCards(currentShown());
        });
        logList.addView(card);
    }

    /** 当前过滤后的日志（重渲染时用，保证展开/折叠后内容一致）。 */
    private List<String> currentShown() {
        List<String> lines = DebugLogStore.snapshot();
        List<String> shown = new java.util.ArrayList<>();
        for (String line : lines) {
            if (!matchesTab(line) || !matchesFilter(line)) continue;
            shown.add(line);
        }
        if (shown.size() > MAX_CARDS) shown = shown.subList(shown.size() - MAX_CARDS, shown.size());
        return shown;
    }

    private String timeOf(String line) {
        // 格式: yyyy-MM-dd HH:mm:ss.SSS [thread] tag: ...
        int colon = line.indexOf(' ');
        if (colon < 0) return "";
        int end = line.indexOf(' ', colon + 1);
        return end < 0 ? "" : line.substring(colon + 1, end);
    }

    private boolean matchesFilter(String line) {
        return TextUtils.isEmpty(filter) || line.toLowerCase(Locale.ROOT).contains(filter.toLowerCase(Locale.ROOT));
    }

    private boolean matchesTab(String line) {
        if (tab == TAB_ALL) return true;
        int category = categoryOf(line);
        return tab == TAB_CONSOLE ? category == 1 : tab == TAB_API ? category == 2 : category == 3;
    }

    /**
     * 把一条日志归入互斥的单一分类，避免同一条日志同时命中多个 tab。
     * 返回 1=控制台 2=接口 3=系统。
     *
     * <p>爬虫接口调用（callLogged 产生的 {@code xxx done/failed site=...}）归入「接口」，
     * 与网页端「站源」分类语义对齐；爬虫的 console 级别输出仍留在「控制台」。</p>
     */
    private int categoryOf(String line) {
        String tag = tagOf(line).toLowerCase(Locale.ROOT);
        String low = line.toLowerCase(Locale.ROOT);
        boolean spider = tag.contains("spider") || tag.contains("quickjs") || tag.contains("python") || tag.contains("cat-");
        // 爬虫接口调用（callLogged）优先，避免被 spider tag 误判为控制台。
        if (isApiCall(spider, low)) return 2;
        // 控制台来源优先于 URL 关键词：网页控制台里打印的 URL 不算接口调用。
        if (tag.contains("console") || tag.contains("webhome")) return 1;
        // 网络/代理/站点请求归入接口。
        if (tag.contains("net") || tag.contains("http") || tag.contains("proxy") || tag.contains("api")
                || tag.contains("site") || low.contains("http://") || low.contains("https://")) return 2;
        // 其余带日志级别标记的归入控制台。
        if (low.contains("[debug]") || low.contains("[info]") || low.contains("[warn]")
                || low.contains("[error]") || low.contains("[stderr]")) return 1;
        return 3;
    }

    /** 识别 callLogged 产生的接口调用日志：接口方法名 + done/failed site=。 */
    private boolean isApiCall(boolean spider, String low) {
        if (!spider || !(low.contains(" site="))) return false;
        boolean method = low.contains("homecontent") || low.contains("homevideocontent")
                || low.contains("categorycontent") || low.contains("detailcontent")
                || low.contains("searchcontent") || low.contains("playercontent") || low.contains("livecontent");
        return method && (low.contains(" done ") || low.contains(" failed "));
    }

    private String tagOf(String line) {
        int end = line.indexOf(']');
        if (end < 0) return "";
        int colon = line.indexOf(": ", end + 1);
        return colon < 0 ? "" : line.substring(end + 1, colon).trim();
    }

    /** 全部展开/全部收起当前显示的日志卡片，返回操作后是否处于全部展开状态。 */
    private boolean toggleExpandAll() {
        List<String> shown = currentShown();
        if (shown.isEmpty()) return false;
        boolean allExpanded = true;
        for (String line : shown) {
            if (!expandedKeys.contains(line)) { allExpanded = false; break; }
        }
        expandedKeys.clear();
        if (!allExpanded) expandedKeys.addAll(shown);
        renderCards(shown);
        return !allExpanded;
    }
    private void copyAll() {
        List<String> lines = DebugLogStore.snapshot();
        if (lines.isEmpty()) return;
        copy(String.join("\n", lines));
    }

    private void copy(String text) {
        if (activity == null || TextUtils.isEmpty(text)) return;
        ClipboardManager manager = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager != null) manager.setPrimaryClip(ClipData.newPlainText("调试日志", text));
        Notify.show("已复制");
    }

    /** 复用网页端 /debug/logs.txt 的导出源，把完整日志保存到 WebHTV 目录。 */
    private void downloadAll() {
        new Thread(() -> {
            try {
                String name = "webhtv-debug-log-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".txt";
                File dir = Path.root("WebHTV");
                if (!dir.exists() && !dir.mkdirs()) throw new java.io.IOException("无法创建目录 " + dir.getAbsolutePath());
                File target = new File(dir, name);
                DiagnosticLogBuffer.Export source = DiagnosticReport.text(DebugLogStore.export());
                try (InputStream input = source.input; OutputStream output = new FileOutputStream(target)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
                }
                final String path = target.getAbsolutePath();
                if (activity != null) handler.post(() -> Notify.show("日志已保存：" + path));
            } catch (Exception e) {
                if (activity != null) handler.post(() -> Notify.show("日志保存失败：" + e.getMessage()));
            }
        }, "debug-log-download").start();
    }

    private void openBrowser() {
        if (activity == null) return;
        Server.get().start();
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(Server.get().getAddress(false) + "/debug/logs")));
        } catch (Exception e) {
            Notify.show(R.string.debug_log_no_browser);
        }
    }

    private static LinearLayout row(Context c) {
        LinearLayout layout = new LinearLayout(c);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        return layout;
    }

    private static LinearLayout.LayoutParams actionParam() {
        return new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
    }

    private static TextView actionText(Context c, String label, int color, View.OnClickListener listener) {
        TextView tv = new TextView(c);
        tv.setText(label);
        tv.setTextColor(color);
        tv.setTextSize(12);
        tv.setPadding(dp(6), dp(4), dp(6), dp(4));
        tv.setOnClickListener(listener);
        return tv;
    }

    private static TextView chip(Context c, String label, int color) {
        TextView tv = new TextView(c);
        tv.setText(label);
        tv.setTextColor(color);
        tv.setTextSize(12);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(4), dp(6), dp(4), dp(6));
        return tv;
    }

    private static int dp(int value) {
        return ResUtil.dp2px(value);
    }
}
