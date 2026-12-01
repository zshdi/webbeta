package com.fongmi.android.tv.utils;

import java.net.URI;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Pure manifest-text cleaner. Network fetching and URI proxy rewriting stay outside this class. */
public final class HlsManifestCleaner {

    /** 单次清洗允许移除的最大分片比例；结构化清洗与 legacy 兜底共用，超过即视为误杀。 */
    public static final double MAX_REMOVAL_RATIO = 0.35;
    /** 单次清洗允许移除的最大分片总时长；结构化清洗与 legacy 兜底共用，超过即视为误杀。 */
    public static final double MAX_REMOVED_DURATION_SEC = 90;
    private static final int MAX_MANIFEST_CHARS = 2 * 1024 * 1024;
    private static final int MAX_MANIFEST_LINES = 20_000;
    private static final int MAX_REGEX_COUNT = 32;
    private static final int MAX_REGEX_LENGTH = 512;

    private HlsManifestCleaner() {}

    /**
     * Size guard shared by every HLS rewriting path. The legacy ad heuristics
     * ({@code HlsAdsParser}) are O(segments x prefixLength), so running them on a huge VOD
     * playlist (measured: a 10 MB YouTube playlist took ~13 s on the Exo loader thread)
     * stalls buffering past the 15 s media timeout. Anything above these bounds is passed
     * through untouched instead of being "cleaned".
     */
    public static boolean isTooLarge(String manifest) {
        return manifest != null
                && (manifest.length() > MAX_MANIFEST_CHARS || lineCount(manifest) > MAX_MANIFEST_LINES);
    }

    public static Result clean(String baseUrl, String manifest, List<Rule> rules) {
        if (manifest == null || rules == null || rules.isEmpty() || !manifest.trim().startsWith("#EXTM3U")) {
            return Result.unchanged(manifest);
        }
        if (isTooLarge(manifest)) return Result.fallback(manifest);
        if (manifest.contains("#EXT-X-BYTERANGE")) return Result.fallback(manifest);
        if (manifest.contains("#EXT-X-SKIP:") || manifest.contains("#EXT-X-PART:")
                || manifest.contains("#EXT-X-PRELOAD-HINT:")) return Result.fallback(manifest);
        try {
            List<Node> nodes = parse(manifest);
            int segmentCount = 0;
            int removedCount = 0;
            double mediaOffsetSec = 0;
            double removedDurationSec = 0;
            Map<String, Long> ruleCounts = new LinkedHashMap<>();
            List<RemovedSegment> removedSegments = new ArrayList<>();
            Map<Segment, Rule> blockMatched = matchBlocks(baseUrl, nodes, rules);
            for (Node node : nodes) {
                if (!(node instanceof Segment segment)) continue;
                segmentCount++;
                Rule matchedRule = blockMatched.get(segment);
                if (matchedRule == null) matchedRule = matchRule(baseUrl, segment, rules);
                if (matchedRule != null) {
                    segment.removed = true;
                    removedCount++;
                    removedDurationSec += segment.durationSec;
                    ruleCounts.merge(matchedRule.id, 1L, Long::sum);
                    URI resolved = URI.create(baseUrl).resolve(segment.uri);
                    String host = resolved.getHost() == null ? "" : resolved.getHost();
                    removedSegments.add(new RemovedSegment(host, matchedRule.id, mediaOffsetSec, segment.durationSec));
                }
                mediaOffsetSec += segment.durationSec;
            }
            if (removedCount == 0) return Result.unchanged(manifest);
            if (segmentCount == 0 || removedCount == segmentCount || (double) removedCount / segmentCount > MAX_REMOVAL_RATIO
                    || removedDurationSec > MAX_REMOVED_DURATION_SEC) {
                return Result.fallback(manifest);
            }
            int mediaSequenceIncrement = 0;
            int discontinuitySequenceIncrement = 0;
            if (!manifest.contains("#EXT-X-ENDLIST")) {
                boolean retainedSeen = false;
                for (Node node : nodes) {
                    if (!(node instanceof Segment segment)) continue;
                    if (segment.removed) {
                        if (retainedSeen) return Result.fallback(manifest);
                        mediaSequenceIncrement++;
                        if (segment.discontinuityBefore) discontinuitySequenceIncrement++;
                    } else {
                        retainedSeen = true;
                    }
                }
                if (mediaSequenceIncrement > 0 && !manifest.contains("#EXT-X-MEDIA-SEQUENCE:")) return Result.fallback(manifest);
                if (discontinuitySequenceIncrement > 0 && !manifest.contains("#EXT-X-DISCONTINUITY-SEQUENCE:")) return Result.fallback(manifest);
            }
            return new Result(render(nodes, manifest.endsWith("\n"), mediaSequenceIncrement, discontinuitySequenceIncrement),
                    true, false, removedCount, removedDurationSec, Collections.unmodifiableMap(ruleCounts),
                    Collections.unmodifiableList(removedSegments));
        } catch (RuntimeException e) {
            return Result.fallback(manifest);
        }
    }

