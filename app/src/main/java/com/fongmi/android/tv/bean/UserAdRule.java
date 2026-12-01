package com.fongmi.android.tv.bean;

import com.google.gson.annotations.SerializedName;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 用户自定义去广规则
 * 支持 AI 生成和手动添加
 */
public class UserAdRule {

    public static final String SOURCE_AI = "ai";
    public static final String SOURCE_MANUAL = "manual";
    public static final String SOURCE_INTERFACE_ADS = "interface_ads";
    public static final String SOURCE_INTERFACE_RULE = "interface_rule";

    public static final String RULE_KIND_WEB = "web";
    public static final String RULE_KIND_HLS = "hls";

    public static boolean isInterfaceSource(String source) {
        return SOURCE_INTERFACE_ADS.equals(source) || SOURCE_INTERFACE_RULE.equals(source);
    }

    @SerializedName("id")
    private String id;

    @SerializedName("name")
    private String name;

    @SerializedName("source")
    private String source; // "ai" / "manual"

    @SerializedName("hosts")
    private List<String> hosts;  // 广告域名片段（WebView 层拦截 + Sniffer 规则选择器）

    @SerializedName("regex")
    private List<String> regex;  // 广告 URL 正则（命中即广告，映射到 Rule.exclude）

    @SerializedName("exclude")
    private List<String> exclude;  // 正片保护正则（命中即正片，映射到 Rule.regex）

    @SerializedName("createdAt")
    private long createdAt;

    @SerializedName("siteKey")
    private String siteKey; // 可选，标记规则适用站点

    @SerializedName("sourceName")
    private String sourceName;

    @SerializedName("importedCandidateId")
    private String importedCandidateId;

    @SerializedName("enabled")
    private boolean enabled = true; // 默认 true

    /**
     * 规则用途：web = 本地 HTML / WebView URL 规则；hls = HLS 清单规则。
     * 老规则没有该字段，默认按 web 处理，保持历史行为。
     */
    @SerializedName("ruleKind")
    private String ruleKind = RULE_KIND_WEB;

    @SerializedName("playlistHosts")
    private List<String> playlistHosts;

    @SerializedName("playlistHostRegex")
    private List<String> playlistHostRegex;

    @SerializedName("hlsSegmentRegex")
    private List<String> hlsSegmentRegex;

    @SerializedName("blockMinSegments")
    private String blockMinSegments;

    @SerializedName("blockMaxSegments")
    private String blockMaxSegments;

    @SerializedName("blockMinDuration")
    private String blockMinDuration;

    @SerializedName("blockMaxDuration")
    private String blockMaxDuration;

    @SerializedName("blockDurationFingerprints")
    private String blockDurationFingerprints;

    @SerializedName("blockFingerprintTolerance")
    private String blockFingerprintTolerance;

    @SerializedName("blockRequireDiscontinuity")
    private boolean blockRequireDiscontinuity = true;

    @SerializedName("blockSkipFirst")
    private boolean blockSkipFirst = true;

    @SerializedName("blockSkipLast")
    private boolean blockSkipLast;

    @SerializedName("removalRatio")
    private String removalRatio;

    @SerializedName("removalSeconds")
    private String removalSeconds;

    public UserAdRule() {
        this.id = UUID.randomUUID().toString();
        this.createdAt = System.currentTimeMillis();
    }

    public static UserAdRule fromAiResult(AdDetectionResult result, String siteKey) {
        UserAdRule rule = new UserAdRule();
        rule.name = "AI生成_" + System.currentTimeMillis();
        rule.source = SOURCE_AI;
        rule.siteKey = siteKey;
        rule.hosts = new ArrayList<>(result.getHostsBlacklist());
        rule.regex = new ArrayList<>(result.getRegexPatterns());
        rule.exclude = new ArrayList<>(result.getExcludePatterns());
        return rule;
    }

    public static UserAdRule createManual(String name) {
        UserAdRule rule = new UserAdRule();
        rule.name = name;
        rule.source = SOURCE_MANUAL;
        rule.hosts = new ArrayList<>();
        rule.regex = new ArrayList<>();
        rule.exclude = new ArrayList<>();
        return rule;
    }

    public static UserAdRule fromImportedCandidate(ImportedAdRuleCandidate candidate) {
        return fromImportedCandidate(candidate, false);
    }

