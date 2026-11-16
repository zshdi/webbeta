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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 手机端内置下载列表。
 *
 * <p>刻意用程序化 UI：不新增列表 item 的布局 XML / ViewBinding 生成类，也就不会碰到
 * 两个 flavor 的布局契约测试；本类只在 mobile 源码集里，电视包完全不编译它。</p>
 *
 * <p>交互闭环：长按或「多选」进入选择模式，可全选/取消全选/批量删除；
 * 已完成项点击直接走本地 file 播放，不依赖任何站点解析或外网。</p>
 */
public final class DownloadActivity extends AppCompatActivity implements DownloadManager.Listener {

    private final List<DownloadTask> items = new ArrayList<>();
    private final Set<String> selected = new LinkedHashSet<>();
    private final Adapter adapter = new Adapter();

    private TextView empty;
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

        root.addView(buildSelectionBar());

        empty = new TextView(this);
        empty.setText(R.string.download_empty);
        empty.setTextColor(0xFFB0B0B8);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(16), dp(48), dp(16), dp(48));
        root.addView(empty, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        RecyclerView recycler = new RecyclerView(this);
        recycler.setLayoutManager(new LinearLayoutManager(this));
        recycler.setAdapter(adapter);
        recycler.setHasFixedSize(false);
        root.addView(recycler, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (selecting) exitSelection();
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
        List<DownloadTask> snapshot = DownloadManager.get().tasks();
        items.clear();
        items.addAll(snapshot);
        // 同一部剧的下载项排在一起（按归组 key），组内在按集名排序；视觉上形成「分类」。
        Collections.sort(items, (a, b) -> {
            int byGroup = a.seriesGroupKey().compareTo(b.seriesGroupKey());
            if (byGroup != 0) return byGroup;
            int byEpisode = Integer.compare(a.episodeNumber(), b.episodeNumber());
            if (byEpisode != 0) return byEpisode;
            int byName = a.episodeLabel().compareTo(b.episodeLabel());
            if (byName != 0) return byName;
            return Long.compare(b.createTime, a.createTime);
        });
        Set<String> liveIds = new HashSet<>();
        for (DownloadTask task : items) liveIds.add(task.id);
        selected.retainAll(liveIds);
        if (selecting && items.isEmpty()) selecting = false;

        empty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        updateSelectionUi();
        adapter.notifyDataSetChanged();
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
        selected.clear();
        if (!clear) for (DownloadTask task : items) selected.add(task.id);
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private boolean allSelected() {
        if (items.isEmpty()) return false;
        for (DownloadTask task : items) if (!selected.contains(task.id)) return false;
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
            // 同一部剧的已下载集一起加载：播放器显示选集列表并可「下一集」，集名为真实集号。
            List<DownloadTask> series = collectSeries(task);
            String current = target.getAbsolutePath();
            if (series.size() > 1) {
                VideoActivity.startLocalSeries(this, series, task);
            } else {
                VideoActivity.startLocalFile(this, current, displayName(task));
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
            // 方案乙下 HLS 每集是独立的本地 .m3u8 清单，路径走 LocalSeries Base64 编码，
            // 不再有 '#'/'$' 分隔冲突，可和 MP4 集一样参与剧集聚合与真实集号显示。
            if (!item.finished() || !key.equals(item.seriesGroupKey())) continue;
            result.add(item);
        }
        Collections.sort(result, (a, b) -> {
            int byNumber = Integer.compare(a.episodeNumber(), b.episodeNumber());
            return byNumber != 0 ? byNumber : a.episodeLabel().compareTo(b.episodeLabel());
        });
        return result;
    }

    /**
     * 旧版下载器把 HLS 分片写在 {@code <root>/Download/WebHTV/<id>/} 下，却把清单写成裸文件名，
     * 播放器按清单相对路径会到 {@code <root>/Download/WebHTV/<file>} 找分片并 404。
     * 这里在播放前一次性把清单 URI 重写为 {@code <id>/<name>}；新下载器自己也写这种前缀，
     * 因此重复播放是幂等的，多个任务之间也不会共用目录。
     */
    private boolean repairHlsPlaylist(DownloadTask task, File target) {
        try {
            String text = DownloadStore.readAllText(target);
            String repaired = rewriteHlsUris(text, task.id + "/");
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

    private final class Adapter extends RecyclerView.Adapter<Holder> {

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(parent.getContext());
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            holder.bind(items.get(position));
        }

        @Override
        public int getItemCount() {
            return items.size();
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
            bindPoster(task);
            // 封面加载失败时隐藏，避免留一块空白撑高行。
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

        private void bindPoster(DownloadTask task) {
            String url = task.vodPic == null ? "" : task.vodPic.trim();
            if (url.isEmpty()) {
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
                    .load(url)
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