package com.aiops.context.resolution;

import java.util.List;
import java.util.Map;

/**
 * Domain-specific plugin SPI. Implement this interface per domain (e.g., Trip, GeoRoute, Incident)
 * while reusing the rest of aiops-context-starter's Blackboard, Extractor, Validator, and HITL pipeline.
 */
public interface DomainResolutionPlugin<C> {

    /** Unique domain identifier (e.g., "travel.trip", "geo.route"). */
    String domainType();

    /** Strict core schema record type. */
    Class<C> coreSchemaType();

    /**
     * Extracts deterministic blocking keys (e.g., destination, region, normalized code)
     * used for candidate retrieval and pairwise scoring.
     */
    Map<String, Object> blockingKeys(C core);

    /**
     * Domain-specific merge reducer handling cumulative attribute enrichment
     * and non-monotonic belief revision (later validFrom / assertedAt supersedes earlier values).
     */
    CompositeEntity<C> merge(CompositeEntity<C> existing, CompositeEntity<C> incoming);

    /** Neuro-symbolic invariants enforced before committing state to the Blackboard. */
    default InvariantValidator<C> validator() {
        return InvariantValidator.noop();
    }

    /** Policy profile key resolved via HitlPolicyFlyweightFactory. */
    default String defaultPolicyKey() {
        return "DEFAULT_ADVISORY";
    }

    /** Thresholds governing auto-merge vs. entity forking vs. spawning a new entity. */
    default ResolutionThresholds thresholds() {
        return new ResolutionThresholds(0.85, 0.50);
    }

    record ResolutionThresholds(double autoMergeFloor, double forkFloor) {
        public ResolutionThresholds {
            if (forkFloor < 0.0 || autoMergeFloor > 1.0 || forkFloor > autoMergeFloor) {
                throw new IllegalArgumentException(
                        "Invalid thresholds: require 0.0 <= forkFloor <= autoMergeFloor <= 1.0"
                );
            }
        }
    }
}
