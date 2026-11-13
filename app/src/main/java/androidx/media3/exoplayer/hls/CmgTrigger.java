package androidx.media3.exoplayer.hls;

import android.net.Uri;

import java.util.Locale;

final class CmgTrigger {

    final String location;

    private CmgTrigger(String location) {
        this.location = location;
    }

    static CmgTrigger from(Uri uri) {
        if (uri == null || !uri.isHierarchical()) return null;
        String cmg = uri.getQueryParameter("cmg");
        String host = lower(uri.getHost());
        String path = lower(uri.getPath());
        boolean ysp = host != null && (host.equals("ysp.cctv.cn") || host.endsWith(".ysp.cctv.cn"))
                && path != null && path.endsWith(".m3u8");
        if (!"1".equals(cmg) && !ysp) return null;
        String pid = uri.getQueryParameter("pid");
        String loc = pid != null && !pid.isEmpty()
                ? "https://www.yangshipin.cn/tv/home?pid=" + Uri.encode(pid)
                : "https://www.yangshipin.cn/tv/home";
        return new CmgTrigger(loc);
    }

    private static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }
}
