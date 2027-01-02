package com.aiops.context.memory;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Sub-5ms pre-ingestion noise suppression gate for multi-user chat streams.
 * Filters low-salience conversational chatter and near-duplicate turns per channel
 * before writing to downstream Solr, Vector, or Knowledge Graph stores.
 */
public class SalienceNoiseFilter {

    public record FilterDecision(
            boolean accepted,
            String reason,
            double similarityScore,
            long latencyMicros
    ) {}

    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9\\s?]");

    private static final Set<String> STOP_PHRASES = Set.of(
            "ok", "okay", "k", "kk", "thanks", "thank you", "thx", "ty",
            "brb", "bbl", "gtg", "afk", "lol", "lmao", "haha", "hehe",
            "nice", "cool", "great", "awesome", "sounds good", "got it",
            "makes sense", "for sure", "yep", "yeah", "yes", "no", "nope",
            "np", "no problem", "yw", "welcome", "ack", "roger", "copy",
            "ping", "pong", "hi", "hello", "hey", "yo", "sup", "morning",
            "good morning", "good night", "bye", "cya", "see ya", "1", "+1"
    );

    private static final Set<String> STOP_WORDS = Set.of(
            "a", "an", "the", "is", "are", "was", "were", "to", "of", "in",
            "on", "at", "for", "and", "or", "it", "this", "that", "i", "you", "we"
    );

    private final int windowSize;
    private final double duplicateThreshold;
    private final Map<String, Deque<Set<String>>> recentChannelTokens = new ConcurrentHashMap<>();

    public SalienceNoiseFilter() {
        this(15, 0.85);
    }

    public SalienceNoiseFilter(int windowSize, double duplicateThreshold) {
        this.windowSize = windowSize;
        this.duplicateThreshold = duplicateThreshold;
    }

    public FilterDecision evaluate(String channelId, String rawText) {
        long startNanos = System.nanoTime();

        if (rawText == null || rawText.isBlank()) {
            return new FilterDecision(false, "EMPTY_MESSAGE", 0.0, elapsedMicros(startNanos));
        }

        String normalized = NON_ALNUM.matcher(rawText.toLowerCase().trim())
                .replaceAll(" ")
                .replaceAll("\\s+", " ")
                .trim();

        if (normalized.isEmpty()) {
            return new FilterDecision(false, "NON_TEXT_NOISE", 0.0, elapsedMicros(startNanos));
        }

        if (STOP_PHRASES.contains(normalized)) {
            return new FilterDecision(false, "LOW_SALIENCE_CHATTER", 0.0, elapsedMicros(startNanos));
        }

        Set<String> contentTokens = Arrays.stream(normalized.split(" "))
                .filter(t -> t.length() > 1 && !STOP_WORDS.contains(t))
                .collect(Collectors.toSet());

        boolean hasQuestion = rawText.contains("?");
        if (contentTokens.isEmpty() || (contentTokens.size() < 2 && !hasQuestion)) {
            return new FilterDecision(false, "INSUFFICIENT_SIGNAL", 0.0, elapsedMicros(startNanos));
        }

        String key = (channelId == null || channelId.isBlank()) ? "default" : channelId;
        Deque<Set<String>> window = recentChannelTokens.computeIfAbsent(key, k -> new ArrayDeque<>());
        double maxSim = 0.0;

        synchronized (window) {
            for (Set<String> prior : window) {
                double sim = jaccard(contentTokens, prior);
                if (sim > maxSim) {
                    maxSim = sim;
                }
            }

            if (maxSim >= duplicateThreshold) {
                return new FilterDecision(false, "NEAR_DUPLICATE_TURN", maxSim, elapsedMicros(startNanos));
            }

            if (window.size() >= windowSize) {
                window.removeFirst();
            }
            window.addLast(contentTokens);
        }

        return new FilterDecision(true, "SALIENT_TURN", maxSim, elapsedMicros(startNanos));
    }

    public void clearChannel(String channelId) {
        if (channelId != null) {
            recentChannelTokens.remove(channelId);
        }
    }

    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        Set<String> intersection = new HashSet<>(a);
        intersection.retainAll(b);
        int unionSize = a.size() + b.size() - intersection.size();
        return unionSize == 0 ? 0.0 : (double) intersection.size() / unionSize;
    }

    private static long elapsedMicros(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000L;
    }
}
