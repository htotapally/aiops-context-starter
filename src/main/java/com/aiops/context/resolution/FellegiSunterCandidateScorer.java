package com.aiops.context.resolution;

import com.aiops.context.resolution.solr.SolrEntityIndexClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Probabilistic Fellegi-Sunter record-linkage scorer computing Bayesian log-odds
 * match weights across blocking keys, Apache Solr BM25/Levenshtein fuzzy similarity,
 * and temporal proximity, calibrated into posterior P(Match) in [0.0, 1.0].
 */
public class FellegiSunterCandidateScorer implements CandidateScorer {

    private static final Logger log = LoggerFactory.getLogger(FellegiSunterCandidateScorer.class);

    public record FeaturePrior(double m, double u) {
        public FeaturePrior {
            if (m <= 0.0 || m >= 1.0 || u <= 0.0 || u >= 1.0) {
                throw new IllegalArgumentException("m and u must be strictly in (0.0, 1.0)");
            }
        }

        public double agreementWeight() {
            return log2(m / u);
        }

        public double disagreementWeight() {
            return log2((1.0 - m) / (1.0 - u));
        }

        private static double log2(double val) {
            return Math.log(val) / Math.log(2.0);
        }
    }

    private final Map<String, FeaturePrior> keyPriors;
    private final FeaturePrior defaultKeyPrior;
    private final FeaturePrior solrFuzzyPrior;
    private final FeaturePrior temporalRecencyPrior;
    private final double priorLogOdds;
    private final SolrEntityIndexClient solrClient; // Optional

    public FellegiSunterCandidateScorer(
            Map<String, FeaturePrior> keyPriors,
            FeaturePrior defaultKeyPrior,
            FeaturePrior solrFuzzyPrior,
            FeaturePrior temporalRecencyPrior,
            double priorMatchProbability,
            SolrEntityIndexClient solrClient
    ) {
        this.keyPriors = Map.copyOf(keyPriors);
        this.defaultKeyPrior = defaultKeyPrior;
        this.solrFuzzyPrior = solrFuzzyPrior;
        this.temporalRecencyPrior = temporalRecencyPrior;
        double clampedPrior = Math.max(0.01, Math.min(0.99, priorMatchProbability));
        this.priorLogOdds = Math.log(clampedPrior / (1.0 - clampedPrior)) / Math.log(2.0);
        this.solrClient = solrClient;
    }

    /**
     * Domain-agnostic default priors:
     * - High-cardinality keys (e.g., primaryCity, destination): m=0.92, u=0.03 (+4.94 bits on match)
     * - Scope/session keys (e.g., routeScope): m=0.95, u=0.35 (+1.44 bits on match, gentle penalty on diff)
     * - Solr BM25 + Levenshtein ~1 fuzzy match: m=0.90, u=0.05 (+4.17 bits on fuzzy match)
     * - Temporal recency (<= 300s): m=0.85, u=0.25 (+1.77 bits)
     */
    public static FellegiSunterCandidateScorer withDefaultPriors(SolrEntityIndexClient solrClient) {
        Map<String, FeaturePrior> priors = new LinkedHashMap<>();
        priors.put("routeScope", new FeaturePrior(0.95, 0.35));
        priors.put("primaryCity", new FeaturePrior(0.92, 0.03));
        priors.put("primaryState", new FeaturePrior(0.90, 0.08));
        priors.put("destination", new FeaturePrior(0.92, 0.03));

        return new FellegiSunterCandidateScorer(
                priors,
                new FeaturePrior(0.88, 0.05),
                new FeaturePrior(0.90, 0.05),
                new FeaturePrior(0.85, 0.25),
                0.20, // Conservative 20% base prior before evidence accumulates
                solrClient
        );
    }

    @Override
    public <C> double score(
            CompositeEntity<C> existing,
            CompositeEntity<C> incoming,
            DomainResolutionPlugin<C> plugin
    ) {
        Map<String, Object> leftKeys = plugin.blockingKeys(existing.coreSchema());
        Map<String, Object> rightKeys = plugin.blockingKeys(incoming.coreSchema());

        double totalLogOdds = priorLogOdds;

        // 1. Per-key Fellegi-Sunter agreement / disagreement log-odds
        for (String key : leftKeys.keySet()) {
            if (!rightKeys.containsKey(key)) {
                continue;
            }
            FeaturePrior prior = keyPriors.getOrDefault(key, defaultKeyPrior);
            boolean agrees = Objects.equals(leftKeys.get(key), rightKeys.get(key));
            totalLogOdds += agrees ? prior.agreementWeight() : prior.disagreementWeight();
        }

        // 2. Optional Apache Solr BM25 + Levenshtein ~1 fuzzy evidence
        if (solrClient != null) {
            Map<String, Double> solrScores = solrClient.searchCandidateScores(
                    plugin.domainType(),
                    null,
                    rightKeys,
                    incoming.overflowContext(),
                    10
            );
            Double solrSim = solrScores.get(existing.entityId());
            if (solrSim != null) {
                if (solrSim >= 0.70) {
                    totalLogOdds += solrSim * solrFuzzyPrior.agreementWeight();
                } else {
                    totalLogOdds += (1.0 - solrSim) * solrFuzzyPrior.disagreementWeight();
                }
            }
        }

        // 3. Temporal proximity evidence (within 5-minute active conversational window)
        long secondsApart = Math.abs(
                Duration.between(existing.assertedAt(), incoming.assertedAt()).getSeconds()
        );
        totalLogOdds += (secondsApart <= 300)
                ? temporalRecencyPrior.agreementWeight()
                : temporalRecencyPrior.disagreementWeight();

        // Convert cumulative log-odds (base 2) to calibrated posterior probability [0.0, 1.0]
        double posterior = 1.0 / (1.0 + Math.pow(2.0, -totalLogOdds));

        if (log.isDebugEnabled()) {
            log.debug("Fellegi-Sunter linkage [{} vs {}]: totalLogOdds={}, posterior={}",
                    existing.entityId(), incoming.entityId(),
                    String.format("%.2f", totalLogOdds), String.format("%.4f", posterior));
        }
        return posterior;
    }
}
