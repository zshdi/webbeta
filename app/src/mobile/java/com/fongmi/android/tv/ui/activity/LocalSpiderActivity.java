package com.fongmi.android.tv.ui.activity;

import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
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
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.PermissionUtil;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** 本地 py/js 脚本浏览器：选择目录后点击脚本即加载为临时或常驻站点。 */
public class LocalSpiderActivity extends AppCompatActivity {

    private TextView dirText;
    private ListView listView;
    private ArrayAdapter<String> adapter;
    private List<File> scripts = new ArrayList<>();
    private com.google.android.material.materialswitch.MaterialSwitch persistentSwitch;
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
                refresh();
            }
        });
        setContentView(createView());
        requestStorageThenRefresh();
    }

    private View createView() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF121212);
        root.setPadding(pad, pad, pad, pad);

        dirText = new TextView(this);
        dirText.setTextColor(0xFFFFFFFF);
        dirText.setTextSize(15);
        root.addView(dirText);

        Button choose = new Button(this);
        choose.setText(R.string.local_spider_choose_dir);
        choose.setOnClickListener(v -> FileChooser.from(directoryLauncher).showDirectory());
        root.addView(choose, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Button loadAll = new Button(this);
        loadAll.setText(R.string.local_spider_load_all);
        loadAll.setOnClickListener(v -> loadAll());
        root.addView(loadAll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        persistentSwitch = new com.google.android.material.materialswitch.MaterialSwitch(this);
        persistentSwitch.setText(R.string.local_spider_persistent);
        persistentSwitch.setTextColor(0xFFFFFFFF);
        persistentSwitch.setChecked(LocalSpiderSetting.isPersistentEnabled());
        persistentSwitch.setOnCheckedChangeListener((button, checked) -> LocalSpiderSetting.setPersistentEnabled(checked));
        root.addView(persistentSwitch, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView tip = new TextView(this);
        tip.setText(R.string.local_spider_tip);
        tip.setTextColor(0xFFAAAAAA);
        tip.setTextSize(13);
        root.addView(tip);

        listView = new ListView(this);
        adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, new ArrayList<>()) {
        };
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> load(position));
        root.addView(listView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private void requestStorageThenRefresh() {
        PermissionUtil.requestFile(this, granted -> runOnUiThread(this::refresh));
    }

    private void refresh() {
        String directory = LocalSpiderSetting.getDirectory();
        if (TextUtils.isEmpty(directory)) {
            dirText.setText(R.string.local_spider_no_dir);
            scripts.clear();
            adapter.clear();
            adapter.notifyDataSetChanged();
            return;
        }
        dirText.setText(getString(R.string.local_spider_current_dir, directory));
        File dir = new File(directory);
        File[] files = dir.listFiles();
        scripts.clear();
        if (files != null) {
            Arrays.sort(files, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
            for (File file : files) if (LocalSpiderSetting.isScriptFile(file)) scripts.add(file);
        }
        List<String> names = new ArrayList<>();
        for (File file : scripts) names.add(file.getName());
        adapter.clear();
        adapter.addAll(names);
        adapter.notifyDataSetChanged();
        if (scripts.isEmpty()) Toast.makeText(this, R.string.local_spider_empty, Toast.LENGTH_SHORT).show();
    }

    private void loadAll() {
        if (scripts.isEmpty()) {
            Toast.makeText(this, R.string.local_spider_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        List<Site> sites = new ArrayList<>();
        for (File file : scripts) {
            if (com.github.catvod.utils.Path.read(file).isEmpty()) continue;
            Site site = LocalSpiderSetting.buildSite(file.getAbsolutePath());
            if (!site.isEmpty()) sites.add(site);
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
    private void load(int position) {
        if (position < 0 || position >= scripts.size()) return;
        File file = scripts.get(position);
        if (com.github.catvod.utils.Path.read(file).isEmpty()) {
            Toast.makeText(this, R.string.local_spider_unreadable, Toast.LENGTH_SHORT).show();
            return;
        }
        Site site = LocalSpiderSetting.buildSite(file.getAbsolutePath());
        if (site.isEmpty()) {
            Toast.makeText(this, R.string.local_spider_unreadable, Toast.LENGTH_SHORT).show();
            return;
        }
        if (persistentSwitch.isChecked()) {
            LocalSpiderSetting.add(file.getAbsolutePath());
            VodConfig.get().setHomeLocal(site);
        } else {
            LocalSpiderSetting.remove(file.getAbsolutePath());
            VodConfig.get().setHomeEphemeral(site);
        }
        Toast.makeText(this, getString(R.string.local_spider_loaded, file.getName()), Toast.LENGTH_SHORT).show();
        finish();
    }

    private int dp(int value) {
        return (int) (getResources().getDisplayMetrics().density * value);
    }
}