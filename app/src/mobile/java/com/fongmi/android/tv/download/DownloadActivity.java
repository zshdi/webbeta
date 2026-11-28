package com.fongmi.android.tv.download;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.resource.bitmap.CenterCrop;
import com.bumptech.glide.load.resource.bitmap.RoundedCorners;
import com.bumptech.glide.request.RequestOptions;
import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.ui.activity.VideoActivity;
import com.fongmi.android.tv.utils.Notify;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 手机端内置下载列表。
 *
 * <p>刻意用程序化 UI：不新增列表 item 的布局 XML / ViewBinding 生成类，也就不会碰到
 * 两个 flavor 的布局契约测试；本类只在 mobile 源码集里，电视包完全不编译它。</p>
 *
 * <p>同一部剧默认折叠成一个剧集组行，展开后才是逐集行。多选/删除按实际下载集数统计，
 * 折叠的集也会被全选/批量删除覆盖；已完成项点击直接走本地 file 播放。</p>
 */
public final class DownloadActivity extends AppCompatActivity implements DownloadManager.Listener {

    private static final int ROW_GROUP = 0;
    private static final int ROW_EPISODE = 1;
    private static final int ROW_CARD = 2;

    private static final class Row {
        final int type;
        final String key;
        final DownloadTask task;

        Row(int type, String key, DownloadTask task) {
            this.type = type;
            this.key = key;
            this.task = task;
        }
    }

    private final List<DownloadTask> items = new ArrayList<>();
    private final Map<String, List<DownloadTask>> groups = new LinkedHashMap<>();
    private final List<Row> rows = new ArrayList<>();
    private final Set<String> expanded = new LinkedHashSet<>();
    private final Set<String> selected = new LinkedHashSet<>();
    private final Adapter adapter = new Adapter();
    private androidx.recyclerview.widget.LinearLayoutManager layoutManager;
    private GridLayoutManager gridLayoutManager;
    private RecyclerView recycler;
    private String activeGroupKey;
    private int savedGridPosition = RecyclerView.NO_POSITION;

    private TextView empty;
    private LinearLayout detailBar;
    private TextView detailTitle;
    private TextView selectionMode;
    private TextView selectAll;
    private TextView deleteSelected;
    private TextView selectionInfo;
    private boolean selecting;

