package com.aiops.context.evals;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.lang.Nullable;

import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;

public class SemanticAssertionEvaluator {

    private static final Logger log = LoggerFactory.getLogger(SemanticAssertionEvaluator.class);

    @Nullable
    private final EmbeddingModel embeddingModel;
    private final double semanticThreshold;
    private final boolean passOnSemanticMatch;

    public SemanticAssertionEvaluator(
            @Nullable EmbeddingModel embeddingModel,
            double semanticThreshold,
            boolean passOnSemanticMatch
    ) {
        this.embeddingModel = embeddingModel;
        this.semanticThreshold = semanticThreshold;
        this.passOnSemanticMatch = passOnSemanticMatch;
    }

    public EvalAssertion.Result evaluate(
            String actual,
            String canonicalExpected,
            String semanticReferencePhrase,
            List<String> knownAliases
    ) {
        // Tier A (Canonical Locale.ROOT) & Tier B (Alias)
        EvalAssertion.Result lexicalResult =
                EvalAssertion.assertContainsCanonical(actual, canonicalExpected, knownAliases);

        if (lexicalResult.passed()
                || lexicalResult.missCategory() == EvalAssertion.MissCategory.EMPTY_OR_ERROR) {
            return lexicalResult;
        }

        if (lexicalResult.missCategory() == EvalAssertion.MissCategory.MENTIONED_DIFFERENTLY) {
            return applySemanticPolicy(lexicalResult);
        }

        // If no EmbeddingModel or reference phrase is configured, return the lexical DID_NOT_MENTION result
        if (embeddingModel == null || semanticReferencePhrase == null || semanticReferencePhrase.isBlank()) {
            return lexicalResult;
        }

        // Tier C: Sentence-level embedding cosine similarity with graceful fallback
        List<String> chunks = splitIntoSentences(actual);
        if (chunks.isEmpty()) {
            return lexicalResult;
        }

        final float[] targetVec;
        final List<float[]> chunkVecs;
        try {
            targetVec = embeddingModel.embed(semanticReferencePhrase);
            chunkVecs = embeddingModel.embed(chunks);
        } catch (RuntimeException ex) {
            log.warn(
                    "EmbeddingModel call failed during semantic evaluation for '{}'; falling back to lexical result: {}",
                    canonicalExpected,
                    ex.getMessage()
            );
            Map<String, Object> fallbackMetadata = new LinkedHashMap<>();
            if (lexicalResult.traceMetadata() != null) {
                fallbackMetadata.putAll(lexicalResult.traceMetadata());
            }
            fallbackMetadata.put("semanticTierSkipped", true);
            fallbackMetadata.put("semanticFallbackReason", ex.getClass().getSimpleName() + ": " + ex.getMessage());

            return new EvalAssertion.Result(
                    lexicalResult.passed(),
                    lexicalResult.score(),
                    lexicalResult.missCategory(),
                    lexicalResult.failureReason() + " (semantic embedding fallback: " + ex.getClass().getSimpleName() + ")",
                    fallbackMetadata
            );
        }

        record ScoredChunk(String text, double similarity) {}

        ScoredChunk best = IntStream.range(0, Math.min(chunks.size(), chunkVecs.size()))
                .mapToObj(i -> new ScoredChunk(chunks.get(i), cosineSimilarity(targetVec, chunkVecs.get(i))))
                .max(Comparator.comparingDouble(ScoredChunk::similarity))
                .orElse(new ScoredChunk("", 0.0));

        if (best.similarity() >= semanticThreshold) {
            String reason = String.format(
                    Locale.ROOT,
                    "Mentioned differently (semantic similarity %.3f >= %.3f): matched '%s'",
                    best.similarity(), semanticThreshold, best.text()
            );
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("expectedCanonical", canonicalExpected);
            metadata.put("semanticReference", semanticReferencePhrase);
            metadata.put("cosineSimilarity", best.similarity());
            metadata.put("matchedSentence", best.text());
            metadata.put("matchTier", "SEMANTIC_EMBEDDING");
            metadata.put("missCategory", EvalAssertion.MissCategory.MENTIONED_DIFFERENTLY.name());
            metadata.put("failureReason", reason);

            return new EvalAssertion.Result(
                    passOnSemanticMatch,
                    best.similarity(),
                    EvalAssertion.MissCategory.MENTIONED_DIFFERENTLY,
                    reason,
                    metadata
            );
        }

        String reason = String.format(
                Locale.ROOT,
                "Did not mention '%s' (max semantic similarity %.3f < %.3f)",
                canonicalExpected, best.similarity(), semanticThreshold
        );
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("expectedCanonical", canonicalExpected);
        metadata.put("maxCosineSimilarity", best.similarity());
        metadata.put("closestSentence", best.text());
        metadata.put("missCategory", EvalAssertion.MissCategory.DID_NOT_MENTION.name());
        metadata.put("failureReason", reason);

        return new EvalAssertion.Result(
                false,
                0.0,
                EvalAssertion.MissCategory.DID_NOT_MENTION,
                reason,
                metadata
        );
    }

    private EvalAssertion.Result applySemanticPolicy(EvalAssertion.Result aliasResult) {
        if (!passOnSemanticMatch) {
            return aliasResult;
        }
        return new EvalAssertion.Result(
                true,
                1.0,
                aliasResult.missCategory(),
                aliasResult.failureReason(),
                aliasResult.traceMetadata()
        );
    }

    private static List<String> splitIntoSentences(String text) {
        return Arrays.stream(text.split("[.!?\\n]+"))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .toList();
    }

    public static double cosineSimilarity(float[] a, float[] b) {
        double dot = 0.0, normA = 0.0, normB = 0.0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        return (normA == 0.0 || normB == 0.0) ? 0.0 : dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }
}
