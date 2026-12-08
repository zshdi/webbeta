package com.github.catvod.net;

import com.github.catvod.bean.Proxy;
import com.github.catvod.crawler.DebugEventLimiter;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Util;

import java.io.IOException;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

public class OkProxySelector extends ProxySelector {

    private static final long DEBUG_LOG_INTERVAL_MS = TimeUnit.SECONDS.toMillis(30);
    // 冷启动按需等待：只在请求真正命中指向本机端口的代理规则时短暂等待代理就绪，
    // 直连源/本地源/远程代理完全不进入。有界、按端口去重、且绝不在主线程 sleep。
    private static final long LOCAL_PROXY_WAIT_MS = 3000;
    private static final long LOCAL_PROXY_PROBE_MS = 100;
    private static final int LOCAL_PROBE_TIMEOUT_MS = 200;

    private final List<Proxy> proxy;
    private final ProxySelector system;
    private final DebugEventLimiter debugLogLimiter;
    private volatile boolean proxyUsed;
    private volatile int localProxyWaitedPort;
    private boolean authSet;

    public OkProxySelector() {
        proxy = new CopyOnWriteArrayList<>();
        system = ProxySelector.getDefault();
        debugLogLimiter = new DebugEventLimiter(64);
        Authenticator.setDefault(new ProxyAuthenticator(this));
    }

    public synchronized void addAll(List<Proxy> items) {
        if (items.isEmpty()) return;
        Authenticator.setDefault(new ProxyAuthenticator(this));
        items.forEach(Proxy::init);
        proxy.addAll(items);
        proxy.sort(null);
        SpiderDebug.log("proxy", "selector add rules=%s total=%s", items.size(), proxy.size());
    }

    public synchronized void remove(String name) {
        int before = proxy.size();
        proxy.removeIf(item -> item.getName().equals(name));
        int removed = before - proxy.size();
        if (removed > 0) SpiderDebug.log("proxy", "selector remove name=%s removed=%s total=%s", name, removed, proxy.size());
    }

    public synchronized void clear() {
        Authenticator.setDefault(null);
        proxy.clear();
        SpiderDebug.log("proxy", "selector clear");
    }

    public List<Proxy> getProxy() {
        return proxy;
    }

    /** 本轮配置加载是否有请求真正命中过代理规则（用于代理就绪补刷判定）。 */
    public boolean isProxyUsed() {
        return proxyUsed;
    }

    /** 由 VodConfig 在开始新一轮配置加载前重置，界定"本轮"范围。 */
    public void resetProxyUsed() {
        proxyUsed = false;
        localProxyWaitedPort = 0;
    }

    private List<java.net.Proxy> fallback(URI uri) {
        return system != null ? system.select(uri) : List.of(java.net.Proxy.NO_PROXY);
    }

