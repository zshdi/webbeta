package com.fongmi.android.tv.ui.activity;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 本地 py/js 脚本库：网格展示，目录/批量/常驻管理收进右上角设置。 */
public class LocalSpiderActivity extends AppCompatActivity {

    private static final int FILTER_ALL = 0;
    private static final int FILTER_PY = 1;
    private static final int FILTER_JS = 2;
    private static final int FILTER_DIR = 3;

    private final List<File> allEntries = new ArrayList<>();
    private final List<File> visibleEntries = new ArrayList<>();
    private final List<Entry> persistentEntries = new ArrayList<>();
    private GridAdapter gridAdapter;
    private Toolbar toolbar;
    private LinearLayout filterBar;
    private LinearLayout parentBar;
    private TextView parentDirText;
    private boolean includeSubdir = false;
    private int filter = FILTER_ALL;
    private File rootDir;
    private File currentDir;
    private ActivityResultLauncher<Intent> directoryLauncher;

    /** 多选删除：选择态下单击切换勾选，长按保留单项菜单。只存绝对路径，避免 File 实例差异。 */
    private boolean selectionMode = false;
    private final Set<String> selectedPaths = new LinkedHashSet<>();

    private View settingsView;
    private TextView settingsDirText;
    private Button settingsBack;
    private MaterialSwitch settingsIncludeSubdir;
    private MaterialSwitch settingsPersistent;
    private TextView settingsCurrentText;
    private Button settingsCancelCurrent;
    private TextView persistentTitle;
    private ListView persistentList;
    private ArrayAdapter<String> persistentAdapter;