    public static UserAdRule fromImportedCandidate(ImportedAdRuleCandidate candidate, boolean enabled) {
        UserAdRule rule = new UserAdRule();
        rule.name = candidate.getName();
        rule.source = "ads".equals(candidate.getSourceType()) ? SOURCE_INTERFACE_ADS : SOURCE_INTERFACE_RULE;
        rule.sourceName = candidate.getSourceConfigName();
        rule.hosts = new ArrayList<>(candidate.getHosts());
        rule.regex = new ArrayList<>(candidate.getRegex());
        rule.exclude = new ArrayList<>(candidate.getExclude());
        rule.importedCandidateId = candidate.getId();
        rule.enabled = enabled;
        return rule;
    }

    /**
     * 转为 Rule bean，用于合并到 RuleConfig
     * 映射：hosts→Rule.hosts（规则选择器）
     *       regex（广告正则）→Rule.exclude（Sniffer 跳过）
     *       exclude（正片正则）→Rule.regex（Sniffer 采纳）
     */
    public Rule toRule() {
        return Rule.create(
                name,
                new ArrayList<>(getHosts()),      // hosts: 规则适用域
                new ArrayList<>(getExclude()),    // exclude(正片) → Rule.regex
                new ArrayList<>(getRegex())       // regex(广告) → Rule.exclude
        );
    }

    /**
     * 手动 HLS 规则转成配置规则结构，复用 HlsAdRule 的校验与 builder 装配。
     * 播放列表域名优先用 HLS 专用字段，未填时兼容使用普通 hosts。
     */
    public HlsAdRule toHlsAdRule() {
        HlsAdRule rule = new HlsAdRule();
        rule.setId("manual:" + getId());
        rule.setName(getName());
        rule.setVersion(1);
        rule.setEnabledByDefault(true);
        rule.setEnabled(true);
        List<String> scope = getPlaylistHosts().isEmpty() ? getHosts() : getPlaylistHosts();
        rule.setPlaylistHostSuffixes(new ArrayList<>(scope));
        rule.setPlaylistHostRegex(new ArrayList<>(getPlaylistHostRegex()));
        rule.setBlockUrlRegex(new ArrayList<>(getHlsSegmentRegex()));
        rule.setBlockMode(true);
        rule.setBlockRequireDiscontinuity(isBlockRequireDiscontinuity());
        rule.setBlockSkipFirst(isBlockSkipFirst());
        rule.setBlockSkipLast(isBlockSkipLast());
        rule.setBlockMinSegments(parseIntOrNull(getBlockMinSegments()));
        rule.setBlockMaxSegments(parseIntOrNull(getBlockMaxSegments()));
        rule.setBlockMinDuration(parseDoubleOrNull(getBlockMinDuration()));
        rule.setBlockMaxDuration(parseDoubleOrNull(getBlockMaxDuration()));
        rule.setBlockDurationFingerprints(parseDoubles(getBlockDurationFingerprints()));
        rule.setBlockFingerprintTolerance(parseDoubleOrNull(getBlockFingerprintTolerance()));
        rule.setRemovalRatio(parseDoubleOrNull(getRemovalRatio()));
        rule.setRemovalSeconds(parseDoubleOrNull(getRemovalSeconds()));
        return rule;
    }

    private static Integer parseIntOrNull(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        try { return Integer.valueOf(value.trim()); } catch (NumberFormatException e) { return null; }
    }

    private static Double parseDoubleOrNull(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        try { return Double.valueOf(value.trim()); } catch (NumberFormatException e) { return null; }
    }