    private static int lineCount(String value) {
        int count = 1;
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) == '\n') count++;
        return count;
    }

    private static List<Node> parse(String manifest) {
        String normalized = manifest.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        List<Node> nodes = new ArrayList<>();
        List<String> pending = new ArrayList<>();
        boolean discontinuityBefore = false;
        for (String line : lines) {
            if (line.isEmpty() && pending.isEmpty()) continue;
            String trimmed = line.trim();
            if (trimmed.equals("#EXT-X-DISCONTINUITY")) discontinuityBefore = true;
            if (trimmed.startsWith("#EXTINF:")) {
                flushPending(nodes, pending);
                pending.add(line);
                continue;
            }
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                if (hasExtInf(pending)) {
                    nodes.add(new Segment(new ArrayList<>(pending), line, duration(pending), discontinuityBefore));
                    pending.clear();
                    discontinuityBefore = false;
                } else {
                    flushPending(nodes, pending);
                    nodes.add(new Line(line));
                }
            } else {
                pending.add(line);
            }
        }
        flushPending(nodes, pending);
        return nodes;
    }

    private static double duration(List<String> lines) {
        for (String line : lines) {
            String value = line.trim();
            if (!value.startsWith("#EXTINF:")) continue;
            int comma = value.indexOf(',');
            String number = value.substring(8, comma < 0 ? value.length() : comma);
            return Double.parseDouble(number);
        }
        return 0;
    }

    private static boolean hasExtInf(List<String> lines) {
        for (String line : lines) if (line.trim().startsWith("#EXTINF:")) return true;
        return false;
    }

    private static void flushPending(List<Node> nodes, List<String> pending) {
        for (String line : pending) nodes.add(new Line(line));
        pending.clear();
    }

    /**
     * 按 #EXT-X-DISCONTINUITY 边界把分片分块，用配置化的块级规则整块删除。
     * 只有显式开启 blockMode 的规则参与；segment 级规则行为不变。
     */
    private static Map<Segment, Rule> matchBlocks(String baseUrl, List<Node> nodes, List<Rule> rules) {
        Map<Segment, Rule> matched = new HashMap<>();
        boolean anyBlockRule = false;
        for (Rule rule : rules) if (rule.blockMode) { anyBlockRule = true; break; }
        if (!anyBlockRule) return matched;
        URI base = URI.create(baseUrl);
        String baseHost = base.getHost() == null ? "" : base.getHost().toLowerCase(Locale.US);
        List<Block> blocks = splitBlocks(nodes);
        for (int i = 0; i < blocks.size(); i++) {
            Block block = blocks.get(i);
            for (Rule rule : rules) {
                if (!rule.blockMode || !inScope(rule, baseHost)) continue;
                if (rule.blockSkipFirst && i == 0) continue;
                if (rule.blockSkipLast && i == blocks.size() - 1) continue;
                if (!blockMatches(base, rule, block)) continue;
                for (Segment segment : block.segments) matched.put(segment, rule);
                break;
            }
        }
        return matched;
    }

    private static List<Block> splitBlocks(List<Node> nodes) {
        List<Block> blocks = new ArrayList<>();
        List<Segment> current = new ArrayList<>();
        double duration = 0;
        for (Node node : nodes) {
            if (!(node instanceof Segment segment)) continue;
            if (segment.discontinuityBefore && !current.isEmpty()) {
                blocks.add(new Block(current, duration));
                current = new ArrayList<>();
                duration = 0;
            }
            current.add(segment);
            duration += segment.durationSec;
        }
        if (!current.isEmpty()) blocks.add(new Block(current, duration));
        return blocks;
    }

    private static boolean blockMatches(URI base, Rule rule, Block block) {
        int size = block.segments.size();
        if (rule.hasBlockSegmentRange() && (size < rule.blockMinSegments || size > rule.blockMaxSegments)) return false;
        if (rule.hasBlockDurationRange() && (block.durationSec < rule.blockMinDuration || block.durationSec > rule.blockMaxDuration)) return false;
        if (!rule.blockFingerprints.isEmpty()) {
            boolean hit = false;
            for (double fingerprint : rule.blockFingerprints) {
                if (Math.abs(block.durationSec - fingerprint) <= rule.blockFingerprintTolerance) { hit = true; break; }
            }
            if (!hit) return false;
        }
        if (rule.blockRequireDiscontinuity && !block.startsWithDiscontinuity) return false;
        if (!rule.blockUrlPatterns.isEmpty()) {
            boolean hit = false;
            for (Segment segment : block.segments) {
                if (matchesPattern(base.resolve(segment.uri).toString(), rule.blockUrlPatterns)) { hit = true; break; }
            }
            if (!hit) return false;
        }
        return true;
    }

    private static boolean inScope(Rule rule, String baseHost) {
        boolean scopedBySuffix = !rule.playlistHostSuffixes.isEmpty() && matchesHost(baseHost, rule.playlistHostSuffixes);
        boolean scopedByPattern = !rule.playlistHostPatterns.isEmpty() && matchesPattern(baseHost, rule.playlistHostPatterns);
        if ((!rule.playlistHostSuffixes.isEmpty() || !rule.playlistHostPatterns.isEmpty()) && !scopedBySuffix && !scopedByPattern) return false;
        return true;
    }

    private static final class Block {
        final List<Segment> segments;
        final double durationSec;
        final boolean startsWithDiscontinuity;
        Block(List<Segment> segments, double durationSec) {
            this.segments = segments;
            this.durationSec = durationSec;
            this.startsWithDiscontinuity = !segments.isEmpty() && segments.get(0).discontinuityBefore;
        }
    }

    private static Rule matchRule(String baseUrl, Segment segment, List<Rule> rules) {
        URI base = URI.create(baseUrl);
        URI resolved = base.resolve(segment.uri);
        String url = resolved.toString();
        String host = resolved.getHost() == null ? "" : resolved.getHost().toLowerCase(Locale.US);
        String baseHost = base.getHost() == null ? "" : base.getHost().toLowerCase(Locale.US);
        for (Rule rule : rules) {
            if (rule.blockMode || !inScope(rule, baseHost)) continue;
            int signals = 0;
            if (matchesHost(host, rule.hostSuffixes)) signals++;
            if (matchesPattern(url, rule.segmentUrlPatterns)) signals++;
            if (rule.hasDurationRange() && segment.durationSec >= rule.minDuration && segment.durationSec <= rule.maxDuration) signals++;
            if (rule.requireDiscontinuity && segment.discontinuityBefore) signals++;
            if (rule.requireCrossDomain && !host.isEmpty() && !baseHost.isEmpty() && !host.equals(baseHost)) signals++;
            if (signals >= rule.minimumSignals) return rule;
        }
        return null;
    }

    private static boolean matchesHost(String host, List<String> suffixes) {
        for (String suffix : suffixes) {
            String value = suffix.toLowerCase(Locale.US);
            if (value.startsWith(".")) value = value.substring(1);
            if (value.isEmpty()) continue;
            if (host.equals(value) || host.endsWith("." + value)) return true;
        }
        return false;
    }

    private static boolean matchesPattern(String url, List<Pattern> patterns) {
        for (Pattern pattern : patterns) if (pattern.matcher(url).find()) return true;
        return false;
    }

    private static String render(List<Node> nodes, boolean trailingNewline, int mediaSequenceIncrement, int discontinuitySequenceIncrement) {
        StringBuilder output = new StringBuilder();
        for (int i = 0; i < nodes.size(); i++) {
            Node node = nodes.get(i);
            if (node instanceof Segment segment && segment.removed) continue;
            if (node instanceof Line line && isSegmentPrefix(line.value) && prefixesRemovedSegment(nodes, i)) continue;
            for (String line : node.lines()) {
                output.append(rewriteSequence(line, mediaSequenceIncrement, discontinuitySequenceIncrement)).append('\n');
            }
        }
        if (!trailingNewline && output.length() > 0) output.setLength(output.length() - 1);
        return output.toString();
    }

    private static String rewriteSequence(String line, int mediaIncrement, int discontinuityIncrement) {
        if (mediaIncrement > 0 && line.trim().startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
            return incrementTag(line, "#EXT-X-MEDIA-SEQUENCE:", mediaIncrement);
        }
        if (discontinuityIncrement > 0 && line.trim().startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
            return incrementTag(line, "#EXT-X-DISCONTINUITY-SEQUENCE:", discontinuityIncrement);
        }
        return line;
    }

    private static String incrementTag(String line, String tag, int increment) {
        String trimmed = line.trim();
        BigInteger value = new BigInteger(trimmed.substring(tag.length()).trim());
        if (value.signum() < 0 || value.bitLength() > 64) throw new IllegalArgumentException("Invalid HLS sequence");
        BigInteger updated = value.add(BigInteger.valueOf(increment));
        if (updated.bitLength() > 64) throw new IllegalArgumentException("HLS sequence overflow");
        return tag + updated;
    }

    private static boolean isSegmentPrefix(String line) {
        String value = line.trim();
        return value.equals("#EXT-X-DISCONTINUITY") || value.startsWith("#EXT-X-PROGRAM-DATE-TIME:");
    }

    private static boolean prefixesRemovedSegment(List<Node> nodes, int index) {
        for (int i = index + 1; i < nodes.size(); i++) {
            Node next = nodes.get(i);
            if (next instanceof Segment segment) return segment.removed;
            if (!(next instanceof Line line) || (!isSegmentPrefix(line.value) && !isTransparentStateTag(line.value))) return false;
        }
        return false;
    }

    private static boolean isTransparentStateTag(String line) {
        String value = line.trim();
        return value.startsWith("#EXT-X-KEY:") || value.startsWith("#EXT-X-MAP:");
    }

    private interface Node {
        List<String> lines();
    }

    private record Line(String value) implements Node {
        @Override public List<String> lines() { return List.of(value); }
    }

    private static final class Segment implements Node {
        private final List<String> leadingLines;
        private final String uri;
        private final double durationSec;
        private final boolean discontinuityBefore;
        private boolean removed;

        private Segment(List<String> leadingLines, String uri, double durationSec, boolean discontinuityBefore) {
            this.leadingLines = leadingLines;
            this.uri = uri;
            this.durationSec = durationSec;
            this.discontinuityBefore = discontinuityBefore;
        }

        @Override public List<String> lines() {
            List<String> lines = new ArrayList<>(leadingLines);
            lines.add(uri);
            return lines;
        }
    }

    public record RemovedSegment(String adDomain, String ruleId, double startSeconds, double durationSec) {}

    public record Result(String manifest, boolean changed, boolean fallback, int removedSegments,
                         double removedDurationSec, Map<String, Long> ruleCounts,
                         List<RemovedSegment> removedSegmentDetails) {
        private static Result unchanged(String manifest) {
            return new Result(manifest, false, false, 0, 0, Map.of(), List.of());
        }

        private static Result fallback(String manifest) {
            return new Result(manifest, false, true, 0, 0, Map.of(), List.of());
        }
    }

    public static final class Rule {
        private final String id;
        private final List<String> hostSuffixes;
        private final List<String> playlistHostSuffixes;
        private final List<Pattern> playlistHostPatterns;
        private final List<Pattern> segmentUrlPatterns;
        private final int minimumSignals;
        private final double minDuration;
        private final double maxDuration;
        private final boolean requireDiscontinuity;
        private final boolean requireCrossDomain;
        private final boolean blockMode;
        private final boolean blockRequireDiscontinuity;
        private final int blockMinSegments;
        private final int blockMaxSegments;
        private final double blockMinDuration;
        private final double blockMaxDuration;
        private final List<Double> blockFingerprints;
        private final double blockFingerprintTolerance;
        private final boolean blockSkipFirst;
        private final boolean blockSkipLast;
        private final List<Pattern> blockUrlPatterns;

        private Rule(Builder builder) {
            this.id = builder.id;
            this.hostSuffixes = List.copyOf(builder.hostSuffixes);
            this.playlistHostSuffixes = List.copyOf(builder.playlistHostSuffixes);
            this.playlistHostPatterns = compilePatterns(builder.playlistHostPatterns);
            this.segmentUrlPatterns = compilePatterns(builder.segmentUrlPatterns);
            this.minimumSignals = Math.max(1, builder.minimumSignals);
            this.minDuration = builder.minDuration;
            this.maxDuration = builder.maxDuration;
            this.requireDiscontinuity = builder.requireDiscontinuity;
            this.requireCrossDomain = builder.requireCrossDomain;
            this.blockMode = builder.blockMode;
            this.blockRequireDiscontinuity = builder.blockRequireDiscontinuity;
            this.blockMinSegments = builder.blockMinSegments;
            this.blockMaxSegments = builder.blockMaxSegments;
            this.blockMinDuration = builder.blockMinDuration;
            this.blockMaxDuration = builder.blockMaxDuration;
            this.blockFingerprints = List.copyOf(builder.blockFingerprints);
            this.blockFingerprintTolerance = builder.blockFingerprintTolerance;
            this.blockSkipFirst = builder.blockSkipFirst;
            this.blockSkipLast = builder.blockSkipLast;
            this.blockUrlPatterns = compilePatterns(builder.blockUrlPatterns);
        }

        private boolean hasDurationRange() { return !Double.isNaN(minDuration) && !Double.isNaN(maxDuration); }
        private boolean hasBlockSegmentRange() { return blockMinSegments > 0 && blockMaxSegments > 0; }
        private boolean hasBlockDurationRange() { return !Double.isNaN(blockMinDuration) && !Double.isNaN(blockMaxDuration); }

        private static boolean looksDangerous(String value) {
            return value.contains(".*.*") || value.contains(".+.+") || value.matches(".*\\([^)]*[+*][^)]*\\)[+*].*");
        }

        private static List<Pattern> compilePatterns(List<String> values) {
            if (values.size() > MAX_REGEX_COUNT) throw new IllegalArgumentException("Too many HLS regex patterns");
            List<Pattern> patterns = new ArrayList<>();
            for (String value : values) {
                if (value == null || value.length() > MAX_REGEX_LENGTH || looksDangerous(value)) {
                    throw new IllegalArgumentException("Unsafe HLS regex pattern");
                }
                patterns.add(Pattern.compile(value));
            }
            return Collections.unmodifiableList(patterns);
        }

        public static Builder builder() { return new Builder(); }

        public static final class Builder {
            private String id = "unnamed";
            private List<String> hostSuffixes = List.of();
            private List<String> playlistHostSuffixes = List.of();
            private List<String> playlistHostPatterns = List.of();
            private List<String> segmentUrlPatterns = List.of();
            private int minimumSignals = 1;
            private double minDuration = Double.NaN;
            private double maxDuration = Double.NaN;
            private boolean requireDiscontinuity;
            private boolean requireCrossDomain;
            private boolean blockMode;
            private boolean blockRequireDiscontinuity;
            private int blockMinSegments = -1;
            private int blockMaxSegments = -1;
            private double blockMinDuration = Double.NaN;
            private double blockMaxDuration = Double.NaN;
            private List<Double> blockFingerprints = List.of();
            private double blockFingerprintTolerance = 0.5;
            private boolean blockSkipFirst = true;
            private boolean blockSkipLast;
            private List<String> blockUrlPatterns = List.of();

            public Builder id(String value) { id = value == null || value.isBlank() ? "unnamed" : value; return this; }
            public Builder hostSuffixes(List<String> values) { hostSuffixes = values == null ? List.of() : values; return this; }
            public Builder playlistHostSuffixes(List<String> values) { playlistHostSuffixes = values == null ? List.of() : values; return this; }
            public Builder playlistHostPatterns(List<String> values) { playlistHostPatterns = values == null ? List.of() : values; return this; }
            public Builder segmentUrlPatterns(List<String> values) { segmentUrlPatterns = values == null ? List.of() : values; return this; }
            public Builder durationRange(double min, double max) { minDuration = min; maxDuration = max; return this; }
            public Builder requireDiscontinuity(boolean value) { requireDiscontinuity = value; return this; }
            public Builder requireCrossDomain(boolean value) { requireCrossDomain = value; return this; }
            public Builder minimumSignals(int value) { minimumSignals = value; return this; }
            public Builder blockMode(boolean value) { blockMode = value; return this; }
            public Builder blockRequireDiscontinuity(boolean value) { blockRequireDiscontinuity = value; return this; }
            public Builder blockSegmentRange(int min, int max) { blockMinSegments = min; blockMaxSegments = max; return this; }
            public Builder blockDurationRange(double min, double max) { blockMinDuration = min; blockMaxDuration = max; return this; }
            public Builder blockFingerprints(List<Double> values) { blockFingerprints = values == null ? List.of() : values; return this; }
            public Builder blockFingerprintTolerance(double value) { blockFingerprintTolerance = value; return this; }
            public Builder blockSkipFirst(boolean value) { blockSkipFirst = value; return this; }
            public Builder blockSkipLast(boolean value) { blockSkipLast = value; return this; }
            public Builder blockUrlPatterns(List<String> values) { blockUrlPatterns = values == null ? List.of() : values; return this; }
            public Rule build() { return new Rule(this); }
        }
    }
}
