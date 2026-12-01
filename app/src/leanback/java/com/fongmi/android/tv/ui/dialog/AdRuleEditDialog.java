package com.fongmi.android.tv.ui.dialog;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.UserAdRuleStore;
import com.fongmi.android.tv.bean.UserAdRule;
import com.fongmi.android.tv.databinding.DialogAdRuleEditBinding;
import com.fongmi.android.tv.theme.WebHtvAlertDialogBuilder;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

public class AdRuleEditDialog extends BaseAlertDialog {

    private DialogAdRuleEditBinding binding;
    private UserAdRule rule;
    private Callback callback;

    public interface Callback {
        void onRuleSaved();
    }

    public static AdRuleEditDialog create(UserAdRule rule) {
        AdRuleEditDialog dialog = new AdRuleEditDialog();
        dialog.rule = rule;
        return dialog;
    }

    public void show(FragmentActivity activity, Callback callback) {
        this.callback = callback;
        show(activity.getSupportFragmentManager(), null);
    }

    @Override
    public void onAttach(@NonNull Context context) {
        super.onAttach(context);
    }

    @Override
    protected ViewBinding getBinding() {
        return binding = DialogAdRuleEditBinding.inflate(getLayoutInflater());
    }

    @Override
    protected MaterialAlertDialogBuilder getBuilder() {
        return new WebHtvAlertDialogBuilder(requireActivity(), R.style.ThemeOverlay_WebHTV_Dialog).setView(getBinding().getRoot());
    }

