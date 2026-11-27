package com.fongmi.android.tv.ui.dialog;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.app.DownloadManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.DialogManageWebViewBinding;
import com.fongmi.android.tv.service.ManageService;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.utils.WebViewUtil;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.io.File;

import okhttp3.FormBody;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 手机端管理页面：App 内 WebView 弹窗。
 *
 * <p>以前跳外部浏览器，手机切后台会冻结页面 JS 心跳，加上前端去抖，服务被误判失联后
 * 页面反复重载；这里把生命周期收回 App：弹窗可见时原生每 20s 补一次会话保活（A 方案，
 * 不保后台），关闭时明确发 close 信号让服务 20s 内停掉，退后台则停心跳由 5 分钟空闲超时兜底。
 *
 * <p>{@code /m} 页面本身带三个 {@code <input type="file">}（文件上传、CSP、配置导入）和
 * 导出下载，所以必须实现 {@link WebChromeClient#onShowFileChooser} 与
 * {@link WebView#setDownloadListener}，否则这些按钮在 WebView 里点了没反应。
 */
public final class ManageWebViewDialog extends BaseBottomSheetDialog {

    private static final String TAG = "manage-webview";
    private static final long HEARTBEAT_INTERVAL = 20_000L;

    // 必须声明在 picker 之前：picker 的初始化器里引用了 chooser，
    // Java 不允许用简单名前向引用随后声明的实例字段（illegal forward reference）。
    private ValueCallback<Uri[]> chooser;
    private DialogManageWebViewBinding binding;
    private ManageSessionRunnable heartbeat;
    private String url;
    private boolean closed;
    private boolean retriedLoad;

    private final ActivityResultLauncher<Intent> picker = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                ValueCallback<Uri[]> callback = chooser;
                chooser = null;
                if (callback == null) return;
                Uri uri = result.getResultCode() == Activity.RESULT_OK && result.getData() != null
                        ? result.getData().getData() : null;
                // 目录不是可上传的文件，内置 FileActivity 的“选当前目录”按取消处理。
                if (uri != null && "file".equals(uri.getScheme()) && uri.getPath() != null
                        && new File(uri.getPath()).isDirectory()) uri = null;
                callback.onReceiveValue(uri == null ? null : new Uri[]{uri});
            });

    public static void show(FragmentActivity activity, String url) {
        if (activity == null || activity.isFinishing() || TextUtils.isEmpty(url)) return;
        for (Fragment fragment : activity.getSupportFragmentManager().getFragments()) {
            if (fragment instanceof ManageWebViewDialog) return;
        }
        ManageWebViewDialog dialog = new ManageWebViewDialog();
        dialog.url = url;
        dialog.show(activity.getSupportFragmentManager(), TAG);
    }

    private ManageWebViewDialog() {
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) url = savedInstanceState.getString("url", url);
        heartbeat = new ManageSessionRunnable();
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("url", url);
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        Dialog dialog = super.onCreateDialog(savedInstanceState);
        // 返回键先在 WebView 内回退；退到底才关弹窗并发出 close 信号。
        dialog.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode != KeyEvent.KEYCODE_BACK || event.getAction() != KeyEvent.ACTION_DOWN) return false;
            return onBackPressed();
        });
        return dialog;
    }

    @Override
    public void onDismiss(@NonNull DialogInterface dialog) {
        // 点遮罩/系统返回可能直接走 dismiss 而不经过我们的方法，统一在这里兜底 close 信号。
        onDialogDismissed();
        super.onDismiss(dialog);
    }

    private void onDialogDismissed() {
        if (closed) return;
        closed = true;
        stopHeartbeat();
        postSession(true);
    }

    @NonNull
    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogManageWebViewBinding.inflate(inflater, container, false);
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void initView() {
        if (TextUtils.isEmpty(url)) url = ManageService.getLocalUrl();
        WebViewUtil.configureBase(binding.webView, "manage");
        binding.webView.addJavascriptInterface(new ManageBridge(), "ManageBridge");
        WebSettings settings = binding.webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setTextZoom(100);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        binding.webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                String target = request.getUrl() == null ? "" : request.getUrl().toString();
                // 管理页只在本地服务内跳转；其它 scheme 不唤起外部应用。
                return !target.startsWith("http://") && !target.startsWith("https://");
            }

            @Override
            public void onReceivedError(WebView view, android.webkit.WebResourceRequest request, android.webkit.WebResourceError error) {
                // 服务刚启动/重启时端口可能还没就绪，首次加载失败则确保服务在跑并重试一次，
                // 避免用户看到 ERR_CONNECTION_REFUSED 的半截页面。
                if (request == null || !request.isForMainFrame() || retriedLoad || closed) return;
                if (error != null && error.getErrorCode() == android.webkit.WebView.ERROR_ABORTING_LOAD) return;
                retriedLoad = true;
                SpiderDebug.log(TAG, "load failed, retry once url=%s code=%s", request.getUrl(), error == null ? -1 : error.getErrorCode());
                ManageService.start(view.getContext().getApplicationContext());
                view.postDelayed(() -> {
                    if (isAdded() && !closed && binding != null) view.reload();
                }, 600);
            }

            @Override
            @SuppressLint("WebViewClientOnReceivedSslError")
            public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler, android.net.http.SslError error) {
                handler.proceed();
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                SpiderDebug.log(TAG, "renderProcessGone crashed=%s", detail.didCrash());
                dismiss();
                return true;
            }
        });
        binding.webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                cancelChooser();
                chooser = callback;
                try {
                    FileChooser.from(picker).show("*/*");
                    return true;
                } catch (Throwable e) {
                    SpiderDebug.log(TAG, e);
                    cancelChooser();
                    return false;
                }
            }
        });
        // 文件管理页的“导出/下载”走 /file/archive 等附件响应；WebView 默认会丢弃。
        binding.webView.setDownloadListener((downloadUrl, userAgent, disposition, mime, length) ->
                enqueueDownload(downloadUrl, userAgent, disposition, mime));
        binding.webView.loadUrl(url);
    }

    @Override
    protected void initEvent() {
        binding.close.setOnClickListener(v -> dismiss());
    }

    @Override
    protected void setBehavior(BottomSheetDialog dialog) {
        super.setBehavior(dialog);
        FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet == null) return;
        // 用屏幕高度（非 DialogSafeArea）：BottomSheet 会把 sheet 底部对齐到 window 安全区，
        // 用安全区高度反而会在底部留白。
        int height = Math.round(ResUtil.getScreenHeight(requireContext()) * 0.94f);
        ViewGroup.LayoutParams params = sheet.getLayoutParams();
        if (params == null) return;
        params.height = height;
        sheet.setLayoutParams(params);
        BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(sheet);
        behavior.setPeekHeight(height);
        // 弹窗固定 94% 高、常驻展开，关闭走右上角 X 与返回键；
        // 禁用拖拽手势，否则内容区下滑被 BottomSheet 抢去当"下拉关闭"，WebView 滚不动。
        behavior.setDraggable(false);
        behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (binding != null) binding.webView.onResume();
        startHeartbeat();
    }

    @Override
    public void onPause() {
        stopHeartbeat();
        if (binding != null) binding.webView.onPause();
        super.onPause();
    }

    @Override
    public void onStart() {
        super.onStart();
        startHeartbeat();
    }

    @Override
    public void onStop() {
        stopHeartbeat();
        super.onStop();
    }

    @Override
    public void dismiss() {
        onDialogDismissed();
        super.dismiss();
    }

    @Override
    public void onDestroyView() {
        stopHeartbeat();
        cancelChooser();
        if (binding != null) {
            binding.webView.stopLoading();
            binding.webView.loadUrl("about:blank");
            ViewGroup parent = (ViewGroup) binding.webView.getParent();
            if (parent != null) parent.removeView(binding.webView);
            binding.webView.destroy();
            binding = null;
        }
        super.onDestroyView();
    }

    /** 保留 WebView 的返回栈行为：先回退网页，退到底再关弹窗。 */
    public boolean onBackPressed() {
        if (binding != null && binding.webView.canGoBack()) {
            binding.webView.goBack();
            return true;
        }
        dismiss();
        return true;
    }

    private void startHeartbeat() {
        if (heartbeat != null) heartbeat.start();
    }

    private void stopHeartbeat() {
        if (heartbeat != null) heartbeat.stop();
    }

    private void cancelChooser() {
        ValueCallback<Uri[]> callback = chooser;
        chooser = null;
        if (callback != null) callback.onReceiveValue(null);
    }

    /** 管理页导出的 zip 等附件交给系统下载器；blob:/data: 不支持，如实提示。 */
    private void enqueueDownload(String downloadUrl, String userAgent, String disposition, String mime) {
        if (!downloadUrl.startsWith("http://") && !downloadUrl.startsWith("https://")) {
            Notify.show(R.string.manage_page_web_view_download_failed);
            return;
        }
        try {
            DownloadManager manager = (DownloadManager) requireContext().getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager == null) throw new IllegalStateException("DownloadManager unavailable");
            String name = android.webkit.URLUtil.guessFileName(downloadUrl, disposition, mime);
            if (name.endsWith(".bin")) name = "webhtv-files.zip";
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(downloadUrl));
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.allowScanningByMediaScanner();
            request.setTitle(name);
            if (!TextUtils.isEmpty(mime)) request.setMimeType(mime);
            if (!TextUtils.isEmpty(userAgent)) request.addRequestHeader("User-Agent", userAgent);
            String cookie = android.webkit.CookieManager.getInstance().getCookie(downloadUrl);
            if (!TextUtils.isEmpty(cookie)) request.addRequestHeader("Cookie", cookie);
            manager.enqueue(request);
            Notify.show(getString(R.string.manage_page_web_view_download_started, name));
        } catch (Throwable e) {
            SpiderDebug.log(TAG, e);
            Notify.show(R.string.manage_page_web_view_download_failed);
        }
    }

    /** POST /manage/session 保活；close=true 让服务端进入 20s 宽限期停服。 */
    private void postSession(boolean close) {
        Task.execute(() -> {
            FormBody.Builder body = new FormBody.Builder();
            if (close) body.add("close", "true");
            // getLocalUrl() 是 http://127.0.0.1:port/m；session 接口与 /m 同属根路径。
            String sessionUrl = ManageService.getLocalUrl().replaceAll("/m/?$", "/manage/session");
            try (Response response = OkHttp.client(3000).newCall(new Request.Builder()
                    .url(sessionUrl)
                    .post(body.build()).build()).execute()) {
                if (!response.isSuccessful()) SpiderDebug.log(TAG, "session http=%s", response.code());
            } catch (Exception e) {
                SpiderDebug.log(TAG, "session failed close=%s error=%s", close, e.getMessage());
            }
        });
    }

    /** 供管理页 JS 唤起系统浏览器：App 内 WebView 里 window.open 会被自身拦截。 */
    public final class ManageBridge {
        @JavascriptInterface
        public void openExternal(String link) {
            if (TextUtils.isEmpty(link)) return;
            App.post(() -> {
                try {
                    requireActivity().startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link)));
                } catch (Throwable e) {
                    SpiderDebug.log(TAG, "openExternal failed url=%s error=%s", link, e.getMessage());
                    Notify.show(R.string.manage_page_no_browser);
                }
            });
        }
    }

    private final class ManageSessionRunnable implements Runnable {
        private volatile boolean scheduled;

        @Override
        public void run() {
            scheduled = false;
            if (!isAdded()) return;
            postSession(false);
            start();
        }

        synchronized void start() {
            if (scheduled || closed) return;
            scheduled = true;
            App.post(this, HEARTBEAT_INTERVAL);
        }

        synchronized void stop() {
            scheduled = false;
            App.removeCallbacks(this);
        }
    }
}