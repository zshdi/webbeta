package com.fongmi.android.tv.ui.dialog;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.download.DownloadActivity;
import com.fongmi.android.tv.ui.adapter.EpisodeAdapter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 选集下载面板：30 集一组、3 列网格；单集点击直接下载，长按进入多选批量下载。 */
public final class BatchDownloadDialog extends BaseBottomSheetDialog {

    private static final int GROUP_SIZE = 30;
    private static final String STATE_GROUP = "group";
    private static final String STATE_SELECTING = "selecting";
    private static final String STATE_SELECTED = "selected";

    public static final String REQUEST_KEY = "batch_download_episodes";
    public static final String EXTRA_EPISODES = "episodes";

    private final List<Episode> episodes = new ArrayList<>();
    private final Set<Integer> selected = new LinkedHashSet<>();
    private final List<Group> groups = new ArrayList<>();
    private final List<TextView> groupTabs = new ArrayList<>();
    private final List<View> groupIndicators = new ArrayList<>();
    private String title = "";
    private boolean selecting;
    private int groupIndex;
    private int groupStart;
    private int groupEnd;
    private Adapter adapter;
    private TextView downloadList;
    private TextView selectMode;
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
        if (args != null && episodes.isEmpty()) {
            ArrayList<Episode> saved = args.getParcelableArrayList(EXTRA_EPISODES);
            if (saved != null) episodes.addAll(saved);
            title = args.getString("title", "");
        }
        ArrayList<Integer> savedSelected = null;
        if (savedInstanceState != null) {
            groupIndex = savedInstanceState.getInt(STATE_GROUP, 0);
            selecting = savedInstanceState.getBoolean(STATE_SELECTING, false);
            savedSelected = savedInstanceState.getIntegerArrayList(STATE_SELECTED);
        }
        groups.clear();
        groups.addAll(buildGroups(episodes.size()));
        if (groupIndex < 0 || groupIndex >= groups.size()) groupIndex = 0;
        selected.clear();
        if (selecting && savedSelected != null) {
            for (Integer position : savedSelected) {
                if (position != null && position >= 0 && position < episodes.size()) selected.add(position);
            }
        }
        updateRange();
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_GROUP, groupIndex);
        outState.putBoolean(STATE_SELECTING, selecting);
        outState.putIntegerArrayList(STATE_SELECTED, new ArrayList<>(selected));
    }

    @NonNull
    @Override
    protected androidx.viewbinding.ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return new ProgrammaticBinding(buildRoot(inflater.getContext()));
    }

    @Override
    protected void initEvent() {
        if (downloadList != null) downloadList.setOnClickListener(v -> openDownloadList());
        if (selectMode != null) selectMode.setOnClickListener(v -> toggleSelectionMode());
        if (selectAll != null) selectAll.setOnClickListener(v -> toggleSelectAll());
        if (downloadSelected != null) downloadSelected.setOnClickListener(v -> submit(selectedEpisodes()));
        updateTabs();
        updateBar();
    }

    private View buildRoot(Context context) {
        int pad = dp(context, 16);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF1B1B1F);
        root.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.setMinimumHeight(dp(context, 480));
        root.setPadding(pad, pad, pad, pad);
        root.addView(buildHeader(context));
        root.addView(buildGroupStrip(context), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(buildActionBar(context));
        RecyclerView recycler = new RecyclerView(context);
        recycler.setLayoutManager(new GridLayoutManager(context, 3));
        recycler.setItemAnimator(null);
        adapter = new Adapter();
        recycler.setAdapter(adapter);
        root.addView(recycler, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private View buildHeader(Context context) {
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(context, 8));
        TextView heading = new TextView(context);
        heading.setText(R.string.download_action);
        heading.setTextColor(0xFFFFFFFF);
        heading.setTextSize(18);
        heading.setContentDescription(getString(R.string.download_select_episodes, title));
        header.addView(heading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        downloadList = new TextView(context);
        downloadList.setText(R.string.download_list);
        downloadList.setTextColor(0xFFFFFFFF);
        downloadList.setTextSize(15);
        downloadList.setGravity(Gravity.END);
        downloadList.setPadding(dp(context, 12), dp(context, 8), 0, dp(context, 8));
        downloadList.setContentDescription(getString(R.string.download_list));
        header.addView(downloadList, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return header;
    }

    private View buildGroupStrip(Context context) {
        groupTabs.clear();
        groupIndicators.clear();
        HorizontalScrollView scroll = new HorizontalScrollView(context);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout strip = new LinearLayout(context);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setPadding(0, dp(context, 4), 0, dp(context, 6));
        for (int i = 0; i < groups.size(); i++) {
            final int index = i;
            Group group = groups.get(i);
            LinearLayout tab = new LinearLayout(context);
            tab.setOrientation(LinearLayout.VERTICAL);
            tab.setGravity(Gravity.CENTER_HORIZONTAL);
            tab.setMinimumWidth(dp(context, 80));
            tab.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 6));
            TextView label = new TextView(context);
            label.setText(groupLabel(group));
            label.setTextColor(0xFFB0B0B8);
            label.setTextSize(14);
            label.setSingleLine(true);
            label.setGravity(Gravity.CENTER);
            View indicator = new View(context);
            indicator.setBackgroundColor(0x00000000);
            tab.addView(label, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            tab.addView(indicator, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 2)));
            tab.setOnClickListener(v -> selectGroup(index));
            groupTabs.add(label);
            groupIndicators.add(indicator);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMargins(dp(context, 4), 0, dp(context, 4), 0);
            strip.addView(tab, params);
        }
        scroll.addView(strip);
        return scroll;
    }

    private View buildActionBar(Context context) {
        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, dp(context, 2), 0, dp(context, 6));
        selectMode = action(context, getString(R.string.download_select));
        selectAll = action(context, getString(R.string.download_select_all));
        downloadSelected = action(context, getString(R.string.download_download_selected, 0));
        bar.addView(selectMode);
        bar.addView(selectAll);
        View spacer = new View(context);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 0, 1f));
        bar.addView(downloadSelected);
        return bar;
    }

    private void openDownloadList() {
        FragmentActivity activity = getActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        DownloadActivity.start(activity);
        dismissAllowingStateLoss();
    }

    private void selectGroup(int index) {
        if (index < 0 || index >= groups.size() || index == groupIndex) return;
        groupIndex = index;
        updateRange();
        updateTabs();
        if (adapter != null) adapter.notifyDataSetChanged();
        updateBar();
    }

    private void updateTabs() {
        for (int i = 0; i < groupTabs.size(); i++) {
            boolean active = i == groupIndex;
            groupTabs.get(i).setTextColor(active ? 0xFF80CBC4 : 0xFFB0B0B8);
            if (i < groupIndicators.size()) groupIndicators.get(i).setBackgroundColor(active ? 0xFF80CBC4 : 0x00000000);
        }
    }

    private void updateRange() {
        if (groups.isEmpty() || groupIndex < 0 || groupIndex >= groups.size()) {
            groupStart = 0;
            groupEnd = 0;
            return;
        }
        Group group = groups.get(groupIndex);
        groupStart = Math.max(0, Math.min(group.start, episodes.size()));
        groupEnd = Math.max(groupStart, Math.min(group.end, episodes.size()));
    }

    private static List<Group> buildGroups(int size) {
        List<Group> result = new ArrayList<>();
        for (int start = 0; start < size; start += GROUP_SIZE) {
            result.add(new Group(start, Math.min(start + GROUP_SIZE, size)));
        }
        return result;
    }

    private String groupLabel(Group group) {
        return getString(R.string.download_group_range, group.start + 1, group.end);
    }

    private void toggleSelectionMode() {
        selecting = !selecting;
        if (!selecting) selected.clear();
        if (adapter != null) adapter.notifyDataSetChanged();
        updateBar();
    }

    private void enterSelection(int absolute) {
        if (absolute < 0 || absolute >= episodes.size()) return;
        selecting = true;
        selected.add(absolute);
        if (adapter != null) adapter.notifyDataSetChanged();
        updateBar();
    }

    private void toggleSelectAll() {
        if (!selecting) return;
        if (selected.size() == episodes.size()) selected.clear();
        else for (int i = 0; i < episodes.size(); i++) selected.add(i);
        if (adapter != null) adapter.notifyDataSetChanged();
        updateBar();
    }

    private void toggle(int absolute) {
        if (absolute < 0 || absolute >= episodes.size()) return;
        if (selected.contains(absolute)) selected.remove(absolute);
        else selected.add(absolute);
        if (adapter != null) adapter.notifyDataSetChanged();
        updateBar();
    }

    private void updateBar() {
        if (selectMode == null || selectAll == null || downloadSelected == null) return;
        int visibility = selecting ? View.VISIBLE : View.GONE;
        selectAll.setVisibility(visibility);
        downloadSelected.setVisibility(visibility);
        selectMode.setText(selecting ? R.string.download_select_exit : R.string.download_select);
        selectMode.setEnabled(!episodes.isEmpty());
        selectMode.setAlpha(episodes.isEmpty() ? 0.5f : 1f);
        selectAll.setText(!episodes.isEmpty() && selected.size() == episodes.size()
                ? R.string.download_select_none : R.string.download_select_all);
        downloadSelected.setText(getString(R.string.download_download_selected, selected.size()));
        downloadSelected.setEnabled(!selected.isEmpty());
        downloadSelected.setAlpha(selected.isEmpty() ? 0.5f : 1f);
    }

    private List<Episode> selectedEpisodes() {
        List<Episode> result = new ArrayList<>();
        for (int i : selected) {
            if (i >= 0 && i < episodes.size()) {
                Episode item = episodes.get(i);
                if (item != null) result.add(item);
            }
        }
        return result;
    }

    private void submit(List<Episode> items) {
        if (items == null || items.isEmpty()) return;
        Bundle bundle = new Bundle();
        bundle.putParcelableArrayList(EXTRA_EPISODES, new ArrayList<>(items));
        getParentFragmentManager().setFragmentResult(REQUEST_KEY, bundle);
        dismissAllowingStateLoss();
    }

    private static int dp(Context context, int value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    private static TextView action(Context context, String text) {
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
            return Math.max(0, groupEnd - groupStart);
        }
    }

    private final class Holder extends RecyclerView.ViewHolder {
        private final TextView label;

        Holder(Context context) {
            super(buildCell(context));
            label = (TextView) itemView;
        }

        void bind(int offset) {
            final int absolute = groupStart + offset;
            final Episode item = absolute >= 0 && absolute < episodes.size() ? episodes.get(absolute) : null;
            String text = EpisodeAdapter.getTitle(item);
            boolean checked = selecting && selected.contains(absolute);
            label.setText(checked ? "✓ " + text : text);
            label.setTextColor(checked ? 0xFF80CBC4 : 0xFFE0E0E0);
            itemView.setBackground(cellDrawable(itemView.getContext(), checked));
            itemView.setOnClickListener(v -> {
                if (item == null) return;
                if (selecting) toggle(absolute);
                else submit(Collections.singletonList(item));
            });
            itemView.setOnLongClickListener(v -> {
                if (item == null) return true;
                if (selecting) toggle(absolute);
                else enterSelection(absolute);
                return true;
            });
        }
    }

    private static TextView buildCell(Context context) {
        TextView view = new TextView(context);
        view.setGravity(Gravity.CENTER);
        view.setTextSize(14);
        view.setTextColor(0xFFE0E0E0);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        int pad = dp(context, 8);
        view.setPadding(pad, pad, pad, pad);
        RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 44));
        int margin = dp(context, 4);
        params.setMargins(margin, margin, margin, margin);
        view.setLayoutParams(params);
        return view;
    }

    private static GradientDrawable cellDrawable(Context context, boolean selected) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setCornerRadius(dp(context, 8));
        drawable.setColor(selected ? 0x223A6F66 : 0x00000000);
        drawable.setStroke(dp(context, 1), selected ? 0xFF80CBC4 : 0xFF4A4A52);
        return drawable;
    }

    private static final class Group {
        final int start;
        final int end;

        Group(int start, int end) {
            this.start = start;
            this.end = end;
        }
    }
}
