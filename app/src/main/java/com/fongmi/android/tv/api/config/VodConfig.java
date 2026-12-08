package com.fongmi.android.tv.api.config;

import android.text.TextUtils;

import androidx.appcompat.app.AlertDialog;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.CatSource;
import com.fongmi.android.tv.api.CspWarmup;
import com.fongmi.android.tv.api.Decoder;
import com.fongmi.android.tv.api.TmdbSourceCredentialIngress;
import com.fongmi.android.tv.api.loader.BaseLoader;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Depot;
import com.fongmi.android.tv.bean.GroupRule;
import com.fongmi.android.tv.bean.HlsAdRule;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.bean.Rule;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.TmdbConfig;
import com.fongmi.android.tv.event.ConfigEvent;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.setting.CustomCspSetting;
import com.fongmi.android.tv.setting.InterfaceFailoverPolicy;
import com.fongmi.android.tv.setting.InterfaceFailoverState;
import com.fongmi.android.tv.setting.InterfaceOrderStore;
import com.fongmi.android.tv.setting.GroupRuleConfig;
import com.fongmi.android.tv.setting.LocalSpiderSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.theme.WebHtvAlertDialogBuilder;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.UrlUtil;
import com.fongmi.android.tv.web.ext.WebHomeExtensionRegistry;
import com.github.catvod.bean.Doh;
import com.github.catvod.bean.Header;
import com.github.catvod.bean.Proxy;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Json;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class VodConfig extends BaseConfig {

    private static final String TAG = VodConfig.class.getSimpleName();
    private static final Pattern PROXY_PORT = Pattern.compile("(?:127\\.0\\.0\\.1|localhost):(\\d{2,5})");
    // 冷启动代理就绪等待：缓存配置里带本机代理端口、但 mihomo 尚未监听时，短暂等待，
    // 避免首页用注定失败的请求刷出空列表再靠补刷兜底。有界，超时即照常加载不阻塞。
    private static final long STARTUP_PROXY_WAIT_MS = 3000;
    private static final long STARTUP_PROXY_PROBE_MS = 100;
    private volatile int proxyPort;
    private volatile boolean homeReady;
    /** 临时加载的脚本首页：内存态，可跨配置重载（如代理就绪补刷）保留，重启即失效。 */
    private volatile Site ephemeralHome;
    private volatile boolean startupLoad;

    public int getProxyPort() {
        return proxyPort;
    }

    public boolean isHomeReady() {
        return homeReady;
    }

    public void markHomeReady() {
        homeReady = true;
    }

    private Site home;
    private String wall;
    private Parse parse;
    private List<Doh> doh;
    private List<Rule> rules;
    private List<HlsAdRule> hlsRules;
    private List<Site> sites;
    private List<String> ads;
    private List<String> flags;
    private List<Parse> parses;
    private volatile FailoverRound failoverRound;
    private volatile AlertDialog failoverDialog;

    public static VodConfig get() {
        return Loader.INSTANCE;
    }

    public static int getCid() {
        return get().getConfig().getId();
    }

    public static String getUrl() {
        return get().getConfig().getUrl();
    }

    public static String getDesc() {
        return get().getConfig().getDesc();
    }

    public static int getHomeIndex() {
        return get().getSites().indexOf(get().getHome());
    }

    public static boolean hasParse() {
        return !get().getParses().isEmpty();
    }

    public static void load(Config config, Callback callback) {
        get().startNewLoad(config, callback, "vod-config-load");
    }

    public static void selectConfig(Config config, Callback callback) {
        if (config == null) return;
        get().startNewLoad(config, callback, "vod-config-select");
    }

    public static void cancelFailover() {
        get().stopFailover();
    }

    private void startNewLoad(Config config, Callback callback, String reason) {
        startupLoad = false;
        abandonFailover();
        clear(reason).config(config);
        super.load(callback);
    }

    @Override
    public void load(Callback callback) {
        startupLoad = false;
        abandonFailover();
        super.load(callback);
    }

    private void loadFailoverAttempt(Config config, Callback callback) {
        startupLoad = false;
        clear("vod-config-failover").config(config);
        super.load(callback);
    }

    public VodConfig init() {
        return config(Config.vod());
    }

    public VodConfig config(Config config) {
        if (config != null) SubscriptionTmdbCredentialStore.beginSubscription(config.getId(), config.getUrl(), "vod-config");
        this.config = config;
        return this;
    }

    public VodConfig clear() {
        return clear("vod-config-clear");
    }

    public VodConfig clear(String reason) {
        proxyPort = 0;
        homeReady = false;
        ads = null;
        doh = null;
        home = null;
        wall = null;
        parse = null;
        sites = null;
        flags = null;
        rules = null;
        hlsRules = null;
        parses = null;
        WebHomeExtensionRegistry.get().setGlobalSources(null, "");
        BaseLoader.get().clear(reason);
        RuleConfig.get().invalidate();
        HlsRuleConfig.invalidate();
        GroupRuleConfig.setInterfaceRules(List.of());
        return this;
    }

    @Override
    protected String getTag() {
        return TAG;
    }

    @Override
    protected Config defaultConfig() {
        return Config.vod();
    }

    @Override
    protected void postEvent() {
        if (failoverRound != null) return;
        super.postEvent();
        ConfigEvent.vod();
    }

    public void loadStartup(Callback callback) {
        startupLoad = true;
        super.load(callback);
    }

    @Override
    protected void load(Config config) throws Throwable {
        String url;
        String json;
        String cacheKey = config.getUrl();
        boolean fromCache = false;
        int cacheMode = Setting.getVodConfigCacheDays();
        SpiderDebug.log("config-cache", "BEGIN key=%s mode=%d startup=%s", cacheKey, cacheMode, startupLoad);
        // 启动自动加载 + 缓存可用时直接读本地，跳过网络；file:// 与原源私有进程本就是本地读取，无需缓存。
        if (startupLoad && cacheMode != VodConfigCache.OFF && !isOriginPrivateLoad()
                && !isLocalConfig(config.getUrl()) && !TextUtils.isEmpty(cacheKey)) {
            String cached = VodConfigCache.read(cacheKey);
            SpiderDebug.log("config-cache", "CHECK key=%s mode=%d present=%s fresh=%s startup=%s", cacheKey, cacheMode, cached != null, cached != null && VodConfigCache.isFresh(cacheMode, VodConfigCache.readTime(cacheKey)), startupLoad);
            if (cached != null && VodConfigCache.isFresh(cacheMode, VodConfigCache.readTime(cacheKey))) {
                json = cached;
                fromCache = true;
                SpiderDebug.log("config-cache", "HIT key=%s mode=%d ageMs=%d", cacheKey, cacheMode, System.currentTimeMillis() - VodConfigCache.readTime(cacheKey));
                url = UrlUtil.convert(config.getUrl());
            } else {
                url = null;
                json = null;
            }
        } else {
            url = null;
            json = null;
        }
        if (!fromCache) {
            try {
                if (isOriginPrivateLoad() && !CatSource.isBundle(config.getUrl()) && isLocalConfig(config.getUrl())) {
                    // 原源 worker 禁主 Server，file:// 不能经 Server 转 HTTP：直接在私有进程内只读原文件。
                    java.io.File file;
                    try { file = new java.io.File(java.net.URI.create(config.getUrl())); }
                    catch (IllegalArgumentException legacy) { file = com.github.catvod.utils.Path.local(config.getUrl()); }
                    if (!file.isFile()) throw new java.io.FileNotFoundException(config.getUrl());
                    url = file.toURI().toString();
                    json = com.github.catvod.utils.Path.read(file);
                } else {
                    url = CatSource.isBundle(config.getUrl()) ? CatSource.serve(config.getUrl()) : UrlUtil.convert(config.getUrl());
                    json = Decoder.getJson(url, TAG);
                }
            } catch (Throwable networkError) {
                SpiderDebug.log("config-cache", "NETWORK-ERROR key=%s msg=%s", cacheKey, String.valueOf(networkError.getMessage()));
                // 联网失败且有缓存时用缓存兜底，保证离线可开；关闭缓存或无缓存则照常失败
                if (cacheMode != VodConfigCache.OFF && !isOriginPrivateLoad()
                        && !isLocalConfig(config.getUrl()) && !TextUtils.isEmpty(cacheKey)) {
                    String cached = VodConfigCache.read(cacheKey);
                    if (cached != null) {
                        json = cached;
                        fromCache = true;
                        SpiderDebug.log("config-cache", "FALLBACK-HIT key=%s", cacheKey);
                        url = UrlUtil.convert(config.getUrl());
                    } else {
                        throw networkError;
                    }
                } else {
                    throw networkError;
                }
            }
        }
        try {
            applyJson(config, url, json);
        } catch (Throwable e) {
            if (fromCache) {
                VodConfigCache.clear(cacheKey);
                url = CatSource.isBundle(config.getUrl()) ? CatSource.serve(config.getUrl()) : UrlUtil.convert(config.getUrl());
                json = Decoder.getJson(url, TAG);
                applyJson(config, url, json);
            } else {
                throw e;
            }
        }
        if (!fromCache && !TextUtils.isEmpty(cacheKey) && !isOriginPrivateLoad() && !isLocalConfig(config.getUrl())) {
            VodConfigCache.write(cacheKey, json);
            SpiderDebug.log("config-cache", "WRITE key=%s", cacheKey);
        }
        awaitStartupProxyIfNeeded();
    }

    /**
     * 冷启动且配置含本机代理端口时，在配置加载完成事件发出前短暂等待代理端口就绪。
     * 这样首页首批请求不会在 mihomo 尚未监听时注定失败、再靠 LabAutoStart 补刷兜底。
     * 仅在启动加载 + 端口有效时等待，且有界；非启动加载、直连/本地源完全不受影响。
     */
    private void awaitStartupProxyIfNeeded() {
        int port = proxyPort;
        if (!startupLoad || port <= 0) return;
        long deadline = System.currentTimeMillis() + STARTUP_PROXY_WAIT_MS;
        boolean ready = portOpen(port);
        while (!ready && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(STARTUP_PROXY_PROBE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            ready = portOpen(port);
        }
        SpiderDebug.log("proxy", "startup await port=%s result=%s", port, ready ? "ready" : "timeout");
    }

    private static boolean portOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 200);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void applyJson(Config config, String url, String json) throws Throwable {
        TmdbSourceCredentialIngress.Ingress ingress = TmdbSourceCredentialIngress.extractRootAndStrip(json);
        checkJson(config, CatSource.normalize(url, Json.parse(ingress.getSanitizedJson())));
        if (!isLoaded()) throw new Exception("VOD sites is empty");
        acceptSubscriptionCredential(ingress.getCandidateKey(), config);
    }

    public void loadOriginConfig(Config origin) throws Throwable {
        if (!com.fongmi.android.tv.playback.origin.OriginSessionBootstrap.isWorker()
                || com.fongmi.android.tv.playback.origin.OriginSessionBootstrap.storage() == null) {
            throw new IllegalStateException("ISOLATION_ERROR: private origin context required");
        }
        setOriginPrivateLoad(true);
        config(origin);
        beforeLoad();
        load(origin);
    }

    private static boolean isLocalConfig(String value) {
        if (TextUtils.isEmpty(value)) return false;
        String trimmed = value.trim();
        if (trimmed.startsWith("file:")) return true;
        return !trimmed.contains("://");
    }

    private static void acceptSubscriptionCredential(String candidateApiKey, Config config) {
        if (candidateApiKey == null || candidateApiKey.isEmpty() || config == null) {
            SpiderDebug.log("tmdb-credential", "config-candidate skip candidate=%s config=%s", candidateApiKey != null && !candidateApiKey.isEmpty(), config != null);
            return;
        }
        boolean userReady = TmdbConfig.objectFrom(Setting.getTmdbConfig()).isReady();
        SubscriptionTmdbCredentialStore.Scope scope = SubscriptionTmdbCredentialStore.currentScope();
        boolean urlMatch = scope.isAvailable() && scope.getConfigUrl().equals(normalizeConfigUrl(config.getUrl()));
        SpiderDebug.log("tmdb-credential", "config-candidate present=true userReady=%s scopeAvailable=%s scopeId=%d configId=%d urlMatch=%s",
                userReady, scope.isAvailable(), scope.getConfigId(), config.getId(), urlMatch);
        if (userReady) {
            SubscriptionTmdbCredentialStore.discardCredential();
            return;
        }
        if (!scope.isAvailable() || scope.getConfigId() != config.getId() || !scope.getConfigUrl().equals(normalizeConfigUrl(config.getUrl()))) return;
        if (TmdbConfig.objectFrom(Setting.getTmdbConfig()).isReady()) {
            SubscriptionTmdbCredentialStore.discardCredential();
            return;
        }
        boolean accepted = SubscriptionTmdbCredentialStore.accept(candidateApiKey, scope.getConfigId(), scope.getConfigUrl(),
                scope.getEpoch(), "subscription-config", config.getUrl());
        SpiderDebug.log("tmdb-credential", "config-candidate accept=%s epoch=%d", accepted, scope.getEpoch());
    }

    private static String normalizeConfigUrl(String value) {
        String normalized = value == null ? "" : value.trim();
        while (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
        return normalized;
    }

    @Override
    protected boolean isLoaded() {
        return !getSites().isEmpty();
    }

    /** 原源 worker 专用：私有加载模式，禁主 Server／失败切换／主进程副作用。 */
    public static void setOriginPrivateLoad(boolean enabled) {
        BaseConfig.setOriginPrivateLoad(enabled);
    }

    public static boolean isOriginPrivateLoad() {
        return BaseConfig.isOriginPrivateLoad();
    }

    @Override
    protected void beforeLoad() {
        CspWarmup.reset();
        // 每轮配置加载前清零"代理是否被真正使用"，界定补刷判定的统计窗口。
        com.github.catvod.net.OkHttp.selector().resetProxyUsed();
    }

    @Override
    protected void onLoadSuccess() {
        if (isOriginPrivateLoad()) return;
        CspWarmup.schedule("vod-config-loaded");
        InterfaceAdRuleLearningService.schedule(getConfig().getDesc(), getConfig().getUrl(), getAds(), getRules());
    }

    private void checkJson(Config config, JsonObject object) throws Throwable {
        if (object.has("msg")) {
            throw new Exception(object.get("msg").getAsString());
        } else if (object.has("urls")) {
            parseDepot(config, object);
        } else {
            parseConfig(config, object);
        }
    }

    private void parseDepot(Config config, JsonObject object) throws Throwable {
        List<Depot> items = Depot.arrayFrom(object.getAsJsonArray("urls").toString());
        List<Config> configs = new ArrayList<>();
        for (Depot item : items) configs.add(Config.find(item, VOD));
        if (configs.isEmpty()) throw new Exception("Depot urls is empty");
        load(this.config = configs.get(0));
        Config.delete(config.getUrl());
    }

    private void parseConfig(Config config, JsonObject object) {
        CustomCspSetting.inject(object);
        initList(object);
        initLive(config, object);
        initWall(config, object);
        initSite(config, object);
        initParse(config, object);
        WebHomeExtensionRegistry.get().setGlobalSources(object.get("webHomeExtensions"), config.getUrl());
        config.setLogo(Json.safeString(object, "logo"));
        config.setNotice(Json.safeString(object, "notice"));
        config.setDanmaku(Json.safeString(object, "danmaku"));
    }

    void onConfigFailure(Config config, Callback callback, Throwable error) {
        FailoverRound current = failoverRound;
        String message = Notify.getError(R.string.error_config_get, error);
        // 原源私有加载绝不接管当前配置的失败切换：加载失败就是 CONFIG_LOAD_FAILED。
        if (isOriginPrivateLoad()) {
            App.post(() -> callback.error(message));
            return;
        }
        if (current != null && callback == current.attemptCallback) {
            current.lastError = message;
            App.post(() -> onAttemptFailure(current));
            return;
        }

        int mode = Setting.getInterfaceFailoverMode();
        if (!InterfaceFailoverPolicy.shouldFailover(mode)) {
            App.post(() -> callback.error(message));
            return;
        }

        String originUrl = config.getUrl();
        List<String> addresses = config.getUrls();
        int limit = InterfaceFailoverPolicy.fallbackLimit(addresses.size());
        List<Config> remaining = new ArrayList<>();
        for (String address : addresses) {
            if (remaining.size() >= limit || TextUtils.equals(address, originUrl)) continue;
            remaining.add(copyWithUrl(config, address));
        }
        if (remaining.isEmpty()) {
            App.post(() -> callback.error(message));
            return;
        }

        FailoverRound round = new FailoverRound(config, config.getDesc(), remaining, callback, message,
                new InterfaceFailoverState(mode, originUrl, urls(remaining)));
        failoverRound = round;
        if (InterfaceFailoverPolicy.isConfirm(mode)) {
            App.post(() -> showConfirmDialog(round));
        } else {
            App.post(this::startNextAttempt);
        }
    }

    private void onAttemptFailure(FailoverRound round) {
        if (failoverRound != round) return;
        int mode = Setting.getInterfaceFailoverMode();
        if (!InterfaceFailoverPolicy.shouldFailover(mode) || !round.state.shouldContinueAfterFailure()) {
            finishFailure(round, round.lastError);
            return;
        }
        startNextAttempt();
    }

    private void startNextAttempt() {
        FailoverRound round = failoverRound;
        if (round == null) return;
        if (!InterfaceFailoverPolicy.shouldFailover(Setting.getInterfaceFailoverMode())) {
            finishFailure(round, round.lastError);
            return;
        }
        String nextUrl = round.state.nextAutomatic();
        if (nextUrl == null) {
            finishFailure(round, round.lastError);
            return;
        }
        Config next = findCandidate(round.candidates, nextUrl);
        if (next == null) {
            finishFailure(round, round.lastError);
            return;
        }
        Notify.show(ResUtil.getString(R.string.interface_failover_next, next.getDesc()));
        round.attemptCallback = new Callback() {
            @Override
            public void success() {
                if (round.attemptCallback != this) return;
                finishSuccess(round);
            }

            @Override
            public void error(String msg) {
                if (round.attemptCallback != this) return;
                round.lastError = msg;
                App.post(() -> {
                    if (round.attemptCallback == this) onAttemptFailure(round);
                });
            }
        };
        loadFailoverAttempt(next, round.attemptCallback);
    }

    private void startSelectedAttempt(FailoverRound round, int index) {
        if (failoverRound != round || index < 0 || index >= round.candidates.size()) return;
        if (!InterfaceFailoverPolicy.shouldFailover(Setting.getInterfaceFailoverMode())) {
            finishFailure(round, round.lastError);
            return;
        }
        Config selected = round.candidates.get(index);
        String selectedUrl = round.state.select(index);
        if (selectedUrl == null) {
            finishFailure(round, round.lastError);
            return;
        }
        Notify.show(ResUtil.getString(R.string.interface_failover_next, selected.getDesc()));
        round.attemptCallback = new Callback() {
            @Override
            public void success() {
                if (round.attemptCallback != this) return;
                finishSuccess(round);
            }

            @Override
            public void error(String msg) {
                if (round.attemptCallback != this) return;
                round.lastError = msg;
                App.post(() -> {
                    if (round.attemptCallback == this) onAttemptFailure(round);
                });
            }
        };
        loadFailoverAttempt(selected, round.attemptCallback);
    }

    private void showConfirmDialog(FailoverRound round) {
        if (failoverRound != round) return;
        android.app.Activity activity = App.activity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            finishFailure(round, round.lastError);
            return;
        }
        CharSequence[] labels = new CharSequence[round.candidates.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = round.candidates.get(i).getDesc();
        final int[] selected = {0};
        AlertDialog dialog = new WebHtvAlertDialogBuilder(activity)
                .setTitle(R.string.interface_failover_title)
                .setMessage(ResUtil.getString(R.string.interface_failover_message, round.originDesc))
                .setSingleChoiceItems(labels, 0, (dialog1, which) -> selected[0] = which)
                .setPositiveButton(R.string.interface_failover_switch, (dialog1, which) -> startSelectedAttempt(round, selected[0]))
                .setNegativeButton(R.string.dialog_cancel, (dialog1, which) -> cancelFailover(round))
                .create();
        failoverDialog = dialog;
        dialog.setOnCancelListener(dialog1 -> cancelFailover(round));
        dialog.setOnDismissListener(dialog1 -> {
            if (failoverDialog == dialog) failoverDialog = null;
        });
        dialog.show();
    }

    private void cancelFailover(FailoverRound round) {
        if (failoverRound != round) return;
        cancelRound(round);
        Notify.show(R.string.interface_failover_cancelled);
    }

    private void stopFailover() {
        FailoverRound round = failoverRound;
        if (round == null) return;
        round.state.cancel();
        boolean loading = round.attemptCallback != null;
        if (loading) cancelLoad(true);
        failoverRound = null;
        AlertDialog dialog = failoverDialog;
        failoverDialog = null;
        if (dialog != null) dialog.dismiss();
        round.callback.error(errorMessage(round.lastError));
    }

    private void cancelRound(FailoverRound round) {
        if (failoverRound != round) return;
        round.state.cancel();
        if (round.attemptCallback != null) cancelLoad(true);
        failoverRound = null;
        AlertDialog dialog = failoverDialog;
        failoverDialog = null;
        if (dialog != null) dialog.dismiss();
        round.callback.error(errorMessage(round.lastError));
    }

    private void finishSuccess(FailoverRound round) {
        if (failoverRound != round) return;
        Config loaded = getConfig();
        if (loaded != null && round.origin != null && loaded.getId() == round.origin.getId()) {
            round.origin.url(loaded.getUrl()).update();
            config(round.origin);
        }
        failoverRound = null;
        super.postEvent();
        ConfigEvent.vod();
        round.callback.success();
    }

    private void finishFailure(FailoverRound round, String message) {
        if (failoverRound != round) return;
        failoverRound = null;
        super.postEvent();
        ConfigEvent.vod();
        round.callback.error(errorMessage(message));
    }

    private String errorMessage(String message) {
        return TextUtils.isEmpty(message) ? Notify.getError(R.string.error_config_get, new Exception("Configuration get failed")) : message;
    }

    private void abandonFailover() {
        if (failoverRound != null) {
            failoverRound.state.cancel();
            cancelLoad(false);
        }
        failoverRound = null;
        AlertDialog dialog = failoverDialog;
        failoverDialog = null;
        if (dialog != null) App.post(dialog::dismiss);
    }

    private List<String> urls(List<Config> configs) {
        List<String> urls = new ArrayList<>();
        for (Config config : configs) urls.add(config.getUrl());
        return urls;
    }

    private Config findCandidate(List<Config> configs, String url) {
        for (Config config : configs) if (TextUtils.equals(config.getUrl(), url)) return config;
        return null;
    }

    private Config copyWithUrl(Config source, String url) {
        Config copy = Config.objectFrom(source.toString());
        copy.setUrl(url);
        return copy;
    }

    private static final class FailoverRound {

        private final String originDesc;
        private final Config origin;
        private final List<Config> candidates;
        private final Callback callback;
        private final InterfaceFailoverState state;
        private String lastError;
        private Callback attemptCallback;

        private FailoverRound(Config origin, String originDesc, List<Config> candidates, Callback callback, String lastError,
                              InterfaceFailoverState state) {
            this.originDesc = originDesc;
            this.origin = origin;
            this.candidates = candidates;
            this.callback = callback;
            this.lastError = lastError;
            this.state = state;
        }
    }

    private static int parseProxyPort(JsonArray proxyArray) {
        try {
            Matcher matcher = PROXY_PORT.matcher(proxyArray.toString());
            if (!matcher.find()) return 0;
            int port = Integer.parseInt(matcher.group(1));
            return port >= 1 && port <= 65535 ? port : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private void initList(JsonObject object) {
        setHeaders(Header.arrayFrom(fetchArray(object, "headers")));
        JsonArray proxyArray = fetchArray(object, "proxy");
        setProxy(Proxy.arrayFrom(proxyArray));
        proxyPort = parseProxyPort(proxyArray);
        setRules(Rule.arrayFrom(fetchArray(object, "rules")));
        setHlsRules(HlsAdRule.arrayFrom(fetchArray(object, "hlsRules")));
        setGroupRules(GroupRule.arrayFrom(fetchArray(object, "groupRules")));
        setDoh(Doh.arrayFrom(fetchArray(object, "doh")));
        setFlags(Json.safeListString(object, "flags"));
        setHosts(Json.safeListString(object, "hosts"));
        setAds(Json.safeListString(object, "ads"));
    }

    private void initLive(Config config, JsonObject object) {
        if (Json.isEmpty(object, "lives")) return;
        Config temp = Config.find(config, LIVE).save();
        boolean sync = LiveConfig.get().needSync(config.getUrl());
        if (sync) LiveConfig.get().config(temp.update()).parse(object);
    }

    private void initWall(Config config, JsonObject object) {
        if (Json.isEmpty(object, "wallpaper")) return;
        this.wall = Json.safeString(object, "wallpaper");
        Config temp = Config.find(wall, config.getName(), WALL).save();
        boolean sync = WallConfig.get().needSync(wall);
        if (sync) WallConfig.get().config(temp.update());
    }

    private void initSite(Config config, JsonObject object) {
        String spider = Json.safeString(object, "spider");
        BaseLoader.get().parseJar(spider, true);
        setSites(Json.safeListElement(object, "sites").stream().map(e -> Site.objectFrom(e, spider)).distinct().collect(Collectors.toCollection(ArrayList::new)));
        Map<String, Site> items = Site.findAll().stream().collect(Collectors.toMap(Site::getKey, Function.identity()));
        getSites().forEach(site -> site.sync(items.get(site.getKey())));
        CustomCspSetting.Result custom = CustomCspSetting.inject(getSites());
        LocalSpiderSetting.inject(getSites());
        Site home = !custom.home().isEmpty() ? custom.home() : getSites().stream().filter(item -> item.getKey().equals(config.getHome())).findFirst().orElse(getSites().isEmpty() ? new Site() : getSites().get(0));
        Site keepEphemeral = ephemeralHome;
        setHome(config, home, false);
        // 配置重载（如代理就绪补刷）会 clear + 重解析：把仍有效的临时脚本首页挂回去，
        // 避免用户正在查看的临时脚本被订阅配置的首页覆盖。重启后 ephemeralHome 为 null，不影响默认行为。
        if (keepEphemeral != null) {
            ephemeralHome = keepEphemeral;
            attachLocalSite(keepEphemeral);
        }
    }

    private void initParse(Config config, JsonObject object) {
        setParses(Json.safeListElement(object, "parses").stream().map(Parse::objectFrom).distinct().collect(Collectors.toCollection(ArrayList::new)));
        setParse(config, getParses().isEmpty() ? new Parse() : getParses().stream().filter(item -> item.getName().equals(config.getParse())).findFirst().orElse(getParses().get(0)), false);
    }

    public List<Site> getSites() {
        return sites == null ? Collections.emptyList() : sites;
    }

    private void setSites(List<Site> sites) {
        this.sites = sites;
    }

    public List<Parse> getParses() {
        return parses == null ? Collections.emptyList() : parses;
    }

    private void setParses(List<Parse> parses) {
        if (!parses.isEmpty()) parses.add(0, Parse.god());
        this.parses = parses;
    }

    public List<Doh> getDoh() {
        List<Doh> items = Doh.get(App.get());
        if (doh == null) return items;
        items.removeAll(doh);
        items.addAll(doh);
        return items;
    }

    private void setDoh(List<Doh> doh) {
        this.doh = doh;
    }

    public List<Rule> getRules() {
        return rules == null ? Collections.emptyList() : rules;
    }

    public List<HlsAdRule> getHlsRules() {
        return hlsRules == null ? Collections.emptyList() : hlsRules;
    }

    private void setHlsRules(List<HlsAdRule> rules) {
        this.hlsRules = rules;
        HlsRuleConfig.invalidate();
    }

    private void setGroupRules(List<GroupRule> rules) {
        GroupRuleConfig.setInterfaceRules(rules);
    }

    private void setRules(List<Rule> rules) {
        this.rules = rules;
        RuleConfig.get().invalidate();
    }

    public List<Parse> getParses(int type) {
        return getParses().stream().filter(item -> item.getType() == type).toList();
    }

    public List<Parse> getParses(int type, String flag) {
        List<Parse> items = getParses(type);
        List<Parse> filter = items.stream().filter(item -> item.getExt().getFlag().contains(flag)).toList();
        return filter.isEmpty() ? items : filter;
    }

    public List<String> getFlags() {
        return flags == null ? Collections.emptyList() : flags;
    }

    private void setFlags(List<String> flags) {
        this.flags = flags;
    }

    public List<String> getAds() {
        return ads == null ? Collections.emptyList() : ads;
    }

    private void setAds(List<String> ads) {
        this.ads = ads;
        RuleConfig.get().invalidate();
    }

    public Parse getParse() {
        return parse == null ? new Parse() : parse;
    }

    public void setParse(Parse parse) {
        setParse(getConfig(), parse, true);
    }

    public Site getHome() {
        return home == null ? new Site() : home;
    }

    public void setHome(Site site) {
        setHome(getConfig(), site, true);
        RefreshEvent.home();
    }
    /** 临时加载：只切换内存首页，不写订阅配置。 */
    public void setHomeEphemeral(Site site) {
        attachLocalSite(site);
        ephemeralHome = site;
        RefreshEvent.home();
    }
    /** 常驻加载：站点已在注册表，只负责加入当前内存列表并切换首页。 */
    public void setHomeLocal(Site site) {
        attachLocalSite(site);
        setHome(site);
    }
    private void attachLocalSite(Site site) {
        if (sites == null) sites = new ArrayList<>();
        sites.removeIf(item -> LocalSpiderSetting.isLocalSite(item) && item.getKey().equals(site.getKey()));
        sites.add(0, site);
        home = site;
        home.setSelected(true);
        getSites().forEach(item -> item.setSelected(home));
    }
    /** 批量加入本地站点，不改变当前首页。 */
    public void addLocalSites(List<Site> items) {
        if (items == null || items.isEmpty()) return;
        if (sites == null) sites = new ArrayList<>();
        List<Site> valid = new ArrayList<>();
        for (Site item : items) {
            if (item == null || item.isEmpty()) continue;
            valid.add(item);
            final String key = item.getKey();
            sites.removeIf(site -> LocalSpiderSetting.isLocalSite(site) && site.getKey().equals(key));
        }
        if (valid.isEmpty()) return;
        sites.addAll(0, valid);
        if (home == null) {
            getSites().forEach(site -> site.setSelected(false));
        } else {
            Site current = getSites().stream().filter(site -> site.getKey().equals(home.getKey())).findFirst().orElse(null);
            if (current != null) home = current;
            home.setSelected(true);
            getSites().forEach(site -> site.setSelected(home));
        }
        RefreshEvent.home();
    }
    /** 重命名本地脚本后替换内存站点与首页引用。 */
    public void replaceLocalSite(String oldPath, Site site) {
        if (sites == null || site == null || site.isEmpty()) return;
        String oldKey = LocalSpiderSetting.key(oldPath);
        boolean wasHome = home != null && oldKey.equals(home.getKey());
        for (int i = 0; i < sites.size(); i++) {
            if (oldKey.equals(sites.get(i).getKey())) {
                sites.set(i, site);
                break;
            }
        }
        if (wasHome) {
            setHome(getConfig(), site, true);
        } else if (home != null) {
            getSites().forEach(item -> item.setSelected(home));
        }
        RefreshEvent.home();
    }
    /** 删除本地脚本后同步清理内存站点；若删的是当前源则切到第一个源。 */
    public void removeLocalSite(String path) {
        if (sites == null) return;
        String key = LocalSpiderSetting.key(path);
        boolean wasHome = home != null && key.equals(home.getKey());
        sites.removeIf(site -> LocalSpiderSetting.isLocalSite(site) && key.equals(site.getKey()));
        if (wasHome) {
            Site next = sites.isEmpty() ? new Site() : sites.get(0);
            setHome(getConfig(), next, true);
        } else if (home != null) {
            getSites().forEach(site -> site.setSelected(home));
        }
        RefreshEvent.home();
    }
    public String getWall() {
        return TextUtils.isEmpty(wall) ? "" : wall;
    }

    public Parse getParse(String name) {
        return getParses().stream().filter(item -> item.getName().equals(name)).findFirst().orElse(new Parse());
    }

    public Site getSite(String key) {
        Site exact = getSites().stream().filter(item -> item.getKey().equals(key)).findFirst().orElse(null);
        if (exact != null) return exact;
        // Following and history identities intentionally normalize source keys to lowercase. Preserve
        // compatibility with saved routes when a current configuration changes only key case.
        return getSites().stream().filter(item -> item.getKey().equalsIgnoreCase(key)).findFirst().orElse(new Site());
    }

    private void setParse(Config config, Parse parse, boolean save) {
        this.parse = parse;
        this.parse.setSelected(true);
        config.setParse(parse.getName());
        getParses().forEach(item -> item.setSelected(parse));
        if (save) config.save();
    }

    private void setHome(Config config, Site site, boolean save) {
        ephemeralHome = null;
        home = site;
        home.setSelected(true);
        config.setHome(home.getKey());
        if (save) config.save();
        getSites().forEach(item -> item.setSelected(home));
    }

    private static class Loader {
        static volatile VodConfig INSTANCE = new VodConfig();
    }
}
