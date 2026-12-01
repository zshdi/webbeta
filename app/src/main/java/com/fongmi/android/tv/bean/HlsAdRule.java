package com.fongmi.android.tv.bean;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.utils.HlsManifestCleaner;
import com.google.gson.JsonElement;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.annotations.SerializedName;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.Collections;
import java.util.Collection;
import java.util.List;

public class HlsAdRule {

    @SerializedName("id")
    private String id;
    @SerializedName("name")
    private String name;
    @SerializedName("version")
    private int version;
    @SerializedName("enabledByDefault")
    private boolean enabledByDefault;
    @SerializedName("playlistHostSuffixes")
    private List<String> playlistHostSuffixes;
    @SerializedName("playlistHostRegex")
    private List<String> playlistHostRegex;
    @SerializedName("hostSuffixes")
    private List<String> hostSuffixes;
    @SerializedName("segmentUrlRegex")
    private List<String> segmentUrlRegex;
    @SerializedName("minDuration")
    private Double minDuration;
    @SerializedName("maxDuration")
    private Double maxDuration;
    @SerializedName("requireDiscontinuity")
    private boolean requireDiscontinuity;
    @SerializedName("requireCrossDomain")
    private boolean requireCrossDomain;
    @SerializedName("minimumSignals")
    private int minimumSignals;
    @SerializedName("enabled")
    private Boolean enabled;
    @SerializedName("blockMode")
    private boolean blockMode;
    @SerializedName("blockRequireDiscontinuity")
    private boolean blockRequireDiscontinuity;
    @SerializedName("blockMinSegments")
    private Integer blockMinSegments;
    @SerializedName("blockMaxSegments")
    private Integer blockMaxSegments;
    @SerializedName("blockMinDuration")
    private Double blockMinDuration;
    @SerializedName("blockMaxDuration")
    private Double blockMaxDuration;
    @SerializedName("blockDurationFingerprints")
    private List<Double> blockDurationFingerprints;
    @SerializedName("blockFingerprintTolerance")
    private Double blockFingerprintTolerance;
    @SerializedName("blockSkipFirst")
    private Boolean blockSkipFirst;
    @SerializedName("blockSkipLast")
    private Boolean blockSkipLast;
    @SerializedName("blockUrlRegex")
    private List<String> blockUrlRegex;
    @SerializedName("removalRatio")
    private Double removalRatio;
    @SerializedName("removalSeconds")
    private Double removalSeconds;

    public static List<HlsAdRule> arrayFrom(JsonElement element) {
        Type type = TypeToken.getParameterized(List.class, HlsAdRule.class).getType();
        List<HlsAdRule> items = App.gson().fromJson(element, type);
        return items == null ? Collections.emptyList() : items;
    }

    public String getId() {
        return id == null ? "" : id;
    }

    public void setId(String value) { this.id = value; }

    public String getName() { return name == null ? "" : name; }

    public void setName(String value) { this.name = value; }

    public int getVersion() { return version; }

    public void setVersion(int value) { this.version = value; }

    public boolean isEnabledByDefault() { return enabledByDefault; }

    public void setEnabledByDefault(boolean value) { this.enabledByDefault = value; }

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    public void setEnabled(boolean value) { this.enabled = value; }

    public void setPlaylistHostSuffixes(List<String> value) { this.playlistHostSuffixes = value; }

    public void setPlaylistHostRegex(List<String> value) { this.playlistHostRegex = value; }

    public void setSegmentUrlRegex(List<String> value) { this.segmentUrlRegex = value; }

    public void setBlockUrlRegex(List<String> value) { this.blockUrlRegex = value; }

    public void setBlockMode(boolean value) { this.blockMode = value; }

    public void setBlockRequireDiscontinuity(boolean value) { this.blockRequireDiscontinuity = value; }

    public void setBlockDurationFingerprints(List<Double> value) { this.blockDurationFingerprints = value; }

    public void setBlockFingerprintTolerance(Double value) { this.blockFingerprintTolerance = value; }

    public void setBlockMinSegments(Integer value) { this.blockMinSegments = value; }

    public void setBlockMaxSegments(Integer value) { this.blockMaxSegments = value; }

