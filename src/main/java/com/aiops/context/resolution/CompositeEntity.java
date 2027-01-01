package com.aiops.context.resolution;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Domain-agnostic two-tier entity envelope combining strict typed core fields
 * with flexible overflow context, calibrated confidence intervals, bi-temporal timestamps,
 * and speaker provenance.
 */
public record CompositeEntity<C>(
        String entityId,
        String domainType,
        EntityStatus status,
        C coreSchema,
        List<String> overflowContext,
        double confidence,
        double ciLow,
        double ciHigh,
        Instant assertedAt,
        Instant validFrom,
        Map<String, String> provenance
) {
    public enum EntityStatus {
        PROPOSED,
        FORKED_CANDIDATE,
        CONFIRMED,
        SUPERSEDED
    }

    public CompositeEntity {
        entityId = (entityId == null || entityId.isBlank()) ? UUID.randomUUID().toString() : entityId;
        Objects.requireNonNull(domainType, "domainType must not be null");
        status = (status == null) ? EntityStatus.PROPOSED : status;
        Objects.requireNonNull(coreSchema, "coreSchema must not be null");
        overflowContext = (overflowContext == null) ? List.of() : List.copyOf(overflowContext);
        confidence = clamp01(confidence);
        ciLow = clamp01(ciLow);
        ciHigh = Math.max(ciLow, clamp01(ciHigh));
        assertedAt = (assertedAt == null) ? Instant.now() : assertedAt;
        validFrom = (validFrom == null) ? assertedAt : validFrom;
        provenance = (provenance == null) ? Map.of() : Map.copyOf(provenance);
    }

    /**
     * Backward-compatible 9-argument constructor defaulting ciLow and ciHigh to confidence.
     */
    public CompositeEntity(
            String entityId,
            String domainType,
            EntityStatus status,
            C coreSchema,
            List<String> overflowContext,
            double confidence,
            Instant assertedAt,
            Instant validFrom,
            Map<String, String> provenance
    ) {
        this(
                entityId, domainType, status, coreSchema, overflowContext,
                confidence, confidence, confidence, assertedAt, validFrom, provenance
        );
    }

    public static <C> CompositeEntity<C> proposed(
            String domainType,
            C coreSchema,
            List<String> overflowContext,
            double confidence,
            Instant validFrom,
            Map<String, String> provenance
    ) {
        Instant now = Instant.now();
        return new CompositeEntity<>(
                UUID.randomUUID().toString(),
                domainType,
                EntityStatus.PROPOSED,
                coreSchema,
                overflowContext,
                confidence,
                confidence,
                confidence,
                now,
                validFrom != null ? validFrom : now,
                provenance
        );
    }

    public CompositeEntity<C> withStatus(EntityStatus nextStatus) {
        return new CompositeEntity<>(
                entityId, domainType, nextStatus, coreSchema,
                overflowContext, confidence, ciLow, ciHigh, assertedAt, validFrom, provenance
        );
    }

    public CompositeEntity<C> withConfidence(double nextConfidence) {
        double clamped = clamp01(nextConfidence);
        return new CompositeEntity<>(
                entityId, domainType, status, coreSchema,
                overflowContext, clamped, Math.min(ciLow, clamped), Math.max(ciHigh, clamped),
                assertedAt, validFrom, provenance
        );
    }

    public CompositeEntity<C> withCalibratedCi(double nextConfidence, double nextCiLow, double nextCiHigh) {
        return new CompositeEntity<>(
                entityId, domainType, status, coreSchema,
                overflowContext, nextConfidence, nextCiLow, nextCiHigh,
                assertedAt, validFrom, provenance
        );
    }

    public double ciWidth() {
        return Math.max(0.0, ciHigh - ciLow);
    }

    private static double clamp01(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    /**
     * Helper for DomainResolutionPlugin.merge(...) implementations to deduplicate
     * overflow constraints while preserving chronological insertion order.
     */
    public static List<String> mergeOverflow(List<String> existing, List<String> incoming) {
        Set<String> merged = new LinkedHashSet<>();
        if (existing != null) merged.addAll(existing);
        if (incoming != null) merged.addAll(incoming);
        return new ArrayList<>(merged);
    }

    public static Map<String, String> mergeProvenance(Map<String, String> existing, Map<String, String> incoming) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (existing != null) merged.putAll(existing);
        if (incoming != null) merged.putAll(incoming);
        return Map.copyOf(merged);
    }
}