    @Override
    protected void initView() {
        boolean hls = rule != null && rule.isHlsRule();
        binding.ruleKindGroup.check(hls ? R.id.ruleKindHls : R.id.ruleKindWeb);
        applyKindVisibility(hls);
        binding.ruleKindGroup.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) return;
            applyKindVisibility(checkedId == R.id.ruleKindHls);
        });
        if (rule != null) {
            binding.name.setText(rule.getName());
            binding.hosts.setText(String.join("\n", rule.getHosts()));
            binding.regex.setText(String.join("\n", rule.getRegex()));
            binding.exclude.setText(String.join("\n", rule.getExclude()));
            binding.hlsName.setText(rule.getName());
            binding.playlistHosts.setText(String.join("\n", rule.getPlaylistHosts()));
            binding.playlistHostRegex.setText(String.join("\n", rule.getPlaylistHostRegex()));
            binding.hlsSegmentRegex.setText(String.join("\n", rule.getHlsSegmentRegex()));
            binding.blockMinSegments.setText(rule.getBlockMinSegments());
            binding.blockMaxSegments.setText(rule.getBlockMaxSegments());
            binding.blockMinDuration.setText(rule.getBlockMinDuration());
            binding.blockMaxDuration.setText(rule.getBlockMaxDuration());
            binding.blockDurationFingerprints.setText(rule.getBlockDurationFingerprints());
            binding.blockFingerprintTolerance.setText(rule.getBlockFingerprintTolerance());
            binding.removalRatio.setText(rule.getRemovalRatio());
            binding.removalSeconds.setText(rule.getRemovalSeconds());
            binding.blockRequireDiscontinuity.setChecked(rule.isBlockRequireDiscontinuity());
            binding.blockSkipFirst.setChecked(rule.isBlockSkipFirst());
            binding.blockSkipLast.setChecked(rule.isBlockSkipLast());
        }
    }

    private void applyKindVisibility(boolean hls) {
        binding.webFields.setVisibility(hls ? View.GONE : View.VISIBLE);
        binding.hlsFields.setVisibility(hls ? View.VISIBLE : View.GONE);
    }

    @Override
    protected void initEvent() {
        binding.confirm.setOnClickListener(v -> onConfirm());
        binding.cancel.setOnClickListener(v -> dismiss());
        wireTextDpadFocus(binding.name, null, binding.hosts);
        wireTextDpadFocus(binding.hosts, binding.name, binding.regex);
        wireTextDpadFocus(binding.regex, binding.hosts, binding.exclude);
        wireTextDpadFocus(binding.exclude, binding.regex, binding.confirm);
        wireTextDpadFocus(binding.hlsName, null, binding.playlistHosts);
        wireTextDpadFocus(binding.playlistHosts, binding.hlsName, binding.playlistHostRegex);
        wireTextDpadFocus(binding.playlistHostRegex, binding.playlistHosts, binding.hlsSegmentRegex);
        wireTextDpadFocus(binding.hlsSegmentRegex, binding.playlistHostRegex, binding.blockMinSegments);
        wireTextDpadFocus(binding.blockMinSegments, binding.hlsSegmentRegex, binding.blockMaxSegments);
        wireTextDpadFocus(binding.blockMaxSegments, binding.blockMinSegments, binding.blockMinDuration);
        wireTextDpadFocus(binding.blockMinDuration, binding.blockMaxSegments, binding.blockMaxDuration);
        wireTextDpadFocus(binding.blockMaxDuration, binding.blockMinDuration, binding.blockDurationFingerprints);
        wireTextDpadFocus(binding.blockDurationFingerprints, binding.blockMaxDuration, binding.blockFingerprintTolerance);
        wireTextDpadFocus(binding.blockFingerprintTolerance, binding.blockDurationFingerprints, binding.removalRatio);
        wireTextDpadFocus(binding.removalRatio, binding.blockFingerprintTolerance, binding.removalSeconds);
        wireTextDpadFocus(binding.removalSeconds, binding.removalRatio, binding.blockSkipFirst);
        wireDpadFocus(binding.blockSkipFirst, binding.removalSeconds, binding.blockSkipLast, null, null);
        wireDpadFocus(binding.blockSkipLast, binding.blockSkipFirst, binding.blockRequireDiscontinuity, null, null);
        wireDpadFocus(binding.blockRequireDiscontinuity, binding.blockSkipLast, binding.confirm, null, null);
        wireDpadFocus(binding.cancel, binding.exclude, null, null, binding.confirm);
        wireDpadFocus(binding.confirm, binding.exclude, null, binding.cancel, null);
    }

    private static void wireTextDpadFocus(EditText view, View up, View down) {
        if (view == null) return;
        view.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP && up != null) return requestFocus(up);
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && down != null) return requestFocus(down);
            return false;
        });
    }

    private static void wireDpadFocus(View view, View up, View down, View left, View right) {
        if (view == null) return;
        view.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP && up != null) return requestFocus(up);
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && down != null) return requestFocus(down);
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && left != null) return requestFocus(left);
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && right != null) return requestFocus(right);
            return false;
        });
    }

    private static boolean requestFocus(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE || !view.isEnabled()) return false;
        boolean focused = view.requestFocus();
        if (focused) view.post(() -> view.requestRectangleOnScreen(new Rect(0, 0, view.getWidth(), view.getHeight()), false));
        return focused;
    }

    private void onConfirm() {
        boolean hls = binding.ruleKindGroup.getCheckedButtonId() == R.id.ruleKindHls;
        String name = text(hls ? binding.hlsName : binding.name);
        if (name.isEmpty()) name = "手动规则_" + System.currentTimeMillis();

        UserAdRule target = rule != null ? rule : UserAdRule.createManual(name);
        target.setName(name);
        target.setRuleKind(hls ? UserAdRule.RULE_KIND_HLS : UserAdRule.RULE_KIND_WEB);

        if (!hls) {
            List<String> hosts = lines(binding.hosts);
            List<String> regex = lines(binding.regex);
            List<String> exclude = lines(binding.exclude);
            if (hosts.isEmpty() && regex.isEmpty() && exclude.isEmpty()) {
                Notify.show(R.string.ad_rule_empty_input);
                return;
            }
            String badRegex = firstInvalidRegex(regex, exclude);
            if (badRegex != null) {
                Notify.show(getString(R.string.ad_rule_invalid_regex, badRegex));
                return;
            }
            target.setHosts(hosts);
            target.setRegex(regex);
            target.setExclude(exclude);
            target.setPlaylistHosts(List.of());
            target.setPlaylistHostRegex(List.of());
            target.setHlsSegmentRegex(List.of());
            target.setBlockMinSegments("");
            target.setBlockMaxSegments("");
            target.setBlockMinDuration("");
            target.setBlockMaxDuration("");
            target.setBlockDurationFingerprints("");
            target.setBlockFingerprintTolerance("");
            target.setRemovalRatio("");
            target.setRemovalSeconds("");
            target.setBlockRequireDiscontinuity(true);
            target.setBlockSkipFirst(true);
            target.setBlockSkipLast(false);
        } else {
            List<String> playlistHosts = lines(binding.playlistHosts);
            List<String> playlistHostRegex = lines(binding.playlistHostRegex);
            List<String> hlsRegex = lines(binding.hlsSegmentRegex);
            if (playlistHosts.isEmpty() && playlistHostRegex.isEmpty()) {
                Notify.show(R.string.ad_rule_hls_host_required);
                return;
            }
            String badHostRegex = firstInvalidRegex(playlistHostRegex);
            if (badHostRegex != null) {
                Notify.show(getString(R.string.ad_rule_invalid_regex, badHostRegex));
                return;
            }
            String badRegex = firstInvalidRegex(hlsRegex);
            if (badRegex != null) {
                Notify.show(getString(R.string.ad_rule_invalid_regex, badRegex));
                return;
            }
            target.setPlaylistHosts(playlistHosts);
            target.setPlaylistHostRegex(playlistHostRegex);
            target.setHlsSegmentRegex(hlsRegex);
            target.setHosts(List.of());
            target.setRegex(List.of());
            target.setExclude(List.of());
            target.setBlockMinSegments(text(binding.blockMinSegments));
            target.setBlockMaxSegments(text(binding.blockMaxSegments));
            target.setBlockMinDuration(text(binding.blockMinDuration));
            target.setBlockMaxDuration(text(binding.blockMaxDuration));
            target.setBlockDurationFingerprints(text(binding.blockDurationFingerprints));
            target.setBlockFingerprintTolerance(text(binding.blockFingerprintTolerance));
            target.setRemovalRatio(text(binding.removalRatio));
            target.setRemovalSeconds(text(binding.removalSeconds));
            target.setBlockRequireDiscontinuity(binding.blockRequireDiscontinuity.isChecked());
            target.setBlockSkipFirst(binding.blockSkipFirst.isChecked());
            target.setBlockSkipLast(binding.blockSkipLast.isChecked());
            String error = validateHlsNumbers(target);
            if (error != null) {
                Notify.show(error);
                return;
            }
        }

        if (rule != null) UserAdRuleStore.update(target);
        else UserAdRuleStore.add(target);
        dismiss();
        if (callback != null) callback.onRuleSaved();
    }

    private String validateHlsNumbers(UserAdRule rule) {
        Integer minSeg = parsePositiveInt(rule.getBlockMinSegments());
        Integer maxSeg = parsePositiveInt(rule.getBlockMaxSegments());
        if (!rule.getBlockMinSegments().isEmpty() && minSeg == null) return getString(R.string.ad_rule_hls_invalid_number);
        if (!rule.getBlockMaxSegments().isEmpty() && maxSeg == null) return getString(R.string.ad_rule_hls_invalid_number);
        if (minSeg != null && maxSeg != null && maxSeg < minSeg) return getString(R.string.ad_rule_hls_invalid_range);
        Double minDur = parseNonNegativeDouble(rule.getBlockMinDuration());
        Double maxDur = parseNonNegativeDouble(rule.getBlockMaxDuration());
        if (!rule.getBlockMinDuration().isEmpty() && minDur == null) return getString(R.string.ad_rule_hls_invalid_number);
        if (!rule.getBlockMaxDuration().isEmpty() && maxDur == null) return getString(R.string.ad_rule_hls_invalid_number);
        if (minDur != null && maxDur != null && maxDur < minDur) return getString(R.string.ad_rule_hls_invalid_range);
        if (!validFingerprints(rule.getBlockDurationFingerprints())) return getString(R.string.ad_rule_hls_invalid_fingerprint);
        Double tol = parseNonNegativeDouble(rule.getBlockFingerprintTolerance());
        if (!rule.getBlockFingerprintTolerance().isEmpty() && tol == null) return getString(R.string.ad_rule_hls_invalid_number);
        Double ratio = parseNonNegativeDouble(rule.getRemovalRatio());
        if (!rule.getRemovalRatio().isEmpty() && (ratio == null || ratio <= 0 || ratio > 1)) {
            return getString(R.string.ad_rule_hls_invalid_ratio);
        }
        Double guardSeconds = parseNonNegativeDouble(rule.getRemovalSeconds());
        if (!rule.getRemovalSeconds().isEmpty() && (guardSeconds == null || guardSeconds <= 0)) {
            return getString(R.string.ad_rule_hls_invalid_number);
        }
        return null;
    }

    private static Integer parsePositiveInt(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double parseNonNegativeDouble(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        try {
            double parsed = Double.parseDouble(value.trim());
            return parsed >= 0 && Double.isFinite(parsed) ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean validFingerprints(String value) {
        if (value == null || value.trim().isEmpty()) return true;
        for (String part : value.split("[,，\\s]+")) {
            if (part.isEmpty()) continue;
            if (parseNonNegativeDouble(part) == null) return false;
        }
        return true;
    }

    private String text(android.widget.EditText view) {
        return view.getText() == null ? "" : view.getText().toString().trim();
    }

    private List<String> lines(android.widget.EditText view) {
        List<String> result = new ArrayList<>();
        for (String line : text(view).split("\\r?\\n")) {
            String value = line.trim();
            if (!value.isEmpty()) result.add(value);
        }
        return result;
    }

    private String firstInvalidRegex(List<String>... groups) {
        for (List<String> group : groups) {
            for (String pattern : group) {
                try {
                    java.util.regex.Pattern.compile(pattern);
                } catch (Throwable e) {
                    return pattern;
                }
            }
        }
        return null;
    }

    @Override
    public void onStart() {
        super.onStart();
        configureWindow();
    }

    private void configureWindow() {
        if (getDialog() == null || getDialog().getWindow() == null) return;
        Window window = getDialog().getWindow();
        WindowManager.LayoutParams params = window.getAttributes();
        boolean land = ResUtil.isLand(requireContext());
        int width = Math.min(Math.round(ResUtil.getScreenWidth(requireContext()) * (land ? 0.7f : 0.95f)), ResUtil.dp2px(640));
        params.width = Math.max(width, ResUtil.dp2px(320));
        params.height = Math.min(ResUtil.dp2px(680), Math.round(ResUtil.getScreenHeight(requireContext()) * 0.9f));
        params.gravity = Gravity.CENTER;
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.getDecorView().setPadding(0, 0, 0, 0);
        window.setAttributes(params);
        window.setLayout(params.width, params.height);
    }
}