    public static void start(android.content.Context context) {
        context.startActivity(new Intent(context, LocalSpiderActivity.class));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        directoryLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
            List<String> paths = FileChooser.getPathsFromIntent(result.getData());
            if (!paths.isEmpty()) {
                LocalSpiderSetting.setDirectory(paths.get(0));
                rootDir = currentDir = new File(paths.get(0));
                filter = FILTER_DIR;
                refresh();
            }
        });
        setContentView(createView());
        settingsView = createSettingsView();
        requestStorageThenRefresh();
    }

    private View createView() {
        int pad = dp(12);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF1B1B1F);
        root.setPadding(0, 0, 0, 0);

        toolbar = new Toolbar(this);
        toolbar.setTitle(R.string.local_spider_grid_title);
        toolbar.setTitleTextColor(0xFFEEEEEE);
        toolbar.setSubtitleTextColor(0xFF9A9AA2);
        toolbar.setBackgroundColor(0xFF1B1B1F);
        toolbar.inflateMenu(R.menu.menu_local_spider);
        toolbar.setOnMenuItemClickListener(this::onMenuItemClick);
        root.addView(toolbar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        LinearLayout filters = new LinearLayout(this);
        filters.setOrientation(LinearLayout.HORIZONTAL);
        filters.setPadding(pad, pad, pad, pad);
        filters.addView(filterButton(getString(R.string.local_spider_filter_all), FILTER_ALL), rowParams(1));
        filters.addView(filterButton(getString(R.string.local_spider_filter_py), FILTER_PY), rowParams(1));
        filters.addView(filterButton(getString(R.string.local_spider_filter_js), FILTER_JS), rowParams(1));
        filters.addView(filterButton(getString(R.string.local_spider_filter_dirs), FILTER_DIR), rowParams(1));
        filterBar = filters;
        root.addView(filters, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        parentBar = new LinearLayout(this);
        parentBar.setOrientation(LinearLayout.HORIZONTAL);
        parentBar.setGravity(Gravity.CENTER_VERTICAL);
        parentBar.setPadding(pad, 0, pad, pad);
        parentDirText = new TextView(this);
        parentDirText.setTextColor(0xFFBBBBBB);
        parentDirText.setTextSize(12);
        parentDirText.setMaxLines(1);
        parentDirText.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        parentBar.addView(parentDirText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button parentButton = button(getString(R.string.local_spider_parent), 0xFF7B5BD2, v -> navigateUp());
        parentBar.addView(parentButton, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)));
        root.addView(parentBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        parentBar.setVisibility(View.GONE);

        RecyclerView recyclerView = new RecyclerView(this);
        recyclerView.setBackgroundColor(0xFF1B1B1F);
        recyclerView.setLayoutManager(new GridLayoutManager(this, getSpanCount()));
        recyclerView.setPadding(pad, 0, pad, dp(16));
        recyclerView.setClipToPadding(false);
        gridAdapter = new GridAdapter();
        recyclerView.setAdapter(gridAdapter);
        root.addView(recyclerView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView tip = new TextView(this);
        tip.setText(R.string.local_spider_tip);
        tip.setTextColor(0xFF9A9AA2);
        tip.setTextSize(12);
        tip.setPadding(pad, 0, pad, pad);
        root.addView(tip);
        return root;
    }

    private int getSpanCount() {
        return getResources().getConfiguration().smallestScreenWidthDp >= 600 ? 6 : 4;
    }

    private Button filterButton(String text, int value) {
        Button button = new Button(this);
        button.setText(text);
        button.setTag(value);
        button.setTextColor(filter == value ? 0xFFFFFFFF : 0xFFBBBBBB);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setMinHeight(dp(36));
        GradientDrawable background = new GradientDrawable();
        background.setColor(filter == value ? 0xFF7B5BD2 : 0xFF2A2A30);
        background.setCornerRadius(dp(999));
        button.setBackground(background);
        button.setOnClickListener(v -> {
            filter = value;
            applyFilter();
            refreshFilterButtons((ViewGroup) v.getParent());
        });
        button.setOnLongClickListener(v -> {
            showBatchMenu(value);
            return true;
        });
        return button;
    }

    private void showBatchMenu(int targetFilter) {
        CharSequence[] items = {
                getString(R.string.local_spider_batch_load),
                getString(R.string.local_spider_batch_cancel)
        };
        new AlertDialog.Builder(this).setTitle(getString(R.string.local_spider_batch_title, filterName(targetFilter)))
                .setItems(items, (dialog, which) -> {
                    if (which == 0) batchLoad(targetFilter);
                    else batchCancel(targetFilter);
                }).show();
    }

    private String filterName(int value) {
        if (value == FILTER_PY) return getString(R.string.local_spider_filter_py);
        if (value == FILTER_JS) return getString(R.string.local_spider_filter_js);
        if (value == FILTER_DIR) return getString(R.string.local_spider_filter_dirs);
        return getString(R.string.local_spider_filter_all);
    }

    private List<File> collectFilterScripts(int value) {
        List<File> scripts = new ArrayList<>();
        for (File file : collectScripts(currentDir, includeSubdir)) {
            if (value == FILTER_PY && !isScript(file, ".py")) continue;
            if (value == FILTER_JS && !isScript(file, ".js")) continue;
            scripts.add(file);
        }
        return scripts;
    }

    private void batchLoad(int value) {
        List<File> scripts = collectFilterScripts(value);
        if (scripts.isEmpty()) {
            Toast.makeText(this, R.string.local_spider_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        int loaded = applyScripts(scripts, settingsPersistent != null && settingsPersistent.isChecked());
        if (loaded == 0) {
            Toast.makeText(this, R.string.local_spider_unreadable, Toast.LENGTH_SHORT).show();
            return;
        }
        VodConfig.get().addLocalSites(buildSites(scripts));
        Toast.makeText(this, getString(R.string.local_spider_loaded_all, loaded), Toast.LENGTH_SHORT).show();
        refresh();
    }

    private void batchCancel(int value) {
        List<File> scripts = collectFilterScripts(value);
        int count = 0;
        for (File file : scripts) {
            if (!isSiteLoaded(file.getAbsolutePath())) continue;
            cancelPersistent(file.getAbsolutePath());
            count++;
        }
        if (count == 0) {
            Toast.makeText(this, R.string.local_spider_no_selection, Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, getString(R.string.local_spider_batch_cancelled, count), Toast.LENGTH_SHORT).show();
        refresh();
    }

    private boolean isSiteLoaded(String path) {
        String key = LocalSpiderSetting.key(path);
        for (Site site : VodConfig.get().getSites()) {
            if (LocalSpiderSetting.isLocalSite(site) && key.equals(site.getKey())) return true;
        }
        return false;
    }

    private List<Site> buildSites(List<File> scripts) {
        List<Site> sites = new ArrayList<>();
        for (File file : scripts) {
            Site site = LocalSpiderSetting.buildSite(file.getAbsolutePath());
            if (!site.isEmpty()) sites.add(site);
        }
        return sites;
    }

    private int applyScripts(List<File> scripts, boolean persistent) {
        int count = 0;
        for (File file : scripts) {
            if (com.github.catvod.utils.Path.read(file).isEmpty()) continue;
            if (LocalSpiderSetting.buildSite(file.getAbsolutePath()).isEmpty()) continue;
            if (persistent) LocalSpiderSetting.add(file.getAbsolutePath());
            else LocalSpiderSetting.remove(file.getAbsolutePath());
            count++;
        }
        return count;
    }

    private void refreshFilterButtons(ViewGroup parent) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View view = parent.getChildAt(i);
            if (!(view instanceof Button)) continue;
            Button button = (Button) view;
            int value = (int) button.getTag();
            boolean selected = value == filter;
            button.setTextColor(selected ? 0xFFFFFFFF : 0xFFBBBBBB);
            GradientDrawable background = new GradientDrawable();
            background.setColor(selected ? 0xFF7B5BD2 : 0xFF2A2A30);
            background.setCornerRadius(dp(999));
            button.setBackground(background);
        }
    }

    @Override
    public void onBackPressed() {
        if (selectionMode) {
            exitSelectionMode();
            return;
        }
        super.onBackPressed();
    }

    private boolean onMenuItemClick(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.local_spider_settings) {
            settingsView = createSettingsView();
            refreshSettings();
            new AlertDialog.Builder(this).setTitle(R.string.local_spider_settings).setView(settingsView)
                    .setPositiveButton(android.R.string.ok, null).show();
            return true;
        }
        if (id == R.id.local_spider_select_all) {
            toggleSelectAllFiles();
            return true;
        }
        if (id == R.id.local_spider_delete_selected) {
            deleteSelectedFiles();
            return true;
        }
        if (id == R.id.local_spider_exit_select) {
            exitSelectionMode();
            return true;
        }
        return false;
    }

    /** 切到 Toolbar 菜单：选择态只留全选/删除/退出，非选择态只留设置。 */
    private void refreshToolbarMenu() {
        if (toolbar == null) return;
        android.view.Menu menu = toolbar.getMenu();
        MenuItem settings = menu.findItem(R.id.local_spider_settings);
        MenuItem selectAll = menu.findItem(R.id.local_spider_select_all);
        MenuItem delete = menu.findItem(R.id.local_spider_delete_selected);
        MenuItem exit = menu.findItem(R.id.local_spider_exit_select);
        if (settings == null || selectAll == null || delete == null || exit == null) return;
        settings.setVisible(!selectionMode);
        selectAll.setVisible(selectionMode);
        delete.setVisible(selectionMode);
        exit.setVisible(selectionMode);
        if (selectionMode) selectAll.setTitle(allFilesSelected() ? R.string.local_spider_deselect_all_files : R.string.local_spider_select_all_files);
        toolbar.setTitle(selectionMode ? getString(R.string.local_spider_select_mode_title, selectedPaths.size()) : getString(R.string.local_spider_grid_title));
    }

    private View createSettingsView() {
        int pad = dp(12);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        settingsDirText = new TextView(this);
        settingsDirText.setTextColor(0xFFBBBBBB);
        settingsDirText.setTextSize(13);
        settingsDirText.setMaxLines(2);
        settingsDirText.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        root.addView(settingsDirText);
        addSpace(root, 8);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        settingsBack = button(getString(R.string.local_spider_parent), 0xFF333333, v -> navigateUp());
        actions.addView(settingsBack, rowParams(1));
        actions.addView(button(getString(R.string.local_spider_choose_dir), 0xFF333333, v -> FileChooser.from(directoryLauncher).showDirectory()), rowParams(1));
        root.addView(actions, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));
        Button loadAll = button(getString(R.string.local_spider_load_all), 0xFF355C7D, v -> loadAll());
        root.addView(loadAll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));
        addSpace(root, 6);

        settingsIncludeSubdir = switchView(R.string.local_spider_include_subdir, includeSubdir, (button, checked) -> {
            includeSubdir = checked;
            refresh();
        });
        root.addView(settingsIncludeSubdir, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        settingsPersistent = switchView(R.string.local_spider_persistent, LocalSpiderSetting.isPersistentEnabled(), (button, checked) -> LocalSpiderSetting.setPersistentEnabled(checked));
        root.addView(settingsPersistent, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addSpace(root, 8);

        settingsCurrentText = new TextView(this);
        settingsCurrentText.setTextColor(0xFFEEEEEE);
        settingsCurrentText.setTextSize(14);
        root.addView(settingsCurrentText);
        settingsCancelCurrent = button(getString(R.string.local_spider_cancel_current), 0xFF8A3B3B, v -> cancelCurrentPersistent());
        root.addView(settingsCancelCurrent, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        addSpace(root, 8);

        persistentTitle = new TextView(this);
        persistentTitle.setTextColor(0xFFEEEEEE);
        persistentTitle.setTextSize(14);
        root.addView(persistentTitle);
        addSpace(root, 6);
        LinearLayout manageActions = new LinearLayout(this);
        manageActions.setOrientation(LinearLayout.HORIZONTAL);
        manageActions.addView(button(getString(R.string.local_spider_select_all), 0xFF333333, v -> toggleSelectAll()), rowParams(1));
        manageActions.addView(button(getString(R.string.local_spider_cancel_selected), 0xFF8A3B3B, v -> cancelSelected()), rowParams(1));
        root.addView(manageActions, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        persistentList = new ListView(this);
        persistentList.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        persistentAdapter = new ArrayAdapter<String>(this, R.layout.item_local_spider_persistent, android.R.id.text1, new ArrayList<>());
        persistentList.setAdapter(persistentAdapter);
        root.addView(persistentList, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(180)));
        return root;
    }

    private MaterialSwitch switchView(int text, boolean checked, CompoundButton.OnCheckedChangeListener listener) {
        MaterialSwitch view = new MaterialSwitch(this);
        view.setText(text);
        view.setTextColor(0xFFEEEEEE);
        view.setTextSize(13);
        view.setChecked(checked);
        view.setOnCheckedChangeListener(listener);
        return view;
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
            rootDir = currentDir = null;
            allEntries.clear();
            applyFilter();
        } else {
            if (rootDir == null || currentDir == null || !isWithinRoot()) rootDir = currentDir = new File(directory);
            allEntries.clear();
            File[] files = currentDir.listFiles();
            if (files != null) {
                Arrays.sort(files, comparingEntries());
                for (File file : files) if (file.isDirectory() || LocalSpiderSetting.isScriptFile(file)) allEntries.add(file);
            }
            applyFilter();
        }
        refreshSettings();
        refreshParentBar();
        refreshToolbarMenu();
        if (filterBar != null) refreshFilterButtons(filterBar);
    }

    private void refreshParentBar() {
        if (parentBar == null || parentDirText == null) return;
        boolean show = canNavigateUp();
        parentBar.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) parentDirText.setText(getString(R.string.local_spider_current_dir, currentDir == null ? "" : currentDir.getAbsolutePath()));
    }

    private boolean canNavigateUp() {
        return rootDir != null && currentDir != null && !canonical(currentDir).equals(canonical(rootDir));
    }

    private void applyFilter() {
        visibleEntries.clear();
        for (File file : allEntries) {
            if (filter == FILTER_DIR && !file.isDirectory()) continue;
            if (filter == FILTER_PY && !isScript(file, ".py")) continue;
            if (filter == FILTER_JS && !isScript(file, ".js")) continue;
            visibleEntries.add(file);
        }
        if (gridAdapter != null) gridAdapter.notifyDataSetChanged();
        if (toolbar != null) toolbar.setSubtitle(getString(R.string.local_spider_count, visibleEntries.size()));
    }

    private boolean isScript(File file, String ext) {
        return !file.isDirectory() && file.getName().toLowerCase(Locale.ROOT).endsWith(ext);
    }

    private Comparator<File> comparingEntries() {
        return Comparator.comparing(File::isDirectory).reversed().thenComparing(File::getName, String.CASE_INSENSITIVE_ORDER);
    }

    private void navigateUp() {
        if (rootDir == null || currentDir == null) return;
        if (canonical(currentDir).equals(canonical(rootDir))) return;
        File parent = currentDir.getParentFile();
        currentDir = parent == null || !isWithinRoot(parent) ? rootDir : parent;
        if (canonical(currentDir).equals(canonical(rootDir))) filter = FILTER_DIR;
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

    private String displayName(File file) {
        if (file.isDirectory()) return file.getName();
        int dot = file.getName().lastIndexOf('.');
        return dot > 0 ? file.getName().substring(0, dot) : file.getName();
    }

    private String metaText(File file) {
        if (file.isDirectory()) {
            int count = countPersistent(file);
            return count > 0 ? getString(R.string.local_spider_filter_dirs) + " · " + count + " " + getString(R.string.local_spider_resident) : getString(R.string.local_spider_filter_dirs);
        }
        StringBuilder builder = new StringBuilder(isScript(file, ".py") ? getString(R.string.local_spider_filter_py) : getString(R.string.local_spider_filter_js));
        String path = file.getAbsolutePath();
        if (LocalSpiderSetting.contains(path)) builder.append(" · ").append(getString(R.string.local_spider_resident));
        if (path.equals(LocalSpiderSetting.pathOf(VodConfig.get().getHome()))) builder.append(" · ").append(getString(R.string.local_spider_current));
        return builder.toString();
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
        List<File> scripts = collectScripts(currentDir, includeSubdir);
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
            if (settingsPersistent.isChecked()) LocalSpiderSetting.add(file.getAbsolutePath());
            else LocalSpiderSetting.remove(file.getAbsolutePath());
        }
        if (sites.isEmpty()) {
            Toast.makeText(this, R.string.local_spider_unreadable, Toast.LENGTH_SHORT).show();
            return;
        }
        VodConfig.get().addLocalSites(sites);
        Toast.makeText(this, getString(R.string.local_spider_loaded_all, sites.size()), Toast.LENGTH_SHORT).show();
        refresh();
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

    private void refreshSettings() {
        if (settingsView == null) return;
        String directory = LocalSpiderSetting.getDirectory();
        settingsDirText.setText(TextUtils.isEmpty(directory) ? getString(R.string.local_spider_no_dir) : getString(R.string.local_spider_current_dir, currentDir == null ? directory : currentDir.getAbsolutePath()));
        settingsBack.setVisibility(canNavigateUp() ? View.VISIBLE : View.GONE);
        settingsIncludeSubdir.setChecked(includeSubdir);
        settingsPersistent.setChecked(LocalSpiderSetting.isPersistentEnabled());

        Site home = VodConfig.get().getHome();
        String path = LocalSpiderSetting.pathOf(home);
        if (TextUtils.isEmpty(path)) {
            settingsCurrentText.setText(R.string.local_spider_current_not_local);
            settingsCancelCurrent.setVisibility(View.GONE);
        } else {
            boolean persistent = LocalSpiderSetting.contains(path);
            settingsCurrentText.setText(getString(R.string.local_spider_current_source, new File(path).getName(), getString(persistent ? R.string.local_spider_resident : R.string.local_spider_temp)));
            settingsCancelCurrent.setVisibility(persistent ? View.VISIBLE : View.GONE);
        }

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

    // ===== 多选删除 =====

    private void enterSelectionMode(File first) {
        selectionMode = true;
        selectedPaths.clear();
        if (first != null && !first.isDirectory()) selectedPaths.add(canonical(first));
        refresh();
    }

    private void exitSelectionMode() {
        selectionMode = false;
        selectedPaths.clear();
        refresh();
    }

    private boolean allFilesSelected() {
        if (visibleEntries.isEmpty()) return false;
        for (File file : visibleEntries) {
            if (file.isDirectory()) continue;
            if (!selectedPaths.contains(canonical(file))) return false;
        }
        return true;
    }

    private void toggleSelectAllFiles() {
        boolean all = allFilesSelected();
        for (File file : visibleEntries) {
            if (file.isDirectory()) continue;
            String path = canonical(file);
            if (all) selectedPaths.remove(path);
            else selectedPaths.add(path);
        }
        refresh();
    }

    private void toggleSelection(File file) {
        if (file.isDirectory()) return;
        String path = canonical(file);
        if (selectedPaths.contains(path)) selectedPaths.remove(path);
        else selectedPaths.add(path);
        refresh();
    }

    /** 选择态长按弹出的多选菜单，与右上角三点菜单功能一致。 */
    private void showSelectionMenu() {
        CharSequence[] items = {
                getString(allFilesSelected() ? R.string.local_spider_deselect_all_files : R.string.local_spider_select_all_files),
                getString(R.string.local_spider_delete_selected),
                getString(R.string.local_spider_exit_select)
        };
        new AlertDialog.Builder(this).setTitle(getString(R.string.local_spider_select_mode_title, selectedPaths.size()))
                .setItems(items, (dialog, which) -> {
                    if (which == 0) toggleSelectAllFiles();
                    else if (which == 1) deleteSelectedFiles();
                    else exitSelectionMode();
                }).show();
    }

    private void deleteSelectedFiles() {
        if (selectedPaths.isEmpty()) {
            Toast.makeText(this, R.string.local_spider_no_file_selected, Toast.LENGTH_SHORT).show();
            return;
        }
        int count = selectedPaths.size();
        new AlertDialog.Builder(this).setTitle(R.string.local_spider_delete_selected)
                .setMessage(getString(R.string.local_spider_delete_selected_confirm, count))
                .setPositiveButton(R.string.local_spider_delete_selected, (dialog, which) -> {
                    int deleted = 0;
                    int failed = 0;
                    for (String path : selectedPaths) {
                        File file = new File(path);
                        if (file.isFile() && file.delete()) {
                            LocalSpiderSetting.remove(path);
                            VodConfig.get().removeLocalSite(path);
                            deleted++;
                        } else {
                            failed++;
                        }
                    }
                    exitSelectionMode();
                    Toast.makeText(this, getString(R.string.local_spider_deleted_count, deleted, failed), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void showScriptMenu(File file) {
        String path = file.getAbsolutePath();
        boolean persistent = LocalSpiderSetting.contains(path);
        CharSequence[] items = {
                getString(R.string.local_spider_action_load_home),
                getString(persistent ? R.string.local_spider_action_remove : R.string.local_spider_action_add),
                getString(R.string.local_spider_action_cancel),
                getString(R.string.local_spider_rename),
                getString(R.string.local_spider_delete),
                getString(R.string.local_spider_multi_select)
        };
        new AlertDialog.Builder(this).setTitle(file.getName()).setItems(items, (dialog, which) -> {
            if (which == 0) load(file, persistent);
            else if (which == 1) togglePersistent(file);
            else if (which == 2) cancelScript(file);
            else if (which == 3) renameScript(file);
            else if (which == 4) deleteScript(file);
            else enterSelectionMode(file);
        }).show();
    }

    private void cancelScript(File file) {
        String path = file.getAbsolutePath();
        if (!isSiteLoaded(path) && !LocalSpiderSetting.contains(path)) {
            Toast.makeText(this, R.string.local_spider_not_loaded, Toast.LENGTH_SHORT).show();
            return;
        }
        cancelPersistent(path);
        Toast.makeText(this, R.string.local_spider_cancelled, Toast.LENGTH_SHORT).show();
        refresh();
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

    private class GridAdapter extends RecyclerView.Adapter<GridAdapter.ViewHolder> {
        @Override
        public ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_local_spider_grid, parent, false);
            return new ViewHolder(view);
        }

        @Override
        public void onBindViewHolder(ViewHolder holder, int position) {
            File file = visibleEntries.get(position);
            holder.name.setText(displayName(file));
            holder.meta.setText(metaText(file));
            if (file.isDirectory()) {
                holder.icon.setText("📁");
                holder.icon.setBackground(circle(0xFF4CAF50));
            } else if (isScript(file, ".py")) {
                holder.icon.setText("Py");
                holder.icon.setBackground(circle(0xFF7B5BD2));
            } else {
                holder.icon.setText("JS");
                holder.icon.setBackground(circle(0xFFF0A33A));
            }
            boolean selected = !file.isDirectory() && selectedPaths.contains(canonical(file));
            holder.itemView.setBackgroundColor(selected ? 0xFF5A3D8A : 0x00000000);
            holder.itemView.setOnClickListener(v -> {
                if (file.isDirectory()) {
                    // 目录不参与多选；选择态下点目录先退出选择态再进入。
                    selectionMode = false;
                    selectedPaths.clear();
                    currentDir = file;
                    if (filter == FILTER_DIR) filter = FILTER_ALL;
                    refresh();
                } else if (selectionMode) {
                    toggleSelection(file);
                } else {
                    load(file, LocalSpiderSetting.isPersistentEnabled());
                }
            });
            holder.itemView.setOnLongClickListener(v -> {
                if (selectionMode) {
                    // 选择态长按弹多选菜单，与右上角三点菜单一致。
                    showSelectionMenu();
                    return true;
                }
                if (file.isDirectory()) return false;
                showScriptMenu(file);
                return true;
            });
        }

        @Override
        public int getItemCount() {
            return visibleEntries.size();
        }

        private GradientDrawable circle(int color) {
            GradientDrawable drawable = new GradientDrawable();
            drawable.setShape(GradientDrawable.OVAL);
            drawable.setColor(color);
            return drawable;
        }

        class ViewHolder extends RecyclerView.ViewHolder {
            TextView icon;
            TextView name;
            TextView meta;

            ViewHolder(View itemView) {
                super(itemView);
                icon = itemView.findViewById(R.id.localSpiderGridIcon);
                name = itemView.findViewById(R.id.localSpiderGridName);
                meta = itemView.findViewById(R.id.localSpiderGridMeta);
            }
        }
    }
}