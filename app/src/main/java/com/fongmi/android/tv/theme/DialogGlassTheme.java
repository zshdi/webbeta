package com.fongmi.android.tv.theme;

import android.graphics.Color;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;

import androidx.core.graphics.ColorUtils;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.utils.ResUtil;
import java.lang.reflect.Method;
import java.util.WeakHashMap;

/**
 * 设置/播放类玻璃弹窗的背景色与透明度覆盖。
 *
 * <p>这一族面板的背景是写死的三色紫蓝渐变（{@code shape_dialog_control_glass_panel}、
 * {@code shape_dialog_danmaku_sheet_glass_panel} 等），既不是 baseline 角色色、又带 alpha，
 * 所以 ThemeBinder 的「按 baseline 色反查角色」路径永远不会碰它们——用户改「主题色彩」
 * 时这些面板纹丝不动。本类提供独立于主题档案的第二条通道：按渐变 stop 的色值识别目标
 * drawable（与来源无关，布局 inflate 或代码 setBackgroundResource 都能命中），再用用户
 * 设置的颜色/透明度重建渐变，保留原有的圆角、描边与方向。
 *
 * <p>出厂默认由 {@link com.fongmi.android.tv.setting.Setting} 提供（黑底、100% 完全不透明）；
 * 用户在设置里选「默认紫蓝」（颜色 -1、透明度 -1）时本类短路不改动，回到编译期的静态渐变。
 */
public final class DialogGlassTheme {

    /** 去掉 alpha 后的基线色，与 drawable 里写死的渐变 stop 对应。 */
    private static final int[] BASE_COLORS = {
            Color.parseColor("#2F315E"),
            Color.parseColor("#282955"),
            Color.parseColor("#2A2955"), // shape_search_scope_popup 历史色值，避免漏网
            Color.parseColor("#303463"),
    };

    /** 玻璃面板顶部的白色高光层（shape_dialog_control_glass_scrim，
     *  #26FFFFFF → #00000000）。盖在纯黑背景上会让顶部泛灰、看起来像渐变，
     *  用户自定义底色时必须一并抹成全透明，才是真正的纯色。 */
    private static final int SCRIM_WHITE = 0x00FFFFFF;
    private static final int SCRIM_CLEAR = 0x00000000;

    /** 已重建的 view 及其应用的参数签名；WeakHashMap 避免持有 view 造成泄漏。 */
    private static final WeakHashMap<View, Long> APPLIED = new WeakHashMap<>();

    private DialogGlassTheme() {
    }

    /** 覆盖整棵 view 树；用于 BottomSheet 的内容根与 AlertDialog 的 decorView。 */
    public static void apply(View root) {
        if (root == null) return;
        int color = Setting.getDialogGlassColor();
        int alpha = Setting.getDialogGlassAlpha();
        if (color == -1 && alpha == -1) return;
        long sig = (((long) color) << 32) ^ (alpha & 0xFFFFFFFFL);
        walk(root, color, alpha, sig);
    }

    /** 设置变化时清空缓存，让下一次 apply 重新按新参数重建。这些 drawable 是共享的，
     *  重建后各 view 持有独立副本，因此失效只需清缓存，不必还原旧 drawable。 */
    public static void invalidate() {
        APPLIED.clear();
    }

