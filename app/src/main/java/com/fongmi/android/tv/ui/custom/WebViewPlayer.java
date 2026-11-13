package com.fongmi.android.tv.ui.custom;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Color;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.HashMap;
import java.util.Map;

public final class WebViewPlayer extends WebView {

    private static final String PREFIX = "webview://";
    private static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String FULLSCREEN_JS = "(function(){if(window.__wvpOn)return;window.__wvpOn=1;var styled=[],target=null,dirty=true,forceAt=0;function vis(e){if(!e||!e.isConnected)return -1;var r=e.getBoundingClientRect(),v=e.ownerDocument.defaultView,s=v.getComputedStyle(e),w=Math.max(0,Math.min(r.right,v.innerWidth)-Math.max(r.left,0)),h=Math.max(0,Math.min(r.bottom,v.innerHeight)-Math.max(r.top,0));return w>0&&h>0&&s.display!=='none'&&s.visibility!=='hidden'&&Number(s.opacity||1)!==0?w*h:-1;}function eff(e,anc){var a=vis(e);if(a<=0)return -1;for(var i=0;i<anc.length;i++){var x=vis(anc[i]);if(x<=0)return -1;a=Math.min(a,x);}return a;}function walk(root,fn){fn(root);var es=root.querySelectorAll?root.querySelectorAll('*'):[];for(var i=0;i<es.length;i++)if(es[i].shadowRoot)walk(es[i].shadowRoot,fn);}function remember(e){for(var i=0;i<styled.length;i++)if(styled[i][0]===e)return;styled.push([e,e.getAttribute('style')]);}function restore(){for(var i=0;i<styled.length;i++){var e=styled[i][0];if(!e||!e.isConnected)continue;if(styled[i][1]===null)e.removeAttribute('style');else e.setAttribute('style',styled[i][1]);}styled=[];}function fill(e,isV){remember(e);var s=e.style;s.setProperty('position','fixed','important');s.setProperty('inset','0','important');s.setProperty('width','100vw','important');s.setProperty('height','100vh','important');s.setProperty('max-width','none','important');s.setProperty('max-height','none','important');s.setProperty('margin','0','important');s.setProperty('padding','0','important');s.setProperty('z-index','2147483647','important');s.setProperty('background','#000','important');s.setProperty('transform','none','important');if(isV){s.setProperty('display','block','important');s.setProperty('object-fit','contain','important');}}function isolate(chain){for(var c=0;c<chain.length;c++){var cur=chain[c];remember(cur);cur.style.setProperty('visibility','visible','important');cur.style.setProperty('opacity','1','important');var p=cur.parentElement;if(p){for(var k=0;k<p.children.length;k++){var sb=p.children[k];if(sb===cur)continue;remember(sb);sb.style.setProperty('visibility','hidden','important');sb.style.setProperty('opacity','0','important');sb.style.setProperty('pointer-events','none','important');}}}}function report(v){var p=!!(v&&!v.paused&&!v.ended);if(window.__wvpBridge&&window.__wvpBridge.onPlaying)window.__wvpBridge.onPlaying(p);}function apply(t){restore();isolate(t.chain);for(var i=0;i<t.chain.length;i++)fill(t.chain[i],t.chain[i]===t.element);if(document.documentElement){remember(document.documentElement);document.documentElement.style.setProperty('overflow','hidden','important');}if(document.body){remember(document.body);document.body.style.setProperty('overflow','hidden','important');}window.__fongmiPlaybackTarget={element:t.element,kind:'video'};}function find(){var best=null,ba=-1,hidden=null;function collect(doc,pre){if(!doc||!doc.documentElement)return;walk(doc.documentElement,function(root){var vs=root.querySelectorAll?root.querySelectorAll('video'):[];for(var i=0;i<vs.length;i++){var v=vs[i],chain=[],c=v;while(c){chain.unshift(c);c=c.parentElement;}chain=pre.concat(chain);if(!hidden)hidden={element:v,chain:chain};var a=eff(v,chain);if(a>ba){ba=a;best={element:v,chain:chain};}}var fs=root.querySelectorAll?root.querySelectorAll('iframe'):[];for(var j=0;j<fs.length;j++){try{var d=fs[j].contentDocument;if(d)collect(d,pre.concat([fs[j]]));}catch(e){}}});}collect(document,[]);return best||hidden;}function tick(){var now=Date.now();if(now>forceAt){dirty=true;forceAt=now+8000;}if(dirty){var t=find();if(t){var changed=!target||target.element!==t.element;target=t;apply(t);dirty=false;if(changed){try{var pr=t.element.play();if(pr&&pr.catch)pr.catch(function(){});}catch(e){}}}}if(target&&target.element&&target.element.isConnected)report(target.element);else{target=null;dirty=true;report(null);}}tick();setInterval(tick,500);if(window.MutationObserver){new MutationObserver(function(){dirty=true;}).observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['src','class','hidden']});}})()";
    private static final String TOGGLE_JS = "(function(){var t=window.__fongmiPlaybackTarget;if(!t||!t.element||!t.element.isConnected)return;var v=t.element;if(v.paused){var p=v.play();if(p&&p.catch)p.catch(function(){});}else{v.pause();}})()";

