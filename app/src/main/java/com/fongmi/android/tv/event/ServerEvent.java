package com.fongmi.android.tv.event;
import android.text.TextUtils;
import com.fongmi.android.tv.App;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.service.PlaybackService;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.player.engine.PlaySpec;
import org.greenrobot.eventbus.EventBus;
public record ServerEvent(Type type, String text, String name) {
    public static void search(String text) {
        EventBus.getDefault().post(new ServerEvent(Type.SEARCH, text));
    }
    public static void push(String text) {
        EventBus.getDefault().post(new ServerEvent(Type.PUSH, text));
    }
    /**
     * 推送地址后台直接起播。普通地址走播放服务（冷启动自动初始化），不依赖首页是否前台；
     * webview:// 服务层不识别，只能靠 EventBus 让首页切到播放页由 WebViewPlayer 壳接管。
     */
    public static void pushBackground(String text) {
        if (TextUtils.isEmpty(text)) return;
        if (com.fongmi.android.tv.ui.custom.WebViewPlayer.isWebViewUrl(text)) {
            // webview:// 服务层不识别，必须靠 EventBus 让首页切到播放页由壳接管。
            push(text);
            return;
        }
        // 普通地址纯后台起播，不再发 EventBus，避免首页切页与后台起播重复。
        ensureServiceAndStart(text);
    }
    private static void ensureServiceAndStart(String url) {
        Server server = Server.get();
        if (server == null || server.getService() == null) {
            App.post(() -> {
                try {
                    App.get().startService(new android.content.Intent(App.get(), PlaybackService.class));
                } catch (Throwable ignored) {
                }
            });
            for (int i = 0; i < 50; i++) {
                if (server != null && server.getService() != null) break;
                try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            }
        }
        Server finalServer = Server.get();
        if (finalServer == null || finalServer.getService() == null) return;
        App.post(() -> {
            try {
                Result result = Result.empty();
                result.setUrl(url);
                PlaySpec spec = PlaySpec.from(result, "push://background", androidx.media3.common.MediaMetadata.EMPTY);
                finalServer.getService().player().start(spec, 0L, true, androidx.media3.common.C.TIME_UNSET);
            } catch (Throwable ignored) {
            }
        });
    }

    public static void setting(String text) {
        EventBus.getDefault().post(new ServerEvent(Type.SETTING, text));
    }

    public static void setting(String text, String name) {
        EventBus.getDefault().post(new ServerEvent(Type.SETTING, text, name));
    }

    private ServerEvent(Type type, String text) {
        this(type, text, "");
    }

    public enum Type {
        SEARCH, PUSH, SETTING
    }
}
