package com.aiops.context.resolution;

import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Layer-3 Blackboard aggregator that collects outcomes across all registered
 * DomainResolutionPlugin instances, computes joint calibrated CI bounds,
 * and commits a unified ResolutionSummaryReport to the Blackboard.
 */
public class MultiPluginResolutionSummaryAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(MultiPluginResolutionSummaryAgent.class);

    public static final String EVENT_RESOLUTION_SUMMARY_READY = "RESOLUTION_SUMMARY_READY";
    public static final String SUMMARY_SLOT_KEY = "resolutionSummaryReport";

    private static final Set<String> TRIGGER_EVENTS = Set.of(
            CompositeEntityResolutionAgent.EVENT_ENTITY_RESOLVED,
            CompositeEntityResolutionAgent.EVENT_ENTITY_FORKED,
            CompositeEntityResolutionAgent.EVENT_HITL_REQUIRED,
            CompositeEntityResolutionAgent.EVENT_VALIDATION_ERROR
    );

    private final List<String> registeredDomains;
    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;

    public MultiPluginResolutionSummaryAgent(
            List<DomainResolutionPlugin<?>> plugins,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus
    ) {
        this.registeredDomains = plugins.stream()
                .map(DomainResolutionPlugin::domainType)
                .distinct()
                .toList();
        this.stateStore = stateStore;
        this.streamBus = streamBus;
    }

    @Override
    public String agentName() {
        return "multi-plugin-resolution-summary-agent";
    }

    @Override
    public boolean supportsEventType(String eventType) {
        return TRIGGER_EVENTS.contains(eventType);
    }

    @Override
    public void onEvent(BlackboardEvent event) {
        BlackboardState state = stateStore.load(event.userId(), event.sessionId()).orElse(null);
        if (state == null) {
            return;
        }
        summarizeSession(state, event.traceparent());
    }

    @SuppressWarnings("unchecked")
    public ResolutionSummaryReport summarizeSession(BlackboardState state, String traceparent) {
        List<PluginDomainSummary> domainSummaries = new ArrayList<>();
        double minCiLow = 1.0;
        double sumConfidence = 0.0;
        double maxCiHigh = 0.0;
        int activePluginCount = 0;
        boolean anyHitlRequired = false;
        boolean anyForked = false;

        for (String domain : registeredDomains) {
            String slotKey = CompositeEntityResolutionAgent.entitiesSlotKey(domain);
            Object raw = state.slots().get(slotKey);
            if (!(raw instanceof List<?> items) || items.isEmpty()) {
                continue;
            }

            activePluginCount++;
            double domainMinCi = 1.0;
            double domainMaxCi = 0.0;
            double domainSum = 0.0;
            List<String> statuses = new ArrayList<>();

            for (Object item : items) {
                if (item instanceof Map<?, ?> map) {
                    double conf = toDouble(map.get("confidence"), 0.0);
                    double ciLow = toDouble(map.get("ciLow"), conf);
                    double ciHigh = toDouble(map.get("ciHigh"), conf);
                    String status = String.valueOf(map.get("status"));

                    domainMinCi = Math.min(domainMinCi, ciLow);
                    domainMaxCi = Math.max(domainMaxCi, ciHigh);
                    domainSum += conf;
                    statuses.add(status);

                    if ("FORKED_CANDIDATE".equals(status)) {
                        anyForked = true;
                    }
                }
            }

            double domainMean = domainSum / items.size();
            minCiLow = Math.min(minCiLow, domainMinCi);
            maxCiHigh = Math.max(maxCiHigh, domainMaxCi);
            sumConfidence += domainMean;

            domainSummaries.add(new PluginDomainSummary(
                    domain,
                    items.size(),
                    round(domainMean),
                    round(domainMinCi),
                    round(domainMaxCi),
                    List.copyOf(statuses)
            ));
        }

        if ("AWAITING_HITL".equals(state.status())) {
            anyHitlRequired = true;
        }

        double jointMeanConfidence = activePluginCount > 0 ? round(sumConfidence / activePluginCount) : 0.0;
        double jointCiLow = activePluginCount > 0 ? round(minCiLow) : 0.0;
        double jointCiHigh = activePluginCount > 0 ? round(maxCiHigh) : 0.0;
        boolean allPluginsReported = !registeredDomains.isEmpty() && activePluginCount == registeredDomains.size();

        ResolutionSummaryReport report = new ResolutionSummaryReport(
                state.sessionId(),
                state.userId(),
                registeredDomains,
                activePluginCount,
                allPluginsReported,
                jointMeanConfidence,
                jointCiLow,
                jointCiHigh,
                anyForked,
                anyHitlRequired,
                List.copyOf(domainSummaries),
                Instant.now()
        );

        stateStore.mergeSlotWithRetry(
                state.userId(),
                state.sessionId(),
                agentName(),
                SUMMARY_SLOT_KEY,
                report,
                current -> {
                    Map<String, Object> nextSlots = new LinkedHashMap<>(current.slots());
                    nextSlots.put(SUMMARY_SLOT_KEY, report);
                    return new BlackboardState(
                            current.sessionId(), current.userId(), current.version(), current.status(),
                            current.query(), nextSlots, current.contributors(), Instant.now()
                    );
                }
        );

        if (allPluginsReported) {
            String traceId = state.slots().get("traceId") != null
                    ? String.valueOf(state.slots().get("traceId"))
                    : UUID.randomUUID().toString();
            streamBus.publish(BlackboardEvent.of(
                    state.sessionId(),
                    state.userId(),
                    EVENT_RESOLUTION_SUMMARY_READY,
                    agentName(),
                    traceparent,
                    Map.of(
                            "traceId", traceId,
                            "activePlugins", activePluginCount,
                            "jointMeanConfidence", jointMeanConfidence,
                            "jointCiLow", jointCiLow,
                            "jointCiHigh", jointCiHigh,
                            "anyHitlRequired", anyHitlRequired
                    )
            ));
        }

        return report;
    }

    private static double toDouble(Object val, double fallback) {
        if (val instanceof Number n) return n.doubleValue();
        try {
            return val != null ? Double.parseDouble(String.valueOf(val)) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    public record PluginDomainSummary(
            String domainType,
            int entityCount,
            double meanConfidence,
            double ciLow,
            double ciHigh,
            List<String> entityStatuses
    ) {}

    public record ResolutionSummaryReport(
            String sessionId,
            String userId,
            List<String> registeredDomains,
            int reportingPluginCount,
            boolean complete,
            double jointMeanConfidence,
            double jointCiLow,
            double jointCiHigh,
            boolean anyForkedCandidates,
            boolean anyHitlRequired,
            List<PluginDomainSummary> perPluginBreakdown,
            Instant generatedAt
    ) {}
}