    public static void start(Context context) {
        Intent intent = new Intent(context, DownloadActivity.class);
        if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.download_title);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF1B1B1F);

        detailBar = new LinearLayout(this);
        detailBar.setOrientation(LinearLayout.HORIZONTAL);
        detailBar.setGravity(Gravity.CENTER_VERTICAL);
        detailBar.setBackgroundColor(0xFF232329);
        detailBar.setPadding(dp(16), dp(10), dp(16), dp(10));
        TextView detailBack = actionButton(this, R.string.download_detail_back);
        detailTitle = new TextView(this);
        detailTitle.setTextColor(0xFFFFFFFF);
        detailTitle.setTextSize(16);
        detailTitle.setSingleLine(true);
        detailTitle.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        detailBar.addView(detailBack);
        detailBar.addView(detailTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        detailBack.setOnClickListener(view -> exitGroupDetail());
        detailBar.setVisibility(View.GONE);
        root.addView(detailBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(buildSelectionBar());

        empty = new TextView(this);
        empty.setText(R.string.download_empty);
        empty.setTextColor(0xFFB0B0B8);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(16), dp(48), dp(16), dp(48));
        root.addView(empty, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        recycler = new RecyclerView(this);
        layoutManager = new LinearLayoutManager(this);
        gridLayoutManager = new GridLayoutManager(this, gridSpanCount());
        recycler.setLayoutManager(gridLayoutManager);
        recycler.setAdapter(adapter);
        recycler.setHasFixedSize(false);
        root.addView(recycler, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (selecting) exitSelection();
                else if (activeGroupKey != null) exitGroupDetail();
                else finish();
            }
        });

        DownloadManager.get().addListener(this);
        updateSelectionUi();
        reload();
    }

    @Override
    protected void onDestroy() {
        DownloadManager.get().removeListener(this);
        super.onDestroy();
    }

    @Override
    public void onChanged() {
        App.post(this::reload);
    }

    private LinearLayout buildSelectionBar() {
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setPadding(dp(16), dp(4), dp(16), dp(4));

        selectionMode = actionButton(this, R.string.download_select);
        selectAll = actionButton(this, R.string.download_select_all);
        deleteSelected = actionButton(this, R.string.download_delete_selected, 0);
        selectionInfo = new TextView(this);
        selectionInfo.setTextColor(0xFFB0B0B8);
        selectionInfo.setTextSize(13);
        selectionInfo.setGravity(Gravity.END);

        controls.addView(selectionMode);
        controls.addView(selectAll);
        controls.addView(deleteSelected);
        controls.addView(selectionInfo, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        selectionMode.setOnClickListener(view -> {
            if (selecting) exitSelection();
            else enterSelection(null);
        });
        selectAll.setOnClickListener(view -> {
            if (!selecting) enterSelection(null);
            toggleSelectAll();
        });
        deleteSelected.setOnClickListener(view -> confirmDeleteSelected());
        return controls;
    }

    private void reload() {
        if (isFinishing() || isDestroyed()) return;
        RecyclerView.LayoutManager baseManager = recycler == null ? null : recycler.getLayoutManager();
        LinearLayoutManager currentManager = baseManager instanceof LinearLayoutManager ? (LinearLayoutManager) baseManager : null;
        int scrollPosition = currentManager == null ? RecyclerView.NO_POSITION : currentManager.findFirstVisibleItemPosition();
        int scrollOffset = 0;
        if (currentManager != null && scrollPosition != RecyclerView.NO_POSITION) {
            View first = currentManager.findViewByPosition(scrollPosition);
            if (first != null) scrollOffset = first.getTop();
        }
        List<DownloadTask> snapshot = DownloadManager.get().tasks();
        items.clear();
        items.addAll(snapshot);
        Collections.sort(items, (a, b) -> {
            int byGroup = a.seriesGroupKey().compareTo(b.seriesGroupKey());
            if (byGroup != 0) return byGroup;
            int byEpisode = Integer.compare(a.episodeNumber(), b.episodeNumber());
            if (byEpisode != 0) return byEpisode;
            int byName = a.episodeLabel().compareTo(b.episodeLabel());
            if (byName != 0) return byName;
            return Long.compare(b.createTime, a.createTime);
        });
        groups.clear();
        for (DownloadTask task : items) {
            String key = task.seriesGroupKey();
            List<DownloadTask> members = groups.get(key);
            if (members == null) {
                members = new ArrayList<>();
                groups.put(key, members);
            }
            members.add(task);
        }
        rows.clear();
        if (activeGroupKey != null) {
            List<DownloadTask> members = groups.get(activeGroupKey);
            if (members == null || members.isEmpty()) {
                activeGroupKey = null;
            } else {
                for (DownloadTask task : members) rows.add(new Row(ROW_EPISODE, activeGroupKey, task));
            }
        }
        if (activeGroupKey == null) {
            for (Map.Entry<String, List<DownloadTask>> entry : groups.entrySet()) {
                rows.add(new Row(ROW_CARD, entry.getKey(), entry.getValue().get(0)));
            }
        }
        Set<String> liveIds = new HashSet<>();
        for (DownloadTask task : items) liveIds.add(task.id);
        selected.retainAll(liveIds);
        if (selecting && items.isEmpty()) selecting = false;

        empty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        updateSelectionUi();
        syncViewMode();

        boolean detail = activeGroupKey != null;
        RecyclerView.LayoutManager wanted = detail ? layoutManager : gridLayoutManager;
        if (recycler.getLayoutManager() != wanted) {
            recycler.setLayoutManager(wanted);
            recycler.scrollToPosition(0);
        } else {
            adapter.notifyDataSetChanged();
            if (scrollPosition != RecyclerView.NO_POSITION && scrollPosition < rows.size()) {
                if (detail) layoutManager.scrollToPositionWithOffset(scrollPosition, scrollOffset);
                else gridLayoutManager.scrollToPositionWithOffset(scrollPosition, scrollOffset);
            }
        }
    }

    /** 网格层与详情层切换时同步标题栏与列数。 */
    private void syncViewMode() {
        boolean detail = activeGroupKey != null;
        if (detailBar != null) detailBar.setVisibility(detail ? View.VISIBLE : View.GONE);
        if (detail && detailTitle != null) {
            List<DownloadTask> members = groups.get(activeGroupKey);
            detailTitle.setText(members == null || members.isEmpty() ? "" : groupTitle(members));
        }
        if (gridLayoutManager != null) gridLayoutManager.setSpanCount(gridSpanCount());
    }

    private int gridSpanCount() {
        return getResources().getConfiguration().smallestScreenWidthDp >= 600 ? 4 : 3;
    }

    private void enterGroupDetail(String key) {
        if (!groups.containsKey(key)) return;
        if (activeGroupKey == null && gridLayoutManager != null) {
            savedGridPosition = gridLayoutManager.findFirstVisibleItemPosition();
        }
        exitSelection();
        activeGroupKey = key;
        reload();
    }

    private void exitGroupDetail() {
        if (activeGroupKey == null) return;
        activeGroupKey = null;
        exitSelection();
        reload();
        if (savedGridPosition != RecyclerView.NO_POSITION && savedGridPosition < rows.size()) {
            gridLayoutManager.scrollToPosition(savedGridPosition);
        }
    }

    private void toggleGroup(String key) {
        if (expanded.contains(key)) expanded.remove(key);
        else expanded.add(key);
        reload();
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private void enterSelection(String initialId) {
        selecting = true;
        selected.clear();
        if (initialId != null) selected.add(initialId);
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private void exitSelection() {
        selecting = false;
        selected.clear();
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private void toggleSelection(String id) {
        if (!selecting) return;
        if (selected.contains(id)) selected.remove(id);
        else selected.add(id);
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private void toggleSelectAll() {
        if (!selecting) return;
        boolean clear = allSelected();
        List<DownloadTask> scope = selectionScope();
        if (clear) {
            for (DownloadTask task : scope) selected.remove(task.id);
        } else {
            for (DownloadTask task : scope) selected.add(task.id);
        }
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    /** 当前多选作用域：详情页只含本剧集数，网格层含全部。 */
    private List<DownloadTask> selectionScope() {
        if (activeGroupKey == null) return items;
        List<DownloadTask> members = groups.get(activeGroupKey);
        return members == null ? Collections.emptyList() : members;
    }

    /** 长按剧集组行：未进入多选则进入并选中整部剧；已在多选则整组反选。 */
    private void toggleGroupSelection(String key) {
        List<DownloadTask> members = groups.get(key);
        if (members == null || members.isEmpty()) return;
        if (!selecting) {
            enterSelection(null);
            for (DownloadTask task : members) selected.add(task.id);
        } else {
            boolean all = true;
            for (DownloadTask task : members) {
                if (!selected.contains(task.id)) { all = false; break; }
            }
            if (all) for (DownloadTask task : members) selected.remove(task.id);
            else for (DownloadTask task : members) selected.add(task.id);
        }
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private boolean allGroupSelected(String key) {
        List<DownloadTask> members = groups.get(key);
        if (members == null || members.isEmpty()) return false;
        for (DownloadTask task : members) if (!selected.contains(task.id)) return false;
        return true;
    }

    private int selectedCountInGroup(String key) {
        List<DownloadTask> members = groups.get(key);
        if (members == null) return 0;
        int count = 0;
        for (DownloadTask task : members) if (selected.contains(task.id)) count++;
        return count;
    }

    private boolean allSelected() {
        List<DownloadTask> scope = selectionScope();
        if (scope.isEmpty()) return false;
        for (DownloadTask task : scope) if (!selected.contains(task.id)) return false;
        return true;
    }

    private void updateSelectionUi() {
        if (selectionMode == null) return;
        selectionMode.setText(selecting ? R.string.download_select_exit : R.string.download_select);
        selectAll.setVisibility(selecting ? View.VISIBLE : View.GONE);
        deleteSelected.setVisibility(selecting ? View.VISIBLE : View.GONE);
        selectionInfo.setVisibility(selecting ? View.VISIBLE : View.GONE);
        if (!selecting) return;
        selectAll.setText(allSelected() ? R.string.download_select_none : R.string.download_select_all);
        deleteSelected.setText(getString(R.string.download_delete_selected, selected.size()));
        deleteSelected.setEnabled(!selected.isEmpty());
        deleteSelected.setAlpha(selected.isEmpty() ? 0.5f : 1f);
        selectionInfo.setText(getString(R.string.download_selected_count, selected.size()));
    }

    private void confirmDelete(DownloadTask task) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
                .setTitle(R.string.download_delete_title)
                .setMessage(task.vodName)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.download_delete, (dialog, which) -> {
                    if (isFinishing() || isDestroyed()) return;
                    DownloadManager.get().delete(Collections.singletonList(task.id));
                    Notify.show(getString(R.string.download_deleted, task.vodName));
                })
                .show();
    }

    private void confirmDeleteSelected() {
        if (!selecting || selected.isEmpty() || isFinishing() || isDestroyed()) return;
        int count = selected.size();
        List<String> ids = new ArrayList<>(selected);
        new AlertDialog.Builder(this)
                .setTitle(R.string.download_batch_delete_title)
                .setMessage(getString(R.string.download_batch_delete_confirm, count))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.download_delete, (dialog, which) -> {
                    if (isFinishing() || isDestroyed()) return;
                    DownloadManager.get().delete(ids);
                    Notify.show(getString(R.string.download_batch_deleted, count));
                    exitSelection();
                    reload();
                })
                .show();
    }

    private void onRowAction(DownloadTask task) {
        switch (task.state) {
            case DownloadTask.STATE_RUNNING:
                DownloadManager.get().pause(task.id);
                break;
            case DownloadTask.STATE_DONE:
                play(task);
                break;
            case DownloadTask.STATE_ERROR:
                DownloadManager.get().retry(task.id);
                break;
            case DownloadTask.STATE_PENDING:
                break;
            default:
                DownloadManager.get().start(task.id);
                break;
        }
    }

    /**
     * 已完成项：用本 app 的 PUSH 本地 file 分支直接播放。
     *
     * <p>显式传一个非 TMDB 详情模式的 intent，避免用户开着「独立 TMDB 详情」时，
     * 离线本地文件先弹一个需要联网匹配的详情页。</p>
     */
    private void play(DownloadTask task) {
        File target = DownloadStore.resolveTarget(task);
        if (!target.isFile() || target.length() <= 0) {
            Notify.show(R.string.download_play_missing);
            return;
        }
        if (task.hls && DownloadStore.isHls(task.fileName)) {
            if (!repairHlsPlaylist(task, target)) return;
        }
        try {
            List<DownloadTask> series = collectSeries(task);
            String current = target.getAbsolutePath();
            if (series.size() > 1) {
                VideoActivity.startLocalSeries(this, series, task);
            } else {
                VideoActivity.startLocalFile(this, current, displayName(task), task.drmKey);
            }
        } catch (Throwable e) {
            Notify.show(R.string.download_play_failed);
        }
    }

    /** 与 task 同属一部剧且已完成的下载项，按集名排序（用于连播/选集）。 */
    private List<DownloadTask> collectSeries(DownloadTask task) {
        String key = task.seriesGroupKey();
        List<DownloadTask> result = new ArrayList<>();
        for (DownloadTask item : DownloadManager.get().tasks()) {
            if (!item.finished() || !key.equals(item.seriesGroupKey())) continue;
            result.add(item);
        }
        Collections.sort(result, (a, b) -> {
            int byNumber = Integer.compare(a.episodeNumber(), b.episodeNumber());
            return byNumber != 0 ? byNumber : a.episodeLabel().compareTo(b.episodeLabel());
        });
        return result;
    }

    /** 折叠组行状态：不展开也能看到集数、完成数与体积。 */
    private String groupStatus(List<DownloadTask> members) {
        int done = 0;
        int running = 0;
        int error = 0;
        int pending = 0;
        long bytes = 0;
        for (DownloadTask task : members) {
            bytes += task.downloaded;
            switch (task.state) {
                case DownloadTask.STATE_DONE:
                    done++;
                    break;
                case DownloadTask.STATE_RUNNING:
                    running++;
                    break;
                case DownloadTask.STATE_ERROR:
                    error++;
                    break;
                default:
                    pending++;
                    break;
            }
        }
        StringBuilder text = new StringBuilder();
        text.append(members.size()).append(getString(R.string.download_group_episode_unit));
        if (running > 0) text.append(" · ").append(getString(R.string.download_group_running, running));
        if (error > 0) text.append(" · ").append(getString(R.string.download_group_failed, error));
        if (running == 0 && error == 0 && pending == 0) {
            text.append(" · ").append(getString(R.string.download_group_all_done));
        } else {
            text.append(" · ").append(getString(R.string.download_group_done, done, members.size()));
        }
        text.append(" · ").append(sizeText(bytes));
        return text.toString();
    }

    private static String sizeText(long bytes) {
        return String.format(Locale.getDefault(), "%.1f MB", bytes / 1024f / 1024f);
    }

    private static String groupTitle(List<DownloadTask> members) {
        if (members.isEmpty()) return "WebHTV";
        String name = members.get(0).vodName;
        if (TextUtils.isEmpty(name)) return displayName(members.get(0));
        int dash = name.lastIndexOf('-');
        return dash > 0 ? name.substring(0, dash).trim() : name;
    }

    /**
     * 旧版下载器把 HLS 分片写在 {@code <root>/Download/WebHTV/<id>/} 下，却把清单写成裸文件名，
     * 播放器按清单相对路径会到 {@code <root>/Download/WebHTV/<file>} 找分片并 404。
     * 这里在播放前一次性把清单 URI 重写为 {@code DownloadStore.segmentPrefix(task)}，和下载器一致；
     * 新下载器自己也写这种前缀，因此重复播放是幂等的，多个任务之间也不会共用目录。
     */
    private boolean repairHlsPlaylist(DownloadTask task, File target) {
        try {
            String text = DownloadStore.readAllText(target);
            String repaired = rewriteHlsUris(text, DownloadStore.segmentPrefix(task));
            if (repaired.equals(text)) return true;
            File temp = new File(target.getParentFile(), target.getName() + ".play.tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(temp, false)) {
                out.write(repaired.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
            }
            if (temp.renameTo(target)) return true;
            temp.delete();
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(target, false)) {
                out.write(repaired.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
            }
            return true;
        } catch (Throwable e) {
            Notify.show(R.string.download_play_failed);
            return false;
        }
    }

    private static String rewriteHlsUris(String text, String prefix) {
        if (TextUtils.isEmpty(prefix)) return text;
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            String line = raw.trim();
            if (!line.isEmpty() && !line.startsWith("#")
                    && !line.startsWith("file:") && !line.contains("://")
                    && !line.startsWith(prefix)) {
                result.append(prefix).append(line);
            } else {
                result.append(raw);
            }
            if (i < lines.length - 1) result.append('\n');
        }
        String value = result.toString();
        if (!normalized.endsWith("\n") && value.endsWith("\n")) return value.substring(0, value.length() - 1);
        return value;
    }

    private static String displayName(DownloadTask task) {
        if (!TextUtils.isEmpty(task.vodName)) return task.vodName;
        if (!TextUtils.isEmpty(task.fileName)) return task.fileName;
        return "WebHTV";
    }

    private final class Adapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == ROW_CARD) return new CardHolder(parent.getContext());
            if (viewType == ROW_GROUP) return new GroupHolder(parent.getContext());
            return new Holder(parent.getContext());
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Row row = rows.get(position);
            if (row.type == ROW_CARD) ((CardHolder) holder).bind(row.key, groups.get(row.key));
            else if (row.type == ROW_GROUP) ((GroupHolder) holder).bind(row.key, groups.get(row.key));
            else ((Holder) holder).bind(row.task);
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position).type;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }
    }

    /** 外层剧组卡片：大海报 + 底部集数角标 + 标题 + 状态，点击进入该剧的下载集数列表。 */
    private final class CardHolder extends RecyclerView.ViewHolder {

        private final ImageView poster;
        private final TextView badge;
        private final TextView name;
        private final TextView status;
        private final CheckBox check;

        CardHolder(Context context) {
            super(buildCardRoot(context));
            View root = itemView;
            poster = root.findViewWithTag("cardPoster");
            badge = root.findViewWithTag("cardBadge");
            name = root.findViewWithTag("cardName");
            status = root.findViewWithTag("cardStatus");
            check = root.findViewWithTag("cardCheck");
        }

        void bind(String key, List<DownloadTask> members) {
            if (members == null || members.isEmpty()) return;
            name.setText(groupTitle(members));
            status.setText(groupStatus(members));
            badge.setText(getString(R.string.download_group_episodes_badge, members.size()));
            loadPoster(poster, members.get(0).vodPic);

            boolean all = allGroupSelected(key);
            int count = selectedCountInGroup(key);
            check.setVisibility(selecting ? View.VISIBLE : View.GONE);
            check.setChecked(all);
            if (selecting) status.setText(getString(R.string.download_group_selected_expandable, count, members.size(),
                    getString(R.string.download_group_episode_unit)));
            check.setClickable(false);
            check.setFocusable(false);

            itemView.setOnClickListener(view -> {
                if (selecting) toggleGroupSelection(key);
                else enterGroupDetail(key);
            });
            itemView.setOnLongClickListener(view -> {
                toggleGroupSelection(key);
                return true;
            });
        }
    }

    private final class GroupHolder extends RecyclerView.ViewHolder {

        private final ImageView poster;
        private final LinearLayout title;
        private final TextView name;
        private final TextView status;
        private final TextView toggle;
        private final CheckBox check;

        GroupHolder(Context context) {
            super(buildGroupRoot(context));
            View root = itemView;
            poster = root.findViewWithTag("poster");
            title = root.findViewWithTag("groupTitle");
            name = root.findViewWithTag("name");
            status = root.findViewWithTag("status");
            toggle = root.findViewWithTag("toggle");
            check = root.findViewWithTag("check");
        }

        void bind(String key, List<DownloadTask> members) {
            name.setText(groupTitle(members));
            status.setText(groupStatus(members));
            loadPoster(poster, members.get(0).vodPic);

            // 短按整行任意位置只切展开/收起，原功能在任何状态下都不变（多选只靠长按触发）。
            View.OnClickListener toggleClick = view -> toggleGroup(key);
            // 长按整行任意位置进入多选：未多选则选中整部剧，已多选则整组反选。
            // 必须给每个 clickable 子元素都挂上，否则长按剧名/海报/状态/展开时事件被子元素
            // 的 onClick 消费，根本到不了 itemView 的 OnLongClickListener，就会误触发短按。
            View.OnLongClickListener longClick = view -> {
                toggleGroupSelection(key);
                return true;
            };
            itemView.setOnClickListener(toggleClick);
            title.setOnClickListener(toggleClick);
            poster.setOnClickListener(toggleClick);
            status.setOnClickListener(toggleClick);
            toggle.setOnClickListener(toggleClick);
            itemView.setOnLongClickListener(longClick);
            title.setOnLongClickListener(longClick);
            poster.setOnLongClickListener(longClick);
            status.setOnLongClickListener(longClick);
            toggle.setOnLongClickListener(longClick);

            if (selecting) {
                int count = selectedCountInGroup(key);
                boolean all = allGroupSelected(key);
                check.setVisibility(View.VISIBLE);
                check.setChecked(all);
                toggle.setText(getString(R.string.download_group_selected_expandable,
                        count, members.size(),
                        getString(expanded.contains(key)
                                ? R.string.download_group_collapse : R.string.download_group_expand)));
            } else {
                check.setVisibility(View.GONE);
                check.setChecked(false);
                toggle.setText(expanded.contains(key) ? R.string.download_group_collapse : R.string.download_group_expand);
            }
        }
    }

    private final class Holder extends RecyclerView.ViewHolder {

        private final ImageView poster;
        private final LinearLayout textColumn;
        private final TextView name;
        private final TextView status;
        private final TextView action;
        private final TextView delete;
        private final CheckBox check;
        private final ProgressBar progress;

        Holder(Context context) {
            super(buildRoot(context));
            View root = itemView;
            poster = root.findViewWithTag("poster");
            textColumn = root.findViewWithTag("textColumn");
            name = root.findViewWithTag("name");
            status = root.findViewWithTag("status");
            progress = root.findViewWithTag("progress");
            action = root.findViewWithTag("action");
            delete = root.findViewWithTag("delete");
            check = root.findViewWithTag("check");
        }

        void bind(DownloadTask task) {
            name.setText(task.vodName.isEmpty() ? task.fileName : task.vodName);
            status.setText(task.statusText() + "  " + task.sizeText() + (task.error.isEmpty() ? "" : "  " + task.error));
            progress.setVisibility(task.state == DownloadTask.STATE_RUNNING ? View.VISIBLE : View.GONE);
            progress.setMax(100);
            progress.setProgress(task.progress());
            loadPoster(poster, task.vodPic);
            textColumn.setVisibility(View.VISIBLE);

            boolean checked = selected.contains(task.id);
            check.setVisibility(selecting ? View.VISIBLE : View.GONE);
            check.setChecked(checked);
            check.setClickable(false);
            check.setFocusable(false);
            action.setVisibility(selecting ? View.GONE : View.VISIBLE);
            delete.setVisibility(selecting ? View.GONE : View.VISIBLE);
            action.setText(actionLabel(task));
            delete.setText(R.string.download_delete);

            View.OnLongClickListener longClick = view -> {
                if (selecting) toggleSelection(task.id);
                else enterSelection(task.id);
                return true;
            };
            itemView.setOnLongClickListener(longClick);
            action.setOnLongClickListener(longClick);
            delete.setOnLongClickListener(longClick);

            itemView.setOnClickListener(view -> {
                if (selecting) toggleSelection(task.id);
                else onRowAction(task);
            });
            action.setOnClickListener(view -> {
                if (selecting) toggleSelection(task.id);
                else onRowAction(task);
            });
            delete.setOnClickListener(view -> {
                if (selecting) toggleSelection(task.id);
                else confirmDelete(task);
            });
        }

        private String actionLabel(DownloadTask task) {
            switch (task.state) {
                case DownloadTask.STATE_RUNNING:
                    return getString(R.string.download_pause);
                case DownloadTask.STATE_DONE:
                    return getString(R.string.download_play);
                case DownloadTask.STATE_ERROR:
                    return getString(R.string.download_retry);
                case DownloadTask.STATE_PENDING:
                    return getString(R.string.download_queued);
                default:
                    return getString(R.string.download_resume);
            }
        }
    }

    private void loadPoster(ImageView poster, String url) {
        String value = url == null ? "" : url.trim();
        if (value.isEmpty()) {
            poster.setVisibility(View.GONE);
            Glide.with(poster).clear(poster);
            return;
        }
        poster.setVisibility(View.VISIBLE);
        int radius = Math.round(poster.getResources().getDisplayMetrics().density * 8);
        RequestOptions options = new RequestOptions()
                .transform(new CenterCrop(), new RoundedCorners(radius))
                .placeholder(new GradientDrawable())
                .error(new GradientDrawable());
        Glide.with(poster)
                .load(value)
                .apply(options)
                .dontAnimate()
                .into(new com.bumptech.glide.request.target.CustomTarget<android.graphics.drawable.Drawable>() {
                    @Override
                    public void onResourceReady(@NonNull android.graphics.drawable.Drawable resource, @Nullable com.bumptech.glide.request.transition.Transition<? super android.graphics.drawable.Drawable> transition) {
                        poster.setVisibility(View.VISIBLE);
                        poster.setImageDrawable(resource);
                    }

                    @Override
                    public void onLoadCleared(@Nullable android.graphics.drawable.Drawable placeholder) {
                        poster.setImageDrawable(null);
                        poster.setVisibility(View.GONE);
                    }

                    @Override
                    public void onLoadFailed(@Nullable android.graphics.drawable.Drawable errorDrawable) {
                        poster.setVisibility(View.GONE);
                    }
                });
    }

    private static View buildCardRoot(Context context) {
        float density = context.getResources().getDisplayMetrics().density;
        int pad = Math.round(density * 8);
        int radius = Math.round(density * 10);

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF26262C);
        cardBg.setCornerRadius(radius);
        card.setBackground(cardBg);

        FrameLayout posterWrap = new FrameLayout(context);
        ImageView poster = new ImageView(context);
        poster.setTag("cardPoster");
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable posterBg = new GradientDrawable();
        posterBg.setColor(0xFF151519);
        poster.setBackground(posterBg);
        posterWrap.addView(poster, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Math.round(density * 150),
                Gravity.TOP));

        TextView badge = new TextView(context);
        badge.setTag("cardBadge");
        badge.setTextColor(0xFFFFFFFF);
        badge.setTextSize(12);
        badge.setBackgroundColor(0x99000000);
        badge.setPadding(Math.round(density * 6), Math.round(density * 2), Math.round(density * 6), Math.round(density * 2));
        FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
        badgeParams.setMargins(0, 0, Math.round(density * 6), Math.round(density * 6));
        posterWrap.addView(badge, badgeParams);

        CheckBox check = new CheckBox(context);
        check.setTag("cardCheck");
        check.setVisibility(View.GONE);
        check.setClickable(false);
        check.setFocusable(false);
        FrameLayout.LayoutParams checkParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        checkParams.setMargins(Math.round(density * 2), Math.round(density * 2), 0, 0);
        posterWrap.addView(check, checkParams);

        card.addView(posterWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.round(density * 150)));

        TextView name = new TextView(context);
        name.setTag("cardName");
        name.setTextColor(0xFFFFFFFF);
        name.setTextSize(15);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setPadding(0, Math.round(density * 8), 0, 0);
        card.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView status = new TextView(context);
        status.setTag("cardStatus");
        status.setTextColor(0xFFB0B0B8);
        status.setTextSize(12);
        status.setMaxLines(2);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setPadding(0, Math.round(density * 4), 0, 0);
        card.addView(status, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return card;
    }

    private static View buildGroupRoot(Context context) {
        int pad = Math.round(context.getResources().getDisplayMetrics().density * 16);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        ImageView poster = new ImageView(context);
        poster.setTag("poster");
        poster.setVisibility(View.GONE);
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        LinearLayout.LayoutParams posterParams = new LinearLayout.LayoutParams(
                Math.round(context.getResources().getDisplayMetrics().density * 56),
                Math.round(context.getResources().getDisplayMetrics().density * 78));
        posterParams.setMargins(0, 0, Math.round(context.getResources().getDisplayMetrics().density * 12), 0);
        root.addView(poster, posterParams);

        LinearLayout textColumn = new LinearLayout(context);
        textColumn.setOrientation(LinearLayout.VERTICAL);

        LinearLayout title = new LinearLayout(context);
        title.setTag("groupTitle");
        title.setOrientation(LinearLayout.HORIZONTAL);
        title.setGravity(Gravity.CENTER_VERTICAL);

        CheckBox check = new CheckBox(context);
        check.setTag("check");
        check.setVisibility(View.GONE);
        check.setClickable(false);
        check.setFocusable(false);
        title.addView(check);

        TextView name = new TextView(context);
        name.setTag("name");
        name.setTextColor(0xFFFFFFFF);
        name.setTextSize(16);
        title.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        textColumn.addView(title);

        TextView status = new TextView(context);
        status.setTag("status");
        status.setTextColor(0xFFB0B0B8);
        status.setTextSize(12);
        status.setPadding(0, pad / 3, 0, 0);
        textColumn.addView(status);

        TextView toggle = new TextView(context);
        toggle.setTag("toggle");
        toggle.setTextColor(0xFF80CBC4);
        toggle.setTextSize(14);
        toggle.setPadding(0, pad / 2, 0, 0);
        textColumn.addView(toggle);

        root.addView(textColumn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return root;
    }

    private static View buildRoot(Context context) {
        int pad = Math.round(context.getResources().getDisplayMetrics().density * 16);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        ImageView poster = new ImageView(context);
        poster.setTag("poster");
        poster.setVisibility(View.GONE);
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        LinearLayout.LayoutParams posterParams = new LinearLayout.LayoutParams(
                Math.round(context.getResources().getDisplayMetrics().density * 56),
                Math.round(context.getResources().getDisplayMetrics().density * 78));
        posterParams.setMargins(0, 0, Math.round(context.getResources().getDisplayMetrics().density * 12), 0);
        root.addView(poster, posterParams);

        LinearLayout textColumn = new LinearLayout(context);
        textColumn.setTag("textColumn");
        textColumn.setOrientation(LinearLayout.VERTICAL);

        LinearLayout title = new LinearLayout(context);
        title.setOrientation(LinearLayout.HORIZONTAL);
        title.setGravity(Gravity.CENTER_VERTICAL);

        CheckBox check = new CheckBox(context);
        check.setTag("check");
        check.setVisibility(View.GONE);
        check.setClickable(false);
        check.setFocusable(false);
        title.addView(check);

        TextView name = new TextView(context);
        name.setTag("name");
        name.setTextColor(0xFFFFFFFF);
        name.setTextSize(16);
        name.setPadding(pad / 3, 0, 0, 0);
        title.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        textColumn.addView(title);

        TextView status = new TextView(context);
        status.setTag("status");
        status.setTextColor(0xFFB0B0B8);
        status.setTextSize(12);
        status.setPadding(0, pad / 3, 0, 0);
        textColumn.addView(status);
        ProgressBar progress = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        progress.setTag("progress");
        progress.setMax(100);
        textColumn.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        TextView action = button(context, "action");
        TextView delete = button(context, "delete");
        buttons.addView(action);
        buttons.addView(delete);
        textColumn.addView(buttons);
        root.addView(textColumn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return root;
    }

    private static TextView button(Context context, String tag) {
        TextView view = new TextView(context);
        view.setTag(tag);
        view.setTextColor(0xFF80CBC4);
        view.setTextSize(14);
        int pad = Math.round(context.getResources().getDisplayMetrics().density * 12);
        view.setPadding(0, pad, pad * 2, 0);
        return view;
    }

    private static TextView actionButton(Context context, int textRes) {
        return actionButton(context, textRes, -1);
    }

    private static TextView actionButton(Context context, int textRes, int formatArg) {
        TextView view = new TextView(context);
        view.setText(formatArg < 0 ? context.getString(textRes) : context.getString(textRes, formatArg));
        view.setTextColor(0xFF80CBC4);
        view.setTextSize(14);
        int pad = Math.round(context.getResources().getDisplayMetrics().density * 8);
        view.setPadding(0, pad, pad * 2, pad);
        return view;
    }
}