    public void setBlockMinDuration(Double value) { this.blockMinDuration = value; }

    public void setBlockMaxDuration(Double value) { this.blockMaxDuration = value; }

    public void setBlockSkipFirst(boolean value) { this.blockSkipFirst = value; }

    public void setBlockSkipLast(boolean value) { this.blockSkipLast = value; }

    public void setRemovalRatio(Double value) { this.removalRatio = value; }

    public void setRemovalSeconds(Double value) { this.removalSeconds = value; }

    /**
     * 导出为 hlsRules 可用的单条规则 JSON：只写有值的字段，数字/布尔保留原生类型。
     * 供规则详情「复制规则」使用，避免外部配置带上无意义字段。
     *
     * @param includeEnabledByDefault 仅内置规则包需要此字段（决定默认启用状态）；
     *                                手动/外部配置规则靠 {@code enabled} 即可，不带该字段。
     */
    public String exportJson(boolean includeEnabledByDefault) {
        JsonObject json = new JsonObject();
        put(json, "id", id);
        put(json, "name", name);
        json.addProperty("version", version);
        json.addProperty("enabled", isEnabled());
        if (includeEnabledByDefault) json.addProperty("enabledByDefault", enabledByDefault);
        putList(json, "playlistHostSuffixes", playlistHostSuffixes);
        putList(json, "playlistHostRegex", playlistHostRegex);
        putList(json, "hostSuffixes", hostSuffixes);
        putList(json, "segmentUrlRegex", segmentUrlRegex);
        putList(json, "blockUrlRegex", blockUrlRegex);
        json.addProperty("blockMode", blockMode);
        json.addProperty("blockRequireDiscontinuity", blockRequireDiscontinuity);
        if (blockSkipFirst != null) json.addProperty("blockSkipFirst", blockSkipFirst);
        if (blockSkipLast != null) json.addProperty("blockSkipLast", blockSkipLast);
        putNum(json, "blockMinSegments", blockMinSegments);
        putNum(json, "blockMaxSegments", blockMaxSegments);
        putNum(json, "blockMinDuration", blockMinDuration);
        putNum(json, "blockMaxDuration", blockMaxDuration);
        putList(json, "blockDurationFingerprints", blockDurationFingerprints);
        putNum(json, "blockFingerprintTolerance", blockFingerprintTolerance);
        putNum(json, "removalRatio", removalRatio);
        putNum(json, "removalSeconds", removalSeconds);
        return App.gson().toJson(json);
    }

    private static void put(JsonObject json, String key, String value) {
        if (value != null && !value.isEmpty()) json.addProperty(key, value);
    }

    private static void putNum(JsonObject json, String key, Number value) {
        if (value != null) json.add(key, new JsonPrimitive(value));
    }

    private static void putList(JsonObject json, String key, Collection<?> values) {
        if (values == null || values.isEmpty()) return;
        JsonArray array = new JsonArray();
        for (Object value : values) {
            if (value instanceof Number number) array.add(number);
            else array.add(String.valueOf(value));
        }
        json.add(key, array);
    }

