package com.fongmi.android.tv.lab;

import android.content.Context;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.event.RefreshEvent;
import com.github.catvod.crawler.DebugLogStore;
import com.github.catvod.crawler.diagnostics.DiagnosticCategories;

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

    /** 自启动日志：仅当调试日志+实验室分类开启时构造字符串，关闭时一次 volatile 读即返回。 */
    private static void labLog(String message) {
        if (!DebugLogStore.categoryEnabled(DiagnosticCategories.Category.LAB)) return;
        DebugLogStore.add("lab", "[autostart] " + message);
    }

    public static void start(Context context) {
        if (!STARTED.compareAndSet(false, true)) {
            labLog("跳过：本次进程已启动过");
            return;
        }
        labLog("开始（延迟 " + START_DELAY + "ms 后执行）");
        new Thread(() -> {
            long begin = System.currentTimeMillis();
            try {
                Thread.sleep(START_DELAY);
            } catch (InterruptedException ignored) {
                labLog("延迟等待被中断");
            }
            startCommands(context);
            awaitProxyAndRefresh();
            labLog("结束，耗时 " + (System.currentTimeMillis() - begin) + "ms");
        }).start();
    }

    private static void startCommands(Context context) {
        try {
            LabProcManager.recover();
            LabProcManager.updateService();
            labLog("恢复已有进程完成");
            LabModels.LabRoot root = LabConfig.get().loadSync();
            if (root == null || root.lists == null) {
                labLog("跳过自启命令：配置为空或无条目");
                return;
            }
            labLog("加载配置完成，条目数 " + root.lists.size());
            LabEnv.syncWebhtvAssets(context);
            labLog("webhtv 资源同步完成");
            Set<String> executed = ConcurrentHashMap.newKeySet();
            for (LabModels.Item item : root.lists) {
                if (item == null || item.name == null) continue;
                if (item.auto_install && item.available && !LabEnv.installed(context, item)) {
                    labLog("条目 " + item.name + " 开始自动安装");
                    LabEnv.install(context, item, installCallback(context, item, executed));
                } else if (item.auto_install && !item.available) {
                    labLog("条目 " + item.name + " 跳过自动安装：不可用");
                }
            }
            for (LabModels.Item item : root.lists) {
                if (item == null) continue;
                autoExecute(context, item, executed);
            }
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            labLog("自启动流程异常: " + reason);
        }
    }

    private static LabEnv.InstallCallback installCallback(Context context, LabModels.Item item, Set<String> executed) {
        return new LabEnv.InstallCallback() {
            @Override
            public void onProgress(String message) {
                // 安装进度可能高频，只记录含错误语义的进度，避免刷屏。
                if (message != null && (message.contains("失败") || message.contains("错误")
                        || message.toLowerCase(java.util.Locale.ROOT).contains("error"))) {
                    labLog("条目 " + item.name + " 安装进度: " + message);
                }
            }

            @Override
            public void onDone() {
                labLog("条目 " + item.name + " 安装完成");
                autoExecute(context, item, executed);
            }

            @Override
            public void onError(String message) {
                labLog("条目 " + item.name + " 安装失败: " + message);
            }
        };
    }

    private static void autoExecute(Context context, LabModels.Item item, Set<String> executed) {
        if (item == null) return;
        if (!LabEnv.installed(context, item)) {
            labLog("条目 " + item.name + " 跳过自启命令：未安装");
            return;
        }
        if (item.commands != null) {
            for (LabModels.Command command : item.commands) {
                if (command == null) continue;
                String key = item.name + "/" + command.id;
                if (!command.auto_execute) {
                    labLog("跳过 " + key + "：未勾选自动执行");
                    continue;
                }
                if (!command.isSupported(LabEnv.appVersionCode(context))) {
                    labLog("跳过 " + key + "：当前版本不支持");
                    continue;
                }
                if (LabRunner.isRunning(key)) {
                    labLog("跳过 " + key + "：已在运行");
                    continue;
                }
                if (!executed.add(key)) {
                    labLog("跳过 " + key + "：本次启动已执行过");
                    continue;
                }
                labLog("拉起 " + key + "（安装后才执行）");
                LabRunner.run(context, item, command, defaults(command), noop());
            }
        }
        List<LabCustomCommands.CustomCommand> customs = LabCustomCommands.list(item.name);
        for (int slot = 0; slot < customs.size(); slot++) {
            LabCustomCommands.CustomCommand custom = customs.get(slot);
            if (custom == null || !custom.autoExecute) continue;
            String key = item.name + "/" + (custom.id != null ? custom.id : "custom_slot_" + slot);
            if (!executed.add(key)) {
                labLog("跳过自定义命令 " + key + "：本次启动已执行过");
                continue;
            }
            labLog("拉起自定义命令 " + key);
            LabRunner.runCustom(context, item, custom.command, new HashMap<>(), key, noop());
        }
    }

    private static void awaitProxyAndRefresh() {
        long deadline = System.currentTimeMillis() + PROBE_TIMEOUT;
        while (System.currentTimeMillis() < deadline) {
            // 统一在每轮末尾 sleep，代理未命中时也走这里等待下一轮探测。
            try {
                if (VodConfig.get().isHomeReady()) {
                    labLog("代理等待：首页已就绪，跳过");
                    return;
                }
                // 仅当本轮加载确有请求命中代理规则时才考虑补刷：本地源 / 直连源加载慢不该被误刷。
                // proxyUsed 由首页请求异步置位，未命中时继续探测，不能提前退出。
                if (com.github.catvod.net.OkHttp.selector().isProxyUsed()) {
                    int port = VodConfig.get().getProxyPort();
                    if (port > 0 && portOpen(port) && REFRESHED.compareAndSet(false, true)) {
                        labLog("代理已就绪（端口 " + port + "），触发首页刷新");
                        App.post(() -> {
                            // 从判定到主线程执行之间内容可能已加载完成（尤其 py 源只有分类、
                            // 分类请求很快返回）。执行前再确认一次，避免把用户已看到的内容刷掉。
                            if (VodConfig.get().isHomeReady()) {
                                labLog("刷新前首页已就绪，取消刷新");
                                return;
                            }
                            // 代理就绪前 spider 可能已用无代理上下文缓存了源码/分类，直接 home() 会复用旧缓存，
                            // 导致首页显示分类页内容。homeReload() 会先清 spider 缓存再重建，等同于手动强刷。
                            RefreshEvent.homeReload();
                        });
                        return;
                    }
                }
                Thread.sleep(PROBE_INTERVAL);
            } catch (InterruptedException ignored) {
                labLog("代理等待被中断");
                return;
            }
        }
        labLog("代理等待超时（" + PROBE_TIMEOUT + "ms），首页仍未就绪");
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
