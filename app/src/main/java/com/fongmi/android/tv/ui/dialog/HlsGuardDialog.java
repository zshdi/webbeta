package com.fongmi.android.tv.ui.dialog;

import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.HlsGuardConfig;
import com.fongmi.android.tv.theme.WebHtvAlertDialogBuilder;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * HLS 去广告防误杀全局阈值设置弹窗（纯代码构建，双端共用）。
 * 规则级阈值优先；这里的默认值只在规则未单独填写时生效，同时用于内置 legacy 兜底。
 */
public class HlsGuardDialog extends BaseAlertDialog {

    public static HlsGuardDialog create() {
        return new HlsGuardDialog();
    }

    public void show(FragmentActivity activity) {
        show(activity.getSupportFragmentManager(), "hls-guard");
    }

    @Override
    protected ViewBinding getBinding() {
        return null;
    }

    @Override
    protected MaterialAlertDialogBuilder getBuilder() {
        return new WebHtvAlertDialogBuilder(requireActivity(), R.style.Theme_WebHTV_Dialog);
    }

    @NonNull
    @Override
    public android.app.Dialog onCreateDialog(@NonNull android.os.Bundle savedInstanceState) {
        LinearLayout root = new LinearLayout(requireContext());
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = ResUtil.dp2px(24);
        root.setPadding(pad, pad, pad, 0);

        EditText ratio = numberField("规则未单独设置时使用的默认删除比例（0~1，例如 0.35）",
                String.valueOf(HlsGuardConfig.getRemovalRatio()));
        EditText seconds = numberField("规则未单独设置时使用的默认删除秒数（例如 90）",
                String.valueOf(HlsGuardConfig.getRemovalSeconds()));
        root.addView(ratio);
        root.addView(seconds);

        MaterialAlertDialogBuilder builder = new WebHtvAlertDialogBuilder(requireActivity(), R.style.Theme_WebHTV_Dialog)
                .setTitle(R.string.ad_rule_hls_guard_title)
                .setView(root)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String ratioText = text(ratio);
                    String secondsText = text(seconds);
                    double ratioValue = parseOrNaN(ratioText);
                    double secondsValue = parseOrNaN(secondsText);
                    if (!ratioText.isEmpty() && (Double.isNaN(ratioValue) || ratioValue <= 0 || ratioValue > 1)) {
                        Notify.show(R.string.ad_rule_hls_invalid_ratio);
                        return;
                    }
                    if (!secondsText.isEmpty() && (Double.isNaN(secondsValue) || secondsValue <= 0)) {
                        Notify.show(R.string.ad_rule_hls_invalid_number);
                        return;
                    }
                    HlsGuardConfig.setRemovalRatio(ratioText.isEmpty() ? HlsGuardConfig.defaultRatio() : ratioValue);
                    HlsGuardConfig.setRemovalSeconds(secondsText.isEmpty() ? HlsGuardConfig.defaultSeconds() : secondsValue);
                    Notify.show(R.string.ad_rule_hls_guard_saved);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.ad_rule_hls_guard_reset, (dialog, which) -> {
                    HlsGuardConfig.setRemovalRatio(HlsGuardConfig.defaultRatio());
                    HlsGuardConfig.setRemovalSeconds(HlsGuardConfig.defaultSeconds());
                    Notify.show(R.string.ad_rule_hls_guard_saved);
                });
        return builder.create();
    }

    private EditText numberField(String hint, String value) {
        EditText edit = new EditText(requireContext());
        edit.setHint(hint);
        edit.setText(value);
        edit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        edit.setSingleLine(true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = ResUtil.dp2px(12);
        edit.setLayoutParams(params);
        return edit;
    }

    private static String text(EditText view) {
        return view.getText() == null ? "" : view.getText().toString().trim();
    }

    private static double parseOrNaN(String value) {
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }
}