    /** 逗号分隔的精确时长指纹，容错解析：跳过非法项，全部非法按空处理。 */
    private static List<Double> parseDoubles(String value) {
        List<Double> result = new ArrayList<>();
        if (value == null || value.trim().isEmpty()) return result;
        for (String part : value.split("[,，\\s]+")) {
            if (part.isEmpty()) continue;
            Double parsed = parseDoubleOrNull(part);
            if (parsed != null) result.add(parsed);
        }
        return result;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public List<String> getHosts() {
        return hosts == null ? Collections.emptyList() : hosts;
    }

    public void setHosts(List<String> hosts) {
        this.hosts = hosts;
    }

    public List<String> getRegex() {
        return regex == null ? Collections.emptyList() : regex;
    }

    public void setRegex(List<String> regex) {
        this.regex = regex;
    }

    public List<String> getExclude() {
        return exclude == null ? Collections.emptyList() : exclude;
    }

    public void setExclude(List<String> exclude) {
        this.exclude = exclude;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public String getSiteKey() {
        return siteKey;
    }

    public void setSiteKey(String siteKey) {
        this.siteKey = siteKey;
    }

    public String getSourceName() {
        return sourceName == null ? "" : sourceName;
    }

    public void setSourceName(String sourceName) {
        this.sourceName = sourceName;
    }

    public String getImportedCandidateId() {
        return importedCandidateId;
    }

    public void setImportedCandidateId(String importedCandidateId) {
        this.importedCandidateId = importedCandidateId;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getRuleKind() {
        return RULE_KIND_HLS.equals(ruleKind) ? RULE_KIND_HLS : RULE_KIND_WEB;
    }

    public void setRuleKind(String ruleKind) {
        this.ruleKind = ruleKind;
    }

    public boolean isHlsRule() {
        return RULE_KIND_HLS.equals(getRuleKind());
    }

    public List<String> getPlaylistHosts() { return playlistHosts == null ? Collections.emptyList() : playlistHosts; }
    public void setPlaylistHosts(List<String> playlistHosts) { this.playlistHosts = playlistHosts; }

    public List<String> getPlaylistHostRegex() { return playlistHostRegex == null ? Collections.emptyList() : playlistHostRegex; }
    public void setPlaylistHostRegex(List<String> playlistHostRegex) { this.playlistHostRegex = playlistHostRegex; }

    public List<String> getHlsSegmentRegex() { return hlsSegmentRegex == null ? Collections.emptyList() : hlsSegmentRegex; }
    public void setHlsSegmentRegex(List<String> hlsSegmentRegex) { this.hlsSegmentRegex = hlsSegmentRegex; }

    public String getBlockMinSegments() { return blockMinSegments == null ? "" : blockMinSegments; }
    public void setBlockMinSegments(String value) { this.blockMinSegments = value; }

    public String getBlockMaxSegments() { return blockMaxSegments == null ? "" : blockMaxSegments; }
    public void setBlockMaxSegments(String value) { this.blockMaxSegments = value; }

    public String getBlockMinDuration() { return blockMinDuration == null ? "" : blockMinDuration; }
    public void setBlockMinDuration(String value) { this.blockMinDuration = value; }

    public String getBlockMaxDuration() { return blockMaxDuration == null ? "" : blockMaxDuration; }
    public void setBlockMaxDuration(String value) { this.blockMaxDuration = value; }

    public String getBlockDurationFingerprints() { return blockDurationFingerprints == null ? "" : blockDurationFingerprints; }
    public void setBlockDurationFingerprints(String value) { this.blockDurationFingerprints = value; }

    public String getBlockFingerprintTolerance() { return blockFingerprintTolerance == null ? "" : blockFingerprintTolerance; }
    public void setBlockFingerprintTolerance(String value) { this.blockFingerprintTolerance = value; }

    public boolean isBlockRequireDiscontinuity() { return blockRequireDiscontinuity; }
    public void setBlockRequireDiscontinuity(boolean value) { this.blockRequireDiscontinuity = value; }

    public boolean isBlockSkipFirst() { return blockSkipFirst; }
    public void setBlockSkipFirst(boolean value) { this.blockSkipFirst = value; }

    public boolean isBlockSkipLast() { return blockSkipLast; }
    public void setBlockSkipLast(boolean value) { this.blockSkipLast = value; }

    public String getRemovalRatio() { return removalRatio == null ? "" : removalRatio; }
    public void setRemovalRatio(String value) { this.removalRatio = value; }

    public String getRemovalSeconds() { return removalSeconds == null ? "" : removalSeconds; }
    public void setRemovalSeconds(String value) { this.removalSeconds = value; }

    /**
     * 列表摘要：来源 · 域名 N · 广告规则 N · 白名单 N
     */
    public String getSummary() {
        String label = SOURCE_AI.equals(source) ? "AI 识别" : isInterfaceSource(source) ? "接口导入" : "手动添加";
        if (!getSourceName().isEmpty()) label += " · " + getSourceName();
        label += isHlsRule() ? " · HLS" : " · 网页";
        return label + " · 域名 " + getHosts().size() + " · 广告规则 " + getRegex().size() + " · 白名单 " + getExclude().size();
    }
}
