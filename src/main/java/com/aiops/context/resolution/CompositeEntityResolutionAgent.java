package com.aiops.context.resolution;

import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.extraction.ExtractionResult;
import com.aiops.context.hitl.HitlPolicyFlyweight;
import com.aiops.context.hitl.HitlPolicyFlyweightFactory;
import com.aiops.context.memory.LongTermMemoryStore;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.memory.Mem0MemoryService.ScoredMemory;
import com.aiops.context.resolution.CompositeEntity.EntityStatus;
import com.aiops.context.resolution.DomainResolutionPlugin.ResolutionThresholds;
import com.aiops.context.resolution.solr.SolrEntityIndexClient;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Reusable domain-agnostic BlackboardAgent executing:
 * Extract -> Retrieve Active Candidates -> Score & Link/Fork -> Neuro-Symbolic Validate -> HITL Gate -> Lua CAS Commit.
 */
public class CompositeEntityResolutionAgent<C> implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(CompositeEntityResolutionAgent.class);

    public static final String EVENT_ENTITY_RESOLVED = "ENTITY_RESOLVED";
    public static final String EVENT_ENTITY_FORKED = "ENTITY_FORKED";
    public static final String EVENT_VALIDATION_ERROR = "VALIDATION_ERROR";
    public static final String EVENT_HITL_REQUIRED = "HITL_APPROVAL_REQUIRED";

    private final DomainResolutionPlugin<C> plugin;
    private final EntityExtractor<CompositeEntity<C>> extractor;
    private final CandidateScorer scorer;
    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;
    private final HitlPolicyFlyweightFactory hitlFactory;
    private final LongTermMemoryStore longTermMemoryStore;
    private final ObjectMapper objectMapper;
    private final SolrEntityIndexClient solrIndexClient;

    public CompositeEntityResolutionAgent(
            DomainResolutionPlugin<C> plugin,
            EntityExtractor<CompositeEntity<C>> extractor,
            CandidateScorer scorer,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            HitlPolicyFlyweightFactory hitlFactory,
            LongTermMemoryStore memoryService,
            ObjectMapper objectMapper
    ) {
        this(plugin, extractor, scorer, stateStore, streamBus, hitlFactory, memoryService, objectMapper, null);
    }

    public CompositeEntityResolutionAgent(
            DomainResolutionPlugin<C> plugin,
            EntityExtractor<CompositeEntity<C>> extractor,
            CandidateScorer scorer,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            HitlPolicyFlyweightFactory hitlFactory,
            LongTermMemoryStore memoryService,
            ObjectMapper objectMapper,
            SolrEntityIndexClient solrIndexClient
    ) {
        this.plugin = plugin;
        this.extractor = extractor;
        this.scorer = scorer;
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.hitlFactory = hitlFactory;
        this.longTermMemoryStore = memoryService;
        this.objectMapper = objectMapper;
        this.solrIndexClient = solrIndexClient;
    }


    @Override
    public String agentName() {
        return "composite-resolution-agent:" + plugin.domainType();
    }

    @Override
    public boolean supportsEventType(String eventType) {
        return "QUERY_PUBLISHED".equals(eventType) || "ENTITY_RESOLUTION_REQUESTED".equals(eventType);
    }

    public String domainType() {
        return plugin.domainType();
    }

    @Override
    public void onEvent(BlackboardEvent event) {
        BlackboardState state = stateStore.load(event.userId(), event.sessionId()).orElse(null);
        if (state == null) {
            return;
        }
        resolveTurn(state, event.traceparent(), false);
    }

    /**
     * Executes one full composite entity resolution cycle on the Blackboard.
     */
    public ResolutionOutcome<C> resolveTurn(
            BlackboardState state,
            String traceparent,
            boolean mutatingActionRequested
    ) {
        String traceId = state.slots().get("traceId") != null
                ? String.valueOf(state.slots().get("traceId"))
                : UUID.randomUUID().toString();

        List<ScoredMemory> memories = longTermMemoryStore != null
                ? longTermMemoryStore.searchMemoriesWithScores(state.userId(), state.query(), 5)
                : List.of();

        // 1. Multi-tier calibrated extraction (Deterministic -> Tool/Catalog -> Structured LLM)
        ExtractionResult<CompositeEntity<C>> extraction = extractor.extract(
                state.query(), memories, state.slots()
        );
        if (extraction.entities() == null) {
            log.debug("No {} entity extracted for session={}", plugin.domainType(), state.sessionId());
            return ResolutionOutcome.noEntity(state.sessionId());
        }

        CompositeEntity<C> incoming = extraction.entities()
                .withCalibratedCi(extraction.ciLow(), extraction.ciLow(), extraction.ciHigh());

        // 2. Load active (non-superseded) entities for this domain from Blackboard slots
        List<CompositeEntity<C>> activeEntities = loadActiveEntities(state);

        // 3. Score against active candidates and decide: AUTO-MERGE vs. FORK vs. NEW
        ResolutionThresholds thresholds = plugin.thresholds();
        Optional<ScoredMatch<C>> bestMatch = activeEntities.stream()
                .map(existing -> new ScoredMatch<>(existing, scorer.score(existing, incoming, plugin)))
                .max(Comparator.comparingDouble(ScoredMatch::score));

        CompositeEntity<C> resolvedCandidate;
        boolean forked = false;

        if (bestMatch.isPresent() && bestMatch.get().score() >= thresholds.autoMergeFloor()) {
            CompositeEntity<C> existing = bestMatch.get().entity();
            resolvedCandidate = plugin.merge(existing, incoming)
                    .withConfidence(Math.min(incoming.confidence(), bestMatch.get().score()));
        } else if (bestMatch.isPresent() && bestMatch.get().score() >= thresholds.forkFloor()) {
            forked = true;
            resolvedCandidate = incoming
                    .withStatus(EntityStatus.FORKED_CANDIDATE)
                    .withConfidence(bestMatch.get().score());
        } else {
            resolvedCandidate = incoming.withStatus(EntityStatus.PROPOSED);
        }

        // 4. Neuro-symbolic invariant validation before any state mutation
        List<String> violations = plugin.validator().validate(resolvedCandidate);
        if (!violations.isEmpty()) {
            log.warn("Invariant violations for session={} [{}]: {}",
                    state.sessionId(), plugin.domainType(), violations);
            streamBus.publish(BlackboardEvent.of(
                    state.sessionId(),
                    state.userId(),
                    EVENT_VALIDATION_ERROR,
                    agentName(),
                    traceparent,
                    Map.of(
                            "traceId", traceId,
                            "domainType", plugin.domainType(),
                            "entityId", resolvedCandidate.entityId(),
                            "violations", violations
                    )
            ));
            return ResolutionOutcome.validationFailed(state.sessionId(), resolvedCandidate, violations);
        }
        // 5. Evaluate GoF HitlPolicyFlyweight governance gate
        String policyKey = extraction.policyKey() != null
                ? extraction.policyKey()
                : plugin.defaultPolicyKey();
        HitlPolicyFlyweight policy = hitlFactory.getPolicy(policyKey);

        @SuppressWarnings("unchecked")
        Map<String, Double> evalScores = state.slots().get("evalScorecard") instanceof Map<?, ?> rawMap
                ? (Map<String, Double>) rawMap
                : Map.of();

        HitlPolicyFlyweight.GateDecision decision = policy.evaluate(
                new HitlPolicyFlyweight.ExtrinsicContext(
                        traceId, state.sessionId(), state.userId(), policyKey,
                        resolvedCandidate.confidence(), evalScores
                )
        );

        boolean pauseForHitl = extraction.ambiguous()
                || decision.pauseForHitl()
                || (mutatingActionRequested && resolvedCandidate.status() == EntityStatus.FORKED_CANDIDATE);

        String hitlReason = extraction.ambiguous()
                ? "Ambiguous entities detected: " + extraction.candidateLabels()
                : (decision.pauseForHitl()
                        ? decision.reason()
                        : "Mutating action requested on FORKED_CANDIDATE entity: " + resolvedCandidate.entityId());

        // 6. Atomic Lua CAS slot merge onto BlackboardStateStore
        String slotKey = entitiesSlotKey(plugin.domainType());
        CompositeEntity<C> matchedExisting = bestMatch.map(ScoredMatch::entity).orElse(null);
        boolean finalForked = forked;

        stateStore.mergeSlotWithRetry(
                state.userId(),
                state.sessionId(),
                agentName(),
                slotKey,
                resolvedCandidate,
                current -> {
                    List<CompositeEntity<C>> updated = new ArrayList<>(loadActiveEntities(current));
                    updated.removeIf(e -> e.entityId().equals(resolvedCandidate.entityId()));

                    if (finalForked && matchedExisting != null && matchedExisting.status() == EntityStatus.PROPOSED) {
                        updated.removeIf(e -> e.entityId().equals(matchedExisting.entityId()));
                        updated.add(matchedExisting.withStatus(EntityStatus.FORKED_CANDIDATE));
                    }
                    updated.add(resolvedCandidate);

                    Map<String, Object> mergedSlots = new LinkedHashMap<>(current.slots());
                    mergedSlots.put(slotKey, updated);
                    mergedSlots.put("entityConfidence", resolvedCandidate.confidence());
                    mergedSlots.put("hitlPolicyKey", policyKey);

                    String nextStatus = pauseForHitl ? "AWAITING_HITL" : current.status();
                    return new BlackboardState(
                            current.sessionId(), current.userId(), current.version(), nextStatus,
                            current.query(), mergedSlots, current.contributors(), Instant.now()
                    );
                }
        );

        if (solrIndexClient != null) {
            solrIndexClient.upsertEntity(
                    state.sessionId(),
                    resolvedCandidate,
                    plugin.blockingKeys(resolvedCandidate.coreSchema())
            );
        }

        // 7. Emit downstream Blackboard event
        if (pauseForHitl) {
            log.warn("CompositeEntityResolutionAgent paused session={} under [{}]: {}",
                    state.sessionId(), policyKey, hitlReason);
            streamBus.publish(BlackboardEvent.of(
                    state.sessionId(),
                    state.userId(),
                    EVENT_HITL_REQUIRED,
                    agentName(),
                    traceparent,
                    Map.of(
                            "traceId", traceId,
                            "domainType", plugin.domainType(),
                            "entityId", resolvedCandidate.entityId(),
                            "policyKey", policyKey,
                            "reason", hitlReason,
                            "candidates", extraction.candidateLabels(),
                            "approverRoles", decision.approverRoles()
                    )
            ));
        } else {
            String eventType = forked ? EVENT_ENTITY_FORKED : EVENT_ENTITY_RESOLVED;
            streamBus.publish(BlackboardEvent.of(
                    state.sessionId(),
                    state.userId(),
                    eventType,
                    agentName(),
                    traceparent,
                    Map.of(
                            "traceId", traceId,
                            "domainType", plugin.domainType(),
                            "entityId", resolvedCandidate.entityId(),
                            "status", resolvedCandidate.status().name(),
                            "confidence", resolvedCandidate.confidence()
                    )
            ));
        }

        return new ResolutionOutcome<>(
                state.sessionId(),
                resolvedCandidate,
                forked,
                pauseForHitl,
                List.of()
        );
    }

    public static String entitiesSlotKey(String domainType) {
        return "entities:" + domainType;
    }

    private List<CompositeEntity<C>> loadActiveEntities(BlackboardState state) {
        Object raw = state.slots().get(entitiesSlotKey(plugin.domainType()));
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        JavaType entityType = objectMapper.getTypeFactory()
                .constructParametricType(CompositeEntity.class, plugin.coreSchemaType());

        List<CompositeEntity<C>> result = new ArrayList<>(list.size());
        for (Object item : list) {
            CompositeEntity<C> entity = objectMapper.convertValue(item, entityType);
            if (entity.status() != EntityStatus.SUPERSEDED) {
                result.add(entity);
            }
        }
        return result;
    }

    private record ScoredMatch<C>(CompositeEntity<C> entity, double score) {}

    public record ResolutionOutcome<C>(
            String sessionId,
            CompositeEntity<C> entity,
            boolean forked,
            boolean hitlRequired,
            List<String> validationErrors
    ) {
        public static <C> ResolutionOutcome<C> noEntity(String sessionId) {
            return new ResolutionOutcome<>(sessionId, null, false, false, List.of());
        }

        public static <C> ResolutionOutcome<C> validationFailed(
                String sessionId,
                CompositeEntity<C> candidate,
                List<String> violations
        ) {
            return new ResolutionOutcome<>(sessionId, candidate, false, false, violations);
        }
    }
}
