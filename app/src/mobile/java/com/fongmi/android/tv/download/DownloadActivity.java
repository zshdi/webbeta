package com.fongmi.android.tv.download;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.Notify;

import java.util.ArrayList;
import java.util.List;

/**
 * 手机端内置下载列表。
 *
 * <p>刻意用程序化 UI：不新增布局 XML / ViewBinding 生成类，也就不会碰到
 * 两个 flavor 的布局契约测试；本类只在 mobile 源码集里，电视包完全不编译它。</p>
 */
public final class DownloadActivity extends AppCompatActivity implements DownloadManager.Listener {

    private final List<DownloadTask> items = new ArrayList<>();
    private final Adapter adapter = new Adapter();
    private TextView empty;

    public static void start(Context context) {
        context.startActivity(new Intent(context, DownloadActivity.class));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.download_title);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF1B1B1F);

        TextView hint = new TextView(this);
        hint.setText(getString(R.string.download_dir_hint, DownloadStore.publicHint()));
        hint.setTextColor(0xFFB0B0B8);
        hint.setPadding(dp(16), dp(10), dp(16), dp(6));
        root.addView(hint);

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

        DownloadManager.get().addListener(this);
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

    private void reload() {
        if (isFinishing() || isDestroyed()) return;
        items.clear();
        items.addAll(DownloadManager.get().tasks());
        empty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private void confirmDelete(DownloadTask task) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.download_delete_title)
                .setMessage(task.vodName)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.download_delete, (dialog, which) -> {
                    DownloadManager.get().delete(task.id);
                    Notify.show(getString(R.string.download_deleted, task.vodName));
                })
                .show();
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

        private final TextView name;
        private final TextView status;
        private final TextView action;
        private final TextView delete;
        private final ProgressBar progress;

        Holder(Context context) {
            super(buildRoot(context));
            View root = itemView;
            name = root.findViewWithTag("name");
            status = root.findViewWithTag("status");
            progress = root.findViewWithTag("progress");
            action = root.findViewWithTag("action");
            delete = root.findViewWithTag("delete");
        }

        void bind(DownloadTask task) {
            name.setText(task.vodName.isEmpty() ? task.fileName : task.vodName);
            status.setText(task.statusText() + "  " + task.sizeText() + (task.error.isEmpty() ? "" : "  " + task.error));
            progress.setVisibility(task.state == DownloadTask.STATE_RUNNING ? View.VISIBLE : View.GONE);
            progress.setMax(100);
            progress.setProgress(task.progress());
            action.setText(actionLabel(task));
            delete.setText(R.string.download_delete);
            action.setOnClickListener(view -> {
                switch (task.state) {
                    case DownloadTask.STATE_RUNNING:
                        DownloadManager.get().pause(task.id);
                        break;
                    case DownloadTask.STATE_DONE:
                        Notify.show(getString(R.string.download_saved, DownloadStore.target(task).getAbsolutePath()));
                        break;
                    case DownloadTask.STATE_ERROR:
                        DownloadManager.get().retry(task.id);
                        break;
                    default:
                        DownloadManager.get().start(task.id);
                        break;
                }
            });
            delete.setOnClickListener(view -> confirmDelete(task));
        }

        private String actionLabel(DownloadTask task) {
            switch (task.state) {
                case DownloadTask.STATE_RUNNING:
                    return getString(R.string.download_pause);
                case DownloadTask.STATE_DONE:
                    return getString(R.string.download_open_dir);
                case DownloadTask.STATE_ERROR:
                    return getString(R.string.download_retry);
                default:
                    return getString(R.string.download_resume);
            }
        }
    }

    private static View buildRoot(Context context) {
        int pad = Math.round(context.getResources().getDisplayMetrics().density * 16);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView name = new TextView(context);
        name.setTag("name");
        name.setTextColor(0xFFFFFFFF);
        name.setTextSize(16);
        root.addView(name);

        TextView status = new TextView(context);
        status.setTag("status");
        status.setTextColor(0xFFB0B0B8);
        status.setTextSize(12);
        status.setPadding(0, pad / 3, 0, 0);
        root.addView(status);

        ProgressBar progress = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        progress.setTag("progress");
        progress.setMax(100);
        root.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        TextView action = button(context, "action");
        TextView delete = button(context, "delete");
        buttons.addView(action);
        buttons.addView(delete);
        root.addView(buttons);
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
}