    public HlsManifestCleaner.Rule compile() {
        if (getId().isEmpty()) throw new IllegalArgumentException("Missing HLS rule id");
        if (!validStrings(playlistHostSuffixes) && !validStrings(playlistHostRegex)) {
            throw new IllegalArgumentException("Missing playlist host scope");
        }
        if (hostSuffixes != null && !hostSuffixes.isEmpty() && !validStrings(hostSuffixes)) throw new IllegalArgumentException("Invalid segment host");
        if (segmentUrlRegex != null && segmentUrlRegex.stream().anyMatch(value -> value == null || value.isBlank())) {
            throw new IllegalArgumentException("Empty HLS regex");
        }
        if ((minDuration == null) != (maxDuration == null)) throw new IllegalArgumentException("Incomplete duration range");
        if (minDuration != null && (!Double.isFinite(minDuration) || !Double.isFinite(maxDuration)
                || minDuration < 0 || maxDuration < minDuration)) throw new IllegalArgumentException("Invalid duration range");
        if (removalRatio != null && (!Double.isFinite(removalRatio) || removalRatio <= 0 || removalRatio > 1)) {
            throw new IllegalArgumentException("Invalid removal ratio");
        }
        if (removalSeconds != null && (!Double.isFinite(removalSeconds) || removalSeconds <= 0)) {
            throw new IllegalArgumentException("Invalid removal seconds");
        }
        int signals = signalCount();
        if (!blockMode && signals == 0) throw new IllegalArgumentException("Invalid minimum signals");
        if (!blockMode && (minimumSignals <= 0 || minimumSignals > signals)) throw new IllegalArgumentException("Invalid minimum signals");
        HlsManifestCleaner.Rule.Builder builder = HlsManifestCleaner.Rule.builder()
                .id(getId())
                .playlistHostSuffixes(playlistHostSuffixes)
                .playlistHostPatterns(playlistHostRegex)
                .hostSuffixes(hostSuffixes)
                .segmentUrlPatterns(segmentUrlRegex)
                .requireDiscontinuity(requireDiscontinuity)
                .requireCrossDomain(requireCrossDomain)
                .minimumSignals(minimumSignals);
        if (minDuration != null && maxDuration != null) builder.durationRange(minDuration, maxDuration);
        if (removalRatio != null) builder.removalRatio(removalRatio);
        if (removalSeconds != null) builder.removalSeconds(removalSeconds);
        if (blockMode) configureBlock(builder);
        return builder.build();
    }

    private static final int MAX_BLOCK_SEGMENTS = 64;
    private static final double MAX_BLOCK_DURATION_SEC = 180;

    private void configureBlock(HlsManifestCleaner.Rule.Builder builder) {
        int minSegments = blockMinSegments == null ? 2 : blockMinSegments;
        int maxSegments = blockMaxSegments == null ? 12 : blockMaxSegments;
        if (minSegments < 1 || maxSegments < minSegments || maxSegments > MAX_BLOCK_SEGMENTS) {
            throw new IllegalArgumentException("Invalid block segment range");
        }
        double minSeconds = blockMinDuration == null ? 0 : blockMinDuration;
        double maxSeconds = blockMaxDuration == null ? MAX_BLOCK_DURATION_SEC : blockMaxDuration;
        if (!Double.isFinite(minSeconds) || !Double.isFinite(maxSeconds) || minSeconds < 0 || maxSeconds < minSeconds
                || maxSeconds > MAX_BLOCK_DURATION_SEC) {
            throw new IllegalArgumentException("Invalid block duration range");
        }
        double tolerance = blockFingerprintTolerance == null ? 0.5 : blockFingerprintTolerance;
        if (!Double.isFinite(tolerance) || tolerance < 0 || tolerance > MAX_BLOCK_DURATION_SEC) {
            throw new IllegalArgumentException("Invalid block fingerprint tolerance");
        }
        List<Double> fingerprints = blockDurationFingerprints == null ? List.of() : blockDurationFingerprints;
        for (double value : fingerprints) {
            if (!Double.isFinite(value) || value < 0 || value > MAX_BLOCK_DURATION_SEC) {
                throw new IllegalArgumentException("Invalid block fingerprint");
            }
        }
        builder.blockMode(true)
                .blockRequireDiscontinuity(blockRequireDiscontinuity)
                .blockSegmentRange(minSegments, maxSegments)
                .blockDurationRange(minSeconds, maxSeconds)
                .blockFingerprints(fingerprints)
                .blockFingerprintTolerance(tolerance)
                .blockSkipFirst(!Boolean.FALSE.equals(blockSkipFirst))
                .blockSkipLast(Boolean.TRUE.equals(blockSkipLast))
                .blockUrlPatterns(blockUrlRegex);
    }

    private int signalCount() {
        int count = 0;
        if (hostSuffixes != null && !hostSuffixes.isEmpty()) count++;
        if (segmentUrlRegex != null && !segmentUrlRegex.isEmpty()) count++;
        if (minDuration != null && maxDuration != null) count++;
        if (requireDiscontinuity) count++;
        if (requireCrossDomain) count++;
        return count;
    }

    private static boolean validStrings(List<String> values) {
        return values != null && !values.isEmpty() && values.stream().allMatch(value -> value != null && !value.isBlank());
    }
}
