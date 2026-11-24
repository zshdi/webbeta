package com.fongmi.android.tv.ui.activity;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.setting.LocalSpiderSetting;
import com.fongmi.android.tv.setting.LocalSpiderSetting.Entry;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.PermissionUtil;
import com.google.android.material.materialswitch.MaterialSwitch;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** 本地 py/js 脚本浏览器：支持子目录导航、常驻状态展示与快捷管理。 */
public class LocalSpiderActivity extends AppCompatActivity {

    private TextView dirText;
    private Button back;
    private MaterialSwitch includeSubdir;
    private MaterialSwitch persistentSwitch;
    private TextView currentText;
    private Button cancelCurrent;
    private TextView persistentTitle;
    private ListView persistentList;
    private final List<Entry> persistentEntries = new ArrayList<>();
    private ArrayAdapter<String> persistentAdapter;
    private ListView fileList;
    private ArrayAdapter<String> fileAdapter;
    private final List<File> entries = new ArrayList<>();
    private File rootDir;
    private File currentDir;
    private ActivityResultLauncher<Intent> directoryLauncher;

    public static void start(android.content.Context context) {
        context.startActivity(new Intent(context, LocalSpiderActivity.class));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.local_spider_title);
        directoryLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
            List<String> paths = FileChooser.getPathsFromIntent(result.getData());
            if (!paths.isEmpty()) {
                LocalSpiderSetting.setDirectory(paths.get(0));
                rootDir = currentDir = new File(paths.get(0));
                refresh();
            }
        });
        setContentView(createView());
        requestStorageThenRefresh();
    }

    private View createView() {
        int pad = dp(12);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF121212);
        root.setPadding(pad, pad, pad, pad);

        LinearLayout header = card();
        dirText = new TextView(this);
        dirText.setTextColor(0xFFBBBBBB);
        dirText.setTextSize(13);
        dirText.setMaxLines(1);
        dirText.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        header.addView(dirText);
        addSpace(header, 8);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        back = button(getString(R.string.local_spider_parent), 0xFF2A2A2A, v -> navigateUp());
        actions.addView(back, rowParams(1));
        actions.addView(button(getString(R.string.local_spider_choose_dir), 0xFF2A2A2A, v -> FileChooser.from(directoryLauncher).showDirectory()), rowParams(1));
        actions.addView(button(getString(R.string.local_spider_load_all), 0xFF355C7D, v -> loadAll()), rowParams(1));
        header.addView(actions, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));
        addSpace(header, 4);

        includeSubdir = new MaterialSwitch(this);
        includeSubdir.setText(R.string.local_spider_include_subdir);
        includeSubdir.setTextColor(0xFFFFFFFF);
        includeSubdir.setTextSize(13);
        includeSubdir.setChecked(true);
        includeSubdir.setOnCheckedChangeListener((button, checked) -> refresh());
        header.addView(includeSubdir, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        persistentSwitch = new MaterialSwitch(this);
        persistentSwitch.setText(R.string.local_spider_persistent);
        persistentSwitch.setTextColor(0xFFFFFFFF);
        persistentSwitch.setTextSize(13);
        persistentSwitch.setChecked(LocalSpiderSetting.isPersistentEnabled());
        persistentSwitch.setOnCheckedChangeListener((button, checked) -> LocalSpiderSetting.setPersistentEnabled(checked));
        header.addView(persistentSwitch, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addSpace(root, 10);

        LinearLayout currentCard = card();
        currentText = new TextView(this);
        currentText.setTextColor(0xFFFFFFFF);
        currentText.setTextSize(14);
        currentCard.addView(currentText);
        cancelCurrent = button(getString(R.string.local_spider_cancel_current), 0xFF8A3B3B, v -> cancelCurrentPersistent());
        cancelCurrent.setVisibility(View.GONE);
        currentCard.addView(cancelCurrent, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        root.addView(currentCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addSpace(root, 10);

        LinearLayout manageCard = card();
        persistentTitle = new TextView(this);
        persistentTitle.setTextColor(0xFFFFFFFF);
        persistentTitle.setTextSize(14);
        manageCard.addView(persistentTitle);
        addSpace(manageCard, 6);
        LinearLayout manageActions = new LinearLayout(this);
        manageActions.setOrientation(LinearLayout.HORIZONTAL);
        manageActions.addView(button(getString(R.string.local_spider_select_all), 0xFF2A2A2A, v -> toggleSelectAll()), rowParams(1));
        manageActions.addView(button(getString(R.string.local_spider_cancel_selected), 0xFF8A3B3B, v -> cancelSelected()), rowParams(1));
        manageCard.addView(manageActions, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        persistentList = new ListView(this);
        persistentList.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        persistentAdapter = new ArrayAdapter<String>(this, R.layout.item_local_spider_persistent, android.R.id.text1, new ArrayList<>());
        persistentList.setAdapter(persistentAdapter);
        manageCard.addView(persistentList, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150)));
        root.addView(manageCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addSpace(root, 10);

        TextView tip = new TextView(this);
        tip.setText(R.string.local_spider_tip);
        tip.setTextColor(0xFF999999);
        tip.setTextSize(12);
        root.addView(tip);
        addSpace(root, 4);

        fileList = new ListView(this);
        fileAdapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
        fileList.setAdapter(fileAdapter);
        fileList.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= entries.size()) return;
            File file = entries.get(position);
            if (file.isDirectory()) {
                currentDir = file;
                refresh();
            } else {
                load(file, persistentSwitch.isChecked());
            }
        });
        fileList.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= entries.size()) return false;
            File file = entries.get(position);
            if (file.isDirectory()) return false;
            showScriptMenu(file);
            return true;
        });
        root.addView(fileList, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(0xFF1C1C1C);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xFF1C1C1C);
        background.setCornerRadius(dp(10));
        card.setBackground(background);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        return card;
    }

    private Button button(String text, int color, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextColor(0xFFFFFFFF);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setMinHeight(dp(36));
        button.setPadding(dp(6), 0, dp(6), 0);
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(8));
        button.setBackground(background);
        button.setOnClickListener(listener);
        return button;
    }

    private LinearLayout.LayoutParams rowParams(float weight) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
    }

    private void addSpace(LinearLayout parent, int dp) {
        View space = new View(this);
        space.setLayoutParams(new LinearLayout.LayoutParams(1, this.dp(dp)));
        parent.addView(space);
    }

    private void requestStorageThenRefresh() {
        PermissionUtil.requestFile(this, granted -> runOnUiThread(this::refresh));
    }

    private void refresh() {
        String directory = LocalSpiderSetting.getDirectory();
        if (TextUtils.isEmpty(directory)) {
            dirText.setText(R.string.local_spider_no_dir);
            rootDir = currentDir = null;
            entries.clear();
            fileAdapter.clear();
            fileAdapter.notifyDataSetChanged();
            refreshPersistent();
            updateCurrentCard();
            return;
        }
        if (rootDir == null || currentDir == null || !isWithinRoot()) rootDir = currentDir = new File(directory);
        dirText.setText(getString(R.string.local_spider_current_dir, currentDir.getAbsolutePath()));
        back.setVisibility(canonical(currentDir).equals(canonical(rootDir)) ? View.GONE : View.VISIBLE);

        entries.clear();
        File[] files = currentDir.listFiles();
        if (files != null) {
            Arrays.sort(files, comparingEntries());
            for (File file : files) if (file.isDirectory() || LocalSpiderSetting.isScriptFile(file)) entries.add(file);
        }
        List<String> names = new ArrayList<>();
        for (File file : entries) names.add(entryName(file));
        fileAdapter.clear();
        fileAdapter.addAll(names);
        fileAdapter.notifyDataSetChanged();
        refreshPersistent();
        updateCurrentCard();
    }

    private Comparator<File> comparingEntries() {
        return Comparator.comparing(File::isDirectory).reversed().thenComparing(File::getName, String.CASE_INSENSITIVE_ORDER);
    }

    private void navigateUp() {
        if (rootDir == null || currentDir == null) return;
        if (canonical(currentDir).equals(canonical(rootDir))) return;
        File parent = currentDir.getParentFile();
        currentDir = parent == null || !isWithinRoot(parent) ? rootDir : parent;
        refresh();
    }

    private boolean isWithinRoot() {
        return isWithinRoot(currentDir);
    }

    private boolean isWithinRoot(File file) {
        if (rootDir == null || file == null) return false;
        String root = canonical(rootDir);
        String path = canonical(file);
        return path.equals(root) || path.startsWith(root + File.separator);
    }

    private String entryName(File file) {
        if (file.isDirectory()) {
            int count = countPersistent(file);
            String name = "📁 " + file.getName() + "/";
            if (count > 0) name += " · " + count + " " + getString(R.string.local_spider_resident);
            return name;
        }
        String path = file.getAbsolutePath();
        String name = file.getName();
        if (LocalSpiderSetting.contains(path)) name += " · " + getString(R.string.local_spider_resident);
        if (path.equals(LocalSpiderSetting.pathOf(VodConfig.get().getHome()))) name += " · " + getString(R.string.local_spider_current);
        return name;
    }

    private int countPersistent(File dir) {
        int count = 0;
        String base = canonical(dir) + File.separator;
        for (Entry entry : LocalSpiderSetting.entries()) {
            String path = canonical(new File(entry.getPath()));
            if (path.startsWith(base)) count++;
        }
        return count;
    }

    private List<File> collectScripts(File dir, boolean recursive) {
        List<File> result = new ArrayList<>();
        if (dir == null) return result;
        File[] files = dir.listFiles();
        if (files == null) return result;
        Arrays.sort(files, comparingEntries());
        for (File file : files) {
            if (LocalSpiderSetting.isScriptFile(file)) result.add(file);
            else if (recursive && file.isDirectory()) result.addAll(collectScripts(file, true));
        }
        return result;
    }

    private void loadAll() {
        List<File> scripts = collectScripts(currentDir, includeSubdir.isChecked());
        if (scripts.isEmpty()) {
            Toast.makeText(this, R.string.local_spider_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        List<Site> sites = new ArrayList<>();
        for (File file : scripts) {
            if (com.github.catvod.utils.Path.read(file).isEmpty()) continue;
            Site site = LocalSpiderSetting.buildSite(file.getAbsolutePath());
            if (site.isEmpty()) continue;
            sites.add(site);
            if (persistentSwitch.isChecked()) LocalSpiderSetting.add(file.getAbsolutePath());
            else LocalSpiderSetting.remove(file.getAbsolutePath());
        }
        if (sites.isEmpty()) {
            Toast.makeText(this, R.string.local_spider_unreadable, Toast.LENGTH_SHORT).show();
            return;
        }
        VodConfig.get().addLocalSites(sites);
        Toast.makeText(this, getString(R.string.local_spider_loaded_all, sites.size()), Toast.LENGTH_SHORT).show();
        finish();
    }

    private void load(File file, boolean persistent) {
        if (com.github.catvod.utils.Path.read(file).isEmpty()) {
            Toast.makeText(this, R.string.local_spider_unreadable, Toast.LENGTH_SHORT).show();
            return;
        }
        Site site = LocalSpiderSetting.buildSite(file.getAbsolutePath());
        if (site.isEmpty()) {
            Toast.makeText(this, R.string.local_spider_unreadable, Toast.LENGTH_SHORT).show();
            return;
        }
        if (persistent) {
            LocalSpiderSetting.add(file.getAbsolutePath());
            VodConfig.get().setHomeLocal(site);
        } else {
            LocalSpiderSetting.remove(file.getAbsolutePath());
            VodConfig.get().setHomeEphemeral(site);
        }
        Toast.makeText(this, getString(R.string.local_spider_loaded, file.getName()), Toast.LENGTH_SHORT).show();
        finish();
    }

    private void refreshPersistent() {
        persistentEntries.clear();
        persistentEntries.addAll(LocalSpiderSetting.entries());
        List<String> labels = new ArrayList<>();
        for (Entry entry : persistentEntries) labels.add(entry.getName() + " — " + entry.getPath());
        persistentAdapter.clear();
        persistentAdapter.addAll(labels);
        persistentAdapter.notifyDataSetChanged();
        persistentTitle.setText(getString(R.string.local_spider_persistent_manager, persistentEntries.size()));
    }

    private void toggleSelectAll() {
        if (persistentEntries.isEmpty()) return;
        boolean allChecked = true;
        for (int i = 0; i < persistentEntries.size(); i++) if (!persistentList.isItemChecked(i)) allChecked = false;
        for (int i = 0; i < persistentEntries.size(); i++) persistentList.setItemChecked(i, !allChecked);
    }

    private void cancelSelected() {
        int count = 0;
        for (int i = 0; i < persistentEntries.size(); i++) {
            if (!persistentList.isItemChecked(i)) continue;
            cancelPersistent(persistentEntries.get(i).getPath());
            count++;
        }
        if (count == 0) {
            Toast.makeText(this, R.string.local_spider_no_selection, Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, getString(R.string.local_spider_batch_cancelled, count), Toast.LENGTH_SHORT).show();
        refresh();
    }

    private void showScriptMenu(File file) {
        String path = file.getAbsolutePath();
        boolean persistent = LocalSpiderSetting.contains(path);
        CharSequence[] items = {
                getString(R.string.local_spider_action_load_home),
                getString(persistent ? R.string.local_spider_action_remove : R.string.local_spider_action_add),
                getString(R.string.local_spider_rename),
                getString(R.string.local_spider_delete)
        };
        new AlertDialog.Builder(this).setTitle(file.getName()).setItems(items, (dialog, which) -> {
            if (which == 0) load(file, persistent);
            else if (which == 1) togglePersistent(file);
            else if (which == 2) renameScript(file);
            else deleteScript(file);
        }).show();
    }

    private void togglePersistent(File file) {
        String path = file.getAbsolutePath();
        boolean added = !LocalSpiderSetting.contains(path);
        if (added) LocalSpiderSetting.add(path);
        else cancelPersistent(path);
        Toast.makeText(this, added ? R.string.local_spider_added : R.string.local_spider_removed, Toast.LENGTH_SHORT).show();
        refresh();
    }

    private void renameScript(File file) {
        String oldPath = file.getAbsolutePath();
        String oldName = file.getName();
        int dot = oldName.lastIndexOf('.');
        String ext = dot > 0 ? oldName.substring(dot) : "";
        EditText input = new EditText(this);
        input.setText(oldName);
        input.setSelection(oldName.length());
        new AlertDialog.Builder(this).setTitle(R.string.local_spider_rename).setView(input)
                .setPositiveButton(R.string.local_spider_rename, (dialog, which) -> {
                    String name = input.getText().toString().trim();
                    if (TextUtils.isEmpty(name)) {
                        Toast.makeText(this, R.string.local_spider_name_required, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (name.contains("/") || name.contains("\\") || name.equals(".") || name.equals("..")) {
                        Toast.makeText(this, R.string.local_spider_name_invalid, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!TextUtils.isEmpty(ext) && !name.endsWith(ext)) name += ext;
                    File target = new File(file.getParentFile(), name);
                    if (target.exists()) {
                        Toast.makeText(this, R.string.local_spider_name_exists, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!file.renameTo(target)) {
                        Toast.makeText(this, R.string.local_spider_rename_failed, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    LocalSpiderSetting.rename(oldPath, target.getAbsolutePath());
                    Site site = LocalSpiderSetting.buildSite(target.getAbsolutePath());
                    if (!site.isEmpty()) VodConfig.get().replaceLocalSite(oldPath, site);
                    Toast.makeText(this, R.string.local_spider_renamed, Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void deleteScript(File file) {
        String path = file.getAbsolutePath();
        new AlertDialog.Builder(this).setTitle(R.string.local_spider_delete)
                .setMessage(getString(R.string.local_spider_delete_confirm, file.getName()))
                .setPositiveButton(R.string.local_spider_delete, (dialog, which) -> {
                    if (!file.delete()) {
                        Toast.makeText(this, R.string.local_spider_delete_failed, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    LocalSpiderSetting.remove(path);
                    VodConfig.get().removeLocalSite(path);
                    Toast.makeText(this, R.string.local_spider_deleted, Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void updateCurrentCard() {
        Site home = VodConfig.get().getHome();
        String path = LocalSpiderSetting.pathOf(home);
        if (TextUtils.isEmpty(path)) {
            currentText.setText(R.string.local_spider_current_not_local);
            cancelCurrent.setVisibility(View.GONE);
            return;
        }
        boolean persistent = LocalSpiderSetting.contains(path);
        String status = getString(persistent ? R.string.local_spider_resident : R.string.local_spider_temp);
        currentText.setText(getString(R.string.local_spider_current_source, new File(path).getName(), status));
        cancelCurrent.setVisibility(persistent ? View.VISIBLE : View.GONE);
    }

    private void cancelCurrentPersistent() {
        String path = LocalSpiderSetting.pathOf(VodConfig.get().getHome());
        if (TextUtils.isEmpty(path)) return;
        cancelPersistent(path);
        Toast.makeText(this, R.string.local_spider_current_cancelled, Toast.LENGTH_SHORT).show();
        refresh();
    }

    private void cancelPersistent(String path) {
        LocalSpiderSetting.remove(path);
        VodConfig.get().removeLocalSite(path);
    }

    private String canonical(File file) {
        try {
            return file.getCanonicalPath();
        } catch (Exception e) {
            return file.getAbsolutePath();
        }
    }

    private int dp(int value) {
        return (int) (getResources().getDisplayMetrics().density * value);
    }
}