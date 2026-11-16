package com.fongmi.android.tv.ui.dialog;

import android.os.Bundle;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.ui.adapter.EpisodeAdapter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 选集下载面板：每集可单独下载，也可勾选后批量下载。 */
public final class BatchDownloadDialog extends BaseBottomSheetDialog {

    public static final String REQUEST_KEY = "batch_download_episodes";
    public static final String EXTRA_EPISODES = "episodes";

    private final List<Episode> episodes = new ArrayList<>();
    private final Set<Integer> selected = new LinkedHashSet<>();
    private String title = "";
    private Adapter adapter;
    private TextView selectAll;
    private TextView downloadSelected;

    public static BatchDownloadDialog create() {
        return new BatchDownloadDialog();
    }

    public BatchDownloadDialog episodes(List<Episode> items) {
        episodes.clear();
        if (items != null) episodes.addAll(items);
        return this;
    }

    public BatchDownloadDialog title(String value) {
        title = value == null ? "" : value;
        return this;
    }

    public void show(FragmentActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || activity.getSupportFragmentManager().isStateSaved()) return;
        Bundle args = new Bundle();
        args.putParcelableArrayList(EXTRA_EPISODES, new ArrayList<>(episodes));
        args.putString("title", title);
        setArguments(args);
        show(activity.getSupportFragmentManager(), "BatchDownloadDialog");
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Bundle args = getArguments();
        if (args == null || !episodes.isEmpty()) return;
        ArrayList<Episode> saved = args.getParcelableArrayList(EXTRA_EPISODES);
        if (saved != null) episodes.addAll(saved);
        title = args.getString("title", "");
    }

    @NonNull
    @Override
    protected androidx.viewbinding.ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return new ProgrammaticBinding(buildRoot(inflater.getContext()));
    }

    @Override
    protected void initEvent() {
        selectAll.setOnClickListener(v -> toggleSelectAll());
        downloadSelected.setOnClickListener(v -> submit(selectedEpisodes()));
        updateBar();
    }

    private View buildRoot(android.content.Context context) {
        int pad = dp(context, 16);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView heading = new TextView(context);
        heading.setText(getString(R.string.download_select_episodes, title));
        heading.setTextColor(0xFFFFFFFF);
        heading.setTextSize(16);
        root.addView(heading);

        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        selectAll = action(context, getString(R.string.download_select_all));
        downloadSelected = action(context, getString(R.string.download_download_selected, 0));
        bar.addView(selectAll);
        bar.addView(downloadSelected);
        root.addView(bar);

        RecyclerView recycler = new RecyclerView(context);
        recycler.setLayoutManager(new GridLayoutManager(context, 2));
        adapter = new Adapter();
        recycler.setAdapter(adapter);
        root.addView(recycler, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 360)));
        return root;
    }

    private void toggleSelectAll() {
        if (selected.size() == episodes.size()) selected.clear();
        else for (int i = 0; i < episodes.size(); i++) selected.add(i);
        adapter.notifyDataSetChanged();
        updateBar();
    }

    private void toggle(int position) {
        if (position < 0 || position >= episodes.size()) return;
        if (selected.contains(position)) selected.remove(position);
        else selected.add(position);
        adapter.notifyDataSetChanged();
        updateBar();
    }

    private void updateBar() {
        selectAll.setText(!episodes.isEmpty() && selected.size() == episodes.size()
                ? R.string.download_select_none : R.string.download_select_all);
        downloadSelected.setText(getString(R.string.download_download_selected, selected.size()));
        downloadSelected.setEnabled(!selected.isEmpty());
        downloadSelected.setAlpha(selected.isEmpty() ? 0.5f : 1f);
    }

    private List<Episode> selectedEpisodes() {
        List<Episode> result = new ArrayList<>();
        for (int i : selected) if (i >= 0 && i < episodes.size()) result.add(episodes.get(i));
        return result;
    }

    private void submit(List<Episode> items) {
        if (items.isEmpty()) return;
        Bundle bundle = new Bundle();
        bundle.putParcelableArrayList(EXTRA_EPISODES, new ArrayList<>(items));
        getParentFragmentManager().setFragmentResult(REQUEST_KEY, bundle);
        dismiss();
    }

    private static int dp(android.content.Context context, int value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    private static TextView action(android.content.Context context, String text) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextColor(0xFF80CBC4);
        view.setTextSize(14);
        int pad = dp(context, 8);
        view.setPadding(0, pad, pad * 2, pad);
        return view;
    }

    private static final class ProgrammaticBinding implements androidx.viewbinding.ViewBinding {
        private final View root;

        ProgrammaticBinding(View root) {
            this.root = root;
        }

        @NonNull
        @Override
        public View getRoot() {
            return root;
        }
    }

    private final class Adapter extends RecyclerView.Adapter<Holder> {
        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(parent.getContext());
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            holder.bind(position);
        }

        @Override
        public int getItemCount() {
            return episodes.size();
        }
    }

    private final class Holder extends RecyclerView.ViewHolder {
        private final CheckBox check;
        private final TextView name;
        private final TextView single;

        Holder(android.content.Context context) {
            super(buildRow(context));
            check = itemView.findViewWithTag("check");
            name = itemView.findViewWithTag("name");
            single = itemView.findViewWithTag("single");
        }

        void bind(int position) {
            Episode item = episodes.get(position);
            check.setChecked(selected.contains(position));
            check.setClickable(false);
            check.setFocusable(false);
            name.setText(EpisodeAdapter.getTitle(item));
            single.setText(R.string.download_action);
            itemView.setOnClickListener(v -> toggle(position));
            single.setOnClickListener(v -> submit(Collections.singletonList(item)));
        }
    }

    private static View buildRow(android.content.Context context) {
        int pad = dp(context, 10);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(pad / 2, pad, pad / 2, pad);
        CheckBox check = new CheckBox(context);
        check.setTag("check");
        row.addView(check);
        TextView name = new TextView(context);
        name.setTag("name");
        name.setTextColor(0xFFFFFFFF);
        name.setTextSize(13);
        name.setSingleLine(true);
        name.setPadding(pad / 2, 0, pad / 2, 0);
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView single = new TextView(context);
        single.setTag("single");
        single.setTextColor(0xFF80CBC4);
        single.setTextSize(12);
        single.setPadding(pad / 2, pad / 2, 0, pad / 2);
        row.addView(single);
        return row;
    }
}