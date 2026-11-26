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
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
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
import java.util.List;
import java.util.Locale;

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
    private static final DebugLogOverlay INSTANCE = new DebugLogOverlay();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refreshRunnable = this::refresh;
    private Activity activity;
    private View panel;
    private View fab;
    private TextView logText;
    private ScrollView logScroll;
    private EditText filterEdit;
    private TextView[] tabViews;
    private boolean active;
    private boolean expanded = true;
    private boolean autoScroll = true;
    private boolean paused;
    private boolean fabMoved;
    private int tab = TAB_ALL;
    private String filter = "";
    private String lastRendered = "";
    private float touchX, touchY;
    private int fabLeft = -1, fabTop = -1;
    private int panelW = -1, panelH = -1;
    private int panelLeft = -1, panelTop = -1;
    private boolean panelMoved;
    private ScaleGestureDetector scaleDetector;
    private GestureDetector gestureDetector;
    private boolean scaling;
    private int[] tagColors;

    private DebugLogOverlay() {
    }

    public static DebugLogOverlay get() {
        return INSTANCE;
    }

    public boolean isActive() {
        return active;
    }

    /** 从设置入口打开，默认展开面板。 */
    public void show(Activity activity) {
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

    /** 完全关闭：移除悬浮层并停止刷新。 */
    public void hide() {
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
        logText = null;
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

        logText = new TextView(a);
        logText.setTextSize(10);
        logText.setTextColor(onSurfaceVariant);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextIsSelectable(true);
        logScroll = new ScrollView(a);
        logScroll.setBackgroundColor(surfaceDim);
        logScroll.addView(logText);
        root.addView(logScroll, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f));

        LinearLayout bottom = row(a);
        final TextView scrollToggle = actionText(a, "自动滚动:开", onSurfaceVariant, v -> {
            autoScroll = !autoScroll;
            ((TextView) v).setText(autoScroll ? "自动滚动:开" : "自动滚动:关");
            if (autoScroll) logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
        bottom.addView(actionText(a, "复制全部", onSurfaceVariant, v -> copy(logText.getText().toString())), actionParam());
        bottom.addView(actionText(a, "复制末条", onSurfaceVariant, v -> copyLast()), actionParam());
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
        lastRendered = "";
        refresh(true);
    }

    private void refresh() {
        refresh(false);
    }

    private void refresh(boolean forced) {
        if (activity == null || logText == null) return;
        if (paused && !forced) { handler.postDelayed(refreshRunnable, REFRESH_MS); return; }
        List<String> lines = DebugLogStore.snapshot();
        StringBuilder flat = new StringBuilder();
        for (String line : lines) {
            if (!matchesTab(line) || !matchesFilter(line)) continue;
            if (flat.length() > 0) flat.append('\n');
            flat.append(line);
        }
        String text = flat.toString();
        if (!text.equals(lastRendered)) {
            lastRendered = text;
            logText.setText(text.isEmpty() ? "暂无匹配的日志（请确认调试日志已开启）" : colorize(text));
            if (autoScroll) logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
        handler.postDelayed(refreshRunnable, REFRESH_MS);
    }

    private SpannableStringBuilder colorize(String text) {
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        int lineStart = 0;
        while (lineStart < text.length()) {
            int lineEnd = text.indexOf('\n', lineStart);
            if (lineEnd < 0) lineEnd = text.length();
            // 定位 "] tag:" 中的 tag 起点：第二个 ']' 后到 ": " 之间
            int firstBracket = text.indexOf('[', lineStart);
            if (firstBracket >= lineStart && firstBracket < lineEnd) {
                int secondBracket = text.indexOf('[', firstBracket + 1);
                if (secondBracket >= 0 && secondBracket < lineEnd) {
                    int bracketClose = text.indexOf(']', secondBracket);
                    int colon = bracketClose < 0 ? -1 : text.indexOf(": ", bracketClose + 1);
                    if (colon > bracketClose && colon <= lineEnd) {
                        int color = tagColors[Math.abs(tagOf(text.substring(lineStart, lineEnd)).hashCode()) % tagColors.length];
                        sb.setSpan(new ForegroundColorSpan(color), secondBracket, colon, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        sb.setSpan(new StyleSpan(Typeface.BOLD), secondBracket, colon, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
            }
            lineStart = lineEnd + 1;
        }
        return sb;
    }

    private boolean matchesFilter(String line) {
        return TextUtils.isEmpty(filter) || line.toLowerCase(Locale.ROOT).contains(filter.toLowerCase(Locale.ROOT));
    }

    private boolean matchesTab(String line) {
        if (tab == TAB_ALL) return true;
        String tag = tagOf(line).toLowerCase(Locale.ROOT);
        String low = line.toLowerCase(Locale.ROOT);
        if (tab == TAB_CONSOLE) {
            return tag.contains("spider") || tag.contains("quickjs") || tag.contains("python") || tag.contains("console")
                    || tag.contains("webhome") || low.contains("[debug]") || low.contains("[info]")
                    || low.contains("[error]") || low.contains("[stderr]");
        }
        if (tab == TAB_API) {
            return tag.contains("net") || tag.contains("http") || tag.contains("proxy") || tag.contains("api")
                    || tag.contains("cat-") || tag.contains("site") || low.contains("http://") || low.contains("https://");
        }
        return !(tag.contains("spider") || tag.contains("quickjs") || tag.contains("python")
                || tag.contains("net") || tag.contains("proxy"));
    }

    private String tagOf(String line) {
        int end = line.indexOf(']');
        if (end < 0) return "";
        int colon = line.indexOf(": ", end + 1);
        return colon < 0 ? "" : line.substring(end + 1, colon).trim();
    }

    private void copyLast() {
        String text = logText == null ? "" : logText.getText().toString();
        if (TextUtils.isEmpty(text)) return;
        String[] lines = text.split("\n");
        copy(lines[lines.length - 1]);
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
