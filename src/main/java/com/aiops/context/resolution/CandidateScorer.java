package com.aiops.context.resolution;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * Computes pairwise match confidence [0.0, 1.0] between an active Blackboard entity
 * and a newly extracted candidate. Can be backed by blocking-key overlap, vector
 * embeddings (Milvus), or probabilistic Fellegi-Sunter log-odds (Splink sidecar :8103).
 */
@FunctionalInterface
public interface CandidateScorer {

    <C> double score(
            CompositeEntity<C> existing,
            CompositeEntity<C> incoming,
            DomainResolutionPlugin<C> plugin
    );

    /**
     * Default lightweight scorer combining blocking-key Jaccard/exact agreement
     * with temporal proximity decay.
     */
    static CandidateScorer blockingAndTemporalDefault() {
        return new CandidateScorer() {
            @Override
            public <C> double score(
                    CompositeEntity<C> existing,
                    CompositeEntity<C> incoming,
                    DomainResolutionPlugin<C> plugin
            ) {
                Map<String, Object> leftKeys = plugin.blockingKeys(existing.coreSchema());
                Map<String, Object> rightKeys = plugin.blockingKeys(incoming.coreSchema());

                if (leftKeys.isEmpty() && rightKeys.isEmpty()) {
                    return 0.65; // Neutral gray-zone triggers safe FORKED_CANDIDATE
                }

                long sharedKeys = leftKeys.keySet().stream()
                        .filter(rightKeys::containsKey)
                        .count();
                if (sharedKeys == 0) {
                    return 0.0;
                }

                long exactMatches = leftKeys.keySet().stream()
                        .filter(rightKeys::containsKey)
                        .filter(k -> Objects.equals(leftKeys.get(k), rightKeys.get(k)))
                        .count();

                double keyScore = (double) exactMatches / Math.max(leftKeys.size(), rightKeys.size());

                long secondsApart = Math.abs(
                        Duration.between(existing.assertedAt(), incoming.assertedAt()).getSeconds()
                );
                double recencyBoost = secondsApart <= 300 ? 0.10 : 0.0;

                return Math.min(1.0, (0.90 * keyScore) + recencyBoost);
            }
        };
    }
}