    public static final String TAG = "WebViewPlayerHolder";

    public interface OnPlayingChangedListener {
        void onPlayingChanged(boolean playing);
    }

    private ViewGroup host;
    private View covered;
    private View customView;
    private WebChromeClient.CustomViewCallback customCallback;
    private String clickScript;
    private boolean dismissed;
    private volatile boolean playing = true;
    private OnPlayingChangedListener playingListener;

    private final Object bridge = new Object() {
        @JavascriptInterface
        public void onPlaying(boolean value) {
            WebViewPlayer.this.post(() -> {
                if (playing == value) return;
                playing = value;
                if (playingListener != null) playingListener.onPlayingChanged(value);
            });
        }
    };

    private WebViewPlayer(Activity activity) {
        super(activity);
    }

    public boolean isPlaying() {
        return playing;
    }

    public void setOnPlayingChangedListener(OnPlayingChangedListener listener) {
        this.playingListener = listener;
    }

    public void togglePlay() {
        playing = !playing;
        if (playingListener != null) playingListener.onPlayingChanged(playing);
        evaluateJavascript(TOGGLE_JS, null);
    }

    public static boolean isWebViewUrl(String url) {
        return url != null && url.regionMatches(true, 0, PREFIX, 0, PREFIX.length());
    }

    public static void detach(Activity activity) {
        if (activity == null) return;
        View v = activity.getWindow().getDecorView().findViewWithTag(TAG);
        if (v instanceof WebViewPlayer) ((WebViewPlayer) v).dismiss();
    }

    public static WebViewPlayer attach(Activity activity, String realUrl, Map<String, String> headers, String click, View covered) {
        if (activity == null || covered == null || !isWebViewUrl(realUrl)) return null;
        String url = realUrl.substring(PREFIX.length()).trim();
        if (!url.regionMatches(true, 0, "http://", 0, 7) && !url.regionMatches(true, 0, "https://", 0, 8)) return null;
        detach(activity);
        ViewParent parent = covered.getParent();
        ViewGroup host = parent instanceof ViewGroup ? (ViewGroup) parent : null;
        if (host == null) {
            View content = activity.findViewById(android.R.id.content);
            host = content instanceof ViewGroup ? (ViewGroup) content : null;
        }
        if (host == null) return null;
        WebViewPlayer wv = new WebViewPlayer(activity);
        wv.setTag(TAG);
        wv.host = host;
        wv.covered = covered;
        wv.clickScript = click;
        wv.setFocusable(false);
        wv.setFocusableInTouchMode(false);
        wv.init();
        Map<String, String> extra = new HashMap<>();
        String ua = null;
        String cookie = null;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (k == null || v == null || v.isEmpty()) continue;
                if ("User-Agent".equalsIgnoreCase(k) || "ua".equalsIgnoreCase(k)) ua = v;
                else if ("Cookie".equalsIgnoreCase(k)) cookie = v;
                else extra.put(k, v);
            }
        }
        if (ua != null && !ua.isEmpty()) wv.getSettings().setUserAgentString(ua);
        if (cookie != null) CookieManager.getInstance().setCookie(url, cookie);
        int at = host.indexOfChild(covered);
        host.addView(wv, at >= 0 ? at + 1 : host.getChildCount(), new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        covered.setVisibility(INVISIBLE);
        wv.loadUrl(url, extra);
        return wv;
    }

    @SuppressLint("JavascriptInterface")
    private void init() {
        WebSettings s = getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setUserAgentString(DESKTOP_UA);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(this, true);
        setBackgroundColor(Color.BLACK);
        addJavascriptInterface(bridge, "__wvpBridge");
        setWebChromeClient(new Chrome());
        setWebViewClient(new Client());
    }

    private void hideCustom() {
        if (customView != null) {
            if (customView.getParent() instanceof ViewGroup) ((ViewGroup) customView.getParent()).removeView(customView);
            customView = null;
        }
        if (customCallback != null) {
            customCallback.onCustomViewHidden();
            customCallback = null;
        }
        setVisibility(VISIBLE);
    }

    public boolean dismiss() {
        if (dismissed) return true;
        dismissed = true;
        playingListener = null;
        hideCustom();
        stopLoading();
        if (covered != null) covered.setVisibility(VISIBLE);
        if (host != null) host.removeView(this);
        destroy();
        return true;
    }

    private final class Chrome extends WebChromeClient {
        @Override
        public void onShowCustomView(View view, WebChromeClient.CustomViewCallback callback) {
            if (customView != null || view == null) {
                if (callback != null) callback.onCustomViewHidden();
                return;
            }
            customView = view;
            customCallback = callback;
            if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
            int at = host.indexOfChild(WebViewPlayer.this);
            host.addView(view, at >= 0 ? at + 1 : host.getChildCount(), new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            view.setBackgroundColor(Color.BLACK);
            setVisibility(INVISIBLE);
        }

        @Override
        public void onHideCustomView() {
            hideCustom();
        }
    }

    private final class Client extends WebViewClient {
        @Override
        public void onPageFinished(WebView view, String url) {
            view.evaluateJavascript(FULLSCREEN_JS, null);
            if (clickScript != null && !clickScript.isEmpty()) view.evaluateJavascript(clickScript, null);
        }
    }
}
