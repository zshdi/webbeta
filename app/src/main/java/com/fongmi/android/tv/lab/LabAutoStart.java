package com.fongmi.android.tv.lab;

import android.content.Context;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.event.RefreshEvent;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LabAutoStart {

    private static final long START_DELAY = 1000;
    private static final long PROBE_TIMEOUT = 8000;
    private static final long PROBE_INTERVAL = 250;
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static final AtomicBoolean REFRESHED = new AtomicBoolean(false);

    private LabAutoStart() {
    }

    public static void start(Context context) {
        if (!STARTED.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                Thread.sleep(START_DELAY);
            } catch (InterruptedException ignored) {
            }
            startCommands(context);
            awaitProxyAndRefresh();
        }).start();
    }

    private static void startCommands(Context context) {
        try {
            LabProcManager.recover();
            LabProcManager.updateService();
            LabModels.LabRoot root = LabConfig.get().loadSync();
            if (root == null || root.lists == null) return;
            LabEnv.syncWebhtvAssets(context);
            Set<String> executed = ConcurrentHashMap.newKeySet();
            for (LabModels.Item item : root.lists) {
                if (item == null || item.name == null) continue;
                if (item.auto_install && item.available && !LabEnv.installed(context, item)) {
                    LabEnv.install(context, item, installCallback(context, item, executed));
                }
            }
            for (LabModels.Item item : root.lists) {
                if (item == null) continue;
                autoExecute(context, item, executed);
            }
        } catch (Exception ignored) {
        }
    }

    private static LabEnv.InstallCallback installCallback(Context context, LabModels.Item item, Set<String> executed) {
        return new LabEnv.InstallCallback() {
            @Override
            public void onProgress(String message) {
            }

            @Override
            public void onDone() {
                autoExecute(context, item, executed);
            }

            @Override
            public void onError(String message) {
            }
        };
    }

    private static void autoExecute(Context context, LabModels.Item item, Set<String> executed) {
        if (item == null || !LabEnv.installed(context, item)) return;
        if (item.commands != null) {
            for (LabModels.Command command : item.commands) {
                if (!command.auto_execute) continue;
                if (!command.isSupported(LabEnv.appVersionCode(context))) continue;
                String key = item.name + "/" + command.id;
                if (LabRunner.isRunning(key)) continue;
                if (!executed.add(key)) continue;
                LabRunner.run(context, item, command, defaults(command), noop());
            }
        }
        List<LabCustomCommands.CustomCommand> customs = LabCustomCommands.list(item.name);
        for (int slot = 0; slot < customs.size(); slot++) {
            LabCustomCommands.CustomCommand custom = customs.get(slot);
            if (custom == null || !custom.autoExecute) continue;
            String key = item.name + "/" + (custom.id != null ? custom.id : "custom_slot_" + slot);
            if (!executed.add(key)) continue;
            LabRunner.runCustom(context, item, custom.command, new HashMap<>(), key, noop());
        }
    }

    private static void awaitProxyAndRefresh() {
        long deadline = System.currentTimeMillis() + PROBE_TIMEOUT;
        while (System.currentTimeMillis() < deadline) {
            // 统一在每轮末尾 sleep，代理未命中时也走这里等待下一轮探测。
            try {
                if (VodConfig.get().isHomeReady()) return;
                // 仅当本轮加载确有请求命中代理规则时才考虑补刷：本地源 / 直连源加载慢不该被误刷。
                // proxyUsed 由首页请求异步置位，未命中时继续探测，不能提前退出。
                if (com.github.catvod.net.OkHttp.selector().isProxyUsed()) {
                    int port = VodConfig.get().getProxyPort();
                    if (port > 0 && portOpen(port) && REFRESHED.compareAndSet(false, true)) {
                        App.post(() -> {
                            // 从判定到主线程执行之间内容可能已加载完成（尤其 py 源只有分类、
                            // 分类请求很快返回）。执行前再确认一次，避免把用户已看到的内容刷掉。
                            if (VodConfig.get().isHomeReady()) return;
                            // 代理就绪前 spider 可能已用无代理上下文缓存了源码/分类，直接 home() 会复用旧缓存，
                            // 导致首页显示分类页内容。homeReload() 会先清 spider 缓存再重建，等同于手动强刷。
                            RefreshEvent.homeReload();
                        });
                        return;
                    }
                }
                Thread.sleep(PROBE_INTERVAL);
            } catch (InterruptedException ignored) {
                return;
            }
        }
    }

    private static boolean portOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 200);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static Map<String, String> defaults(LabModels.Command command) {
        Map<String, String> vars = new HashMap<>();
        if (command.variables != null) {
            for (LabModels.Variable variable : command.variables) {
                if (variable.defaultValue != null) vars.put(variable.key, variable.defaultValue);
            }
        }
        return vars;
    }

    private static LabRunner.OutputListener noop() {
        return new LabRunner.OutputListener() {
            @Override
            public void onOutput(String text) {
            }

            @Override
            public void onExit(int code) {
            }
        };
    }
}
