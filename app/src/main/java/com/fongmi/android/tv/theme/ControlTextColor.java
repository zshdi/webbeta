package com.fongmi.android.tv.theme;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.fongmi.android.tv.setting.Setting;

/** 播放控制面板文字色的运行时应用：只影响带 sheetText 标签的 TextView。 */
public final class ControlTextColor {

    private static final String TAG = "sheetText";

    private ControlTextColor() {
    }

    /** 由两个 ControlDialog 在 initView 末尾调用；默认档（-1）不动，沿用 style 的纯白。 */
    public static void apply(View root) {
        int color = Setting.getControlTextColor();
        if (color == -1 || root == null) return;
        ColorStateList csl = build(color);
        walk(root, csl);
    }

    private static ColorStateList build(int color) {
        // 选中/激活态保留黑字反色（压在浅色高亮底上），禁用态半透明，其余用用户色。
        int disabled = (color & 0x00FFFFFF) | 0x73000000;
        int[][] states = new int[][]{
                {android.R.attr.state_activated},
                {android.R.attr.state_selected},
                {-android.R.attr.state_enabled},
                {}
        };
        int[] colors = new int[]{Color.BLACK, Color.BLACK, disabled, color};
        return new ColorStateList(states, colors);
    }

    private static void walk(View view, ColorStateList csl) {
        if (view instanceof TextView textView && isSheetText(view.getTag())) {
            textView.setTextColor(csl);
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) walk(group.getChildAt(i), csl);
        }
    }

    private static boolean isSheetText(Object tag) {
        if (!(tag instanceof String value)) return false;
        // 面板里倍速/列数按钮被业务布局显式赋了数字 tag，会覆盖 style 的 sheetText。
        if (TAG.equals(value)) return true;
        try {
            Double.parseDouble(value);
            return true;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }
}
