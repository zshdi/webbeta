package com.fongmi.android.tv.theme;

import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;

import androidx.core.graphics.ColorUtils;

import com.fongmi.android.tv.setting.Setting;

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
 * <p>出厂默认由 {@link com.fongmi.android.tv.setting.Setting} 提供（黑底、80% 不透明度）；
 * 用户在设置里选「默认紫蓝」（颜色 -1、透明度 -1）时本类短路不改动，回到编译期的静态渐变。
 */
public final class DialogGlassTheme {

    /** 去掉 alpha 后的基线色，与 drawable 里写死的渐变 stop 对应。 */
    private static final int[] BASE_COLORS = {
            Color.parseColor("#2F315E"),
            Color.parseColor("#282955"),
            Color.parseColor("#303463"),
    };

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
        if (!isGlassGradient(colors)) return;
        view.setBackground(rebuild(shape, colors, color, alpha));
        APPLIED.put(view, sig);
    }

    private static boolean isGlassGradient(int[] colors) {
        for (int color : colors) if (!isBaseColor(color)) return false;
        return true;
    }

    private static boolean isBaseColor(int argb) {
        int rgb = argb & 0x00FFFFFF;
        for (int base : BASE_COLORS) if (rgb == base) return true;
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
        float[] radii = source.getCornerRadii();
        if (radii != null) drawable.setCornerRadii(radii);
        else drawable.setCornerRadius(source.getCornerRadius());
        drawable.setStroke(source.getStrokeWidth(), source.getStrokeColor());
        return drawable;
    }
}