    private static void walk(View view, int color, int alpha, long sig) {
        if (view == null) return;
        applyBackground(view, color, alpha, sig);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) walk(group.getChildAt(i), color, alpha, sig);
        }
    }

    private static void applyBackground(View view, int color, int alpha, long sig) {
        Drawable background = view.getBackground();
        if (!(background instanceof GradientDrawable shape)) return;
        int[] colors = shape.getColors();
        if (colors == null || colors.length < 2) return;
        Long applied = APPLIED.get(view);
        if (applied != null && applied == sig) return;
        if (isGlassGradient(colors)) {
            try {
                view.setBackground(rebuild(shape, colors, color, alpha));
                APPLIED.put(view, sig);
            } catch (Exception ignored) {
                // 某些 API 的 GradientDrawable 读取圆角/描边会抛异常，跳过该 view 保持原样，
                // 绝不让主题覆盖把打开弹窗变成崩溃。
            }
        } else if (isGlassScrim(colors)) {
            // 顶部白色高光层：抹成全透明，让下面的纯色背景完整显示，避免泛灰渐变感。
            try {
                view.setBackground(clearScrim(shape));
                APPLIED.put(view, sig);
            } catch (Exception ignored) {
                // 同上，兼容性异常时保留原 scrim。
            }
        }
    }

    /** 只命中 #26FFFFFF → #00000000 这层玻璃高光，正常运行期 getColors() 返回 2 个 stop。 */
    private static boolean isGlassScrim(int[] colors) {
        if (colors.length != 2) return false;
        int a = colors[0] & 0x00FFFFFF;
        int b = colors[1] & 0x00FFFFFF;
        return (a == SCRIM_WHITE && b == SCRIM_CLEAR) || (a == SCRIM_CLEAR && b == SCRIM_WHITE);
    }

    private static GradientDrawable clearScrim(GradientDrawable source) {
        GradientDrawable drawable = new GradientDrawable(source.getOrientation(),
                new int[]{Color.TRANSPARENT, Color.TRANSPARENT});
        applyCorners(source, drawable);
        return drawable;
    }

    private static boolean isGlassGradient(int[] colors) {
        for (int color : colors) if (!isBaseColor(color)) return false;
        return true;
    }

    private static boolean isBaseColor(int argb) {
        int rgb = argb & 0x00FFFFFF;
        // BASE_COLORS 由 Color.parseColor 得到，带 FF alpha；比较前必须同样抹掉 alpha，
        // 否则 0x00xxxxxx 永远不等于 0xFFxxxxxx，渐变永远识别不到、覆盖完全不生效。
        for (int base : BASE_COLORS) if (rgb == (base & 0x00FFFFFF)) return true;
        return false;
    }

    private static GradientDrawable rebuild(GradientDrawable source, int[] colors, int color, int alpha) {
        int[] rebuilt = new int[colors.length];
        for (int i = 0; i < colors.length; i++) {
            // 用户选色时三个 stop 统一换成该色，保留各自原始 alpha 形成轻微层次；
            // 未选色时原样保留。透明度一旦设置则覆盖所有 stop 的 alpha。
            rebuilt[i] = color == -1 ? colors[i] : (colors[i] & 0xFF000000) | (color & 0x00FFFFFF);
            if (alpha >= 0) {
                rebuilt[i] = ColorUtils.setAlphaComponent(rebuilt[i], Math.round(alpha * 255f / 100f));
            }
        }
        GradientDrawable drawable = new GradientDrawable(source.getOrientation(), rebuilt);
        applyCorners(source, drawable);
        drawable.setStroke(strokeWidth(source), strokeColor(source));
        return drawable;
    }

    /**
     * API 28 及以下 {@link GradientDrawable#getCornerRadii()} 在只设了统一 {@code android:radius}
     * （四角数组为 null）时会 {@code null.clone()} 抛 NPE。这里反射读取，读不到回退到单角半径。
     * 与 strokeWidth/strokeColor 的兼容处理同源。
     */
    private static void applyCorners(GradientDrawable source, GradientDrawable target) {
        float[] radii = null;
        try {
            Method m = GradientDrawable.class.getMethod("getCornerRadii");
            radii = (float[]) m.invoke(source);
        } catch (Exception ignored) {
            // 反射不可用走下面的单角半径回退
        }
        if (radii != null) target.setCornerRadii(radii);
        else target.setCornerRadius(source.getCornerRadius());
    }

    /**
     * GradientDrawable.getStrokeWidth()/getStrokeColor() 是 API 29 才公开的，
     * 项目 minSdk 24、CI 还用 API 28 平台编译，直接调用会编译不过且低版本运行时崩溃。
     * 这里反射读取；读不到时回退到玻璃 drawable 写死的 1dp / #66FFFFFF 描边，视觉不变。
     */
    private static int strokeWidth(GradientDrawable source) {
        try {
            Method m = GradientDrawable.class.getMethod("getStrokeWidth");
            return (int) m.invoke(source);
        } catch (Exception ignored) {
            return ResUtil.dp2px(1);
        }
    }

    private static int strokeColor(GradientDrawable source) {
        try {
            Method m = GradientDrawable.class.getMethod("getStrokeColor");
            Object result = m.invoke(source);
            if (result instanceof ColorStateList list) return list.getColorForState(new int[0], list.getDefaultColor());
        } catch (Exception ignored) {
            // 反射不可用则走下面的固定描边回退
        }
        return 0x66FFFFFF;
    }
}