    @Override
    public List<java.net.Proxy> select(URI uri) {
        String host = uri.getHost();
        if (proxy.isEmpty()) return fallback(uri, "no-rule");
        if (host == null) return fallback(uri, "no-host");
        if ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)) return fallback(uri, "local-target");
        for (Proxy item : proxy) {
            for (String rule : item.getHosts()) {
                if (!matches(host, rule)) continue;
                if (item.getProxies().isEmpty()) {
                    logSelection(uri, "hit", host, rule, item.getName(), 0);
                    return fallback(uri, "empty-proxy");
                }
                // 真正命中代理规则且存在可用代理：记录本轮已使用代理，并按需等待本机代理就绪。
                proxyUsed = true;
                awaitLocalProxyIfNeeded(item);
                logSelection(uri, "hit", host, rule, item.getName(), item.getProxies().size());
                return item.getProxies();
            }
        }
        return fallback(uri, "no-match");
    }

    /**
     * 仅当命中的代理指向本机端口时才等待其就绪：直连源、本地源、远程代理一律不进入。
     * 按端口去重，同一端口本轮最多评估一次；主线程直接跳过，避免卡 UI。
     */
    private void awaitLocalProxyIfNeeded(Proxy item) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return;
        int port = localProxyPort(item);
        if (port <= 0 || port == localProxyWaitedPort) return;
        localProxyWaitedPort = port;
        long deadline = System.currentTimeMillis() + LOCAL_PROXY_WAIT_MS;
        boolean ready = portOpen(port);
        while (!ready && System.currentTimeMillis() < deadline && !Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(LOCAL_PROXY_PROBE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            ready = portOpen(port);
        }
        SpiderDebug.log("proxy", "startup await port=%s result=%s", port, ready ? "ready" : "timeout");
    }

    /** 从已解析的代理地址中提取本机回环端口；非本机或非法地址返回 0。 */
    private static int localProxyPort(Proxy item) {
        for (java.net.Proxy p : item.getProxies()) {
            if (!(p.address() instanceof InetSocketAddress)) continue;
            InetSocketAddress address = (InetSocketAddress) p.address();
            String host = address.getHostString();
            if (("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))
                    && address.getPort() > 0 && address.getPort() <= 65535) return address.getPort();
        }
        return 0;
    }

    private static boolean portOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), LOCAL_PROBE_TIMEOUT_MS);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private List<java.net.Proxy> fallback(URI uri, String reason) {
        List<java.net.Proxy> selected = fallback(uri);
        logFallback(uri, reason, selected.size());
        return selected;
    }

    private boolean matches(String host, String rule) {
        return "*".equals(rule) || Util.containOrMatch(host, rule);
    }

    @Override
    public void connectFailed(URI uri, SocketAddress socketAddress, IOException e) {
        logConnectFailed(uri, socketAddress, e);
        if (system != null) system.connectFailed(uri, socketAddress, e);
    }

    private void logSelection(URI uri, String reason, String host, String rule, String name, int count) {
        if (!SpiderDebug.isEnabled()) return;
        DebugEventLimiter.Decision decision = acquire("select", reason, uri, null);
        if (!decision.allowed()) return;
        SpiderDebug.log("proxy", "select hit uri=%s host=%s ruleHash=%s nameHash=%s proxyCount=%s suppressed=%s", OkHttpLogPolicy.displayUri(uri), OkHttpLogPolicy.displayHost(host), OkHttpLogPolicy.displayHost(rule), OkHttpLogPolicy.displayHost(name), count, decision.suppressedCount());
    }

    private void logFallback(URI uri, String reason, int count) {
        if (!SpiderDebug.isEnabled()) return;
        DebugEventLimiter.Decision decision = acquire("fallback", reason, uri, null);
        if (!decision.allowed()) return;
        SpiderDebug.log("proxy", "select fallback reason=%s uri=%s proxyCount=%s suppressed=%s", reason, OkHttpLogPolicy.displayUri(uri), count, decision.suppressedCount());
    }

    private void logConnectFailed(URI uri, SocketAddress address, IOException error) {
        if (!SpiderDebug.isEnabled()) return;
        String addressType = address == null ? "none" : address.getClass().getSimpleName();
        DebugEventLimiter.Decision decision = acquire("failure", addressType, uri, error);
        if (!decision.allowed()) return;
        SpiderDebug.log("proxy", "connectFailed uri=%s addressType=%s error=%s suppressed=%s", OkHttpLogPolicy.displayUri(uri), addressType, OkHttpLogPolicy.errorChain(error), decision.suppressedCount());
    }

    private DebugEventLimiter.Decision acquire(String event, String detail, URI uri, Throwable error) {
        String scheme = uri == null || uri.getScheme() == null ? "" : uri.getScheme();
        String host = uri == null || uri.getHost() == null ? "" : uri.getHost();
        String errorType = error == null ? "" : error.getClass().getName();
        String key = event + '|' + detail + '|' + scheme + '|' + host + '|' + errorType;
        long nowMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        return debugLogLimiter.acquire(key, nowMs, DEBUG_LOG_INTERVAL_MS);
    }
}
