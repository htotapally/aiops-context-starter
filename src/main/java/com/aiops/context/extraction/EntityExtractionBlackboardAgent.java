package com.aiops.context.extraction;

import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.hitl.HitlPolicyFlyweight;
import com.aiops.context.hitl.HitlPolicyFlyweightFactory;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.memory.Mem0MemoryService.ScoredMemory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class EntityExtractionBlackboardAgent<T> implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(EntityExtractionBlackboardAgent.class);
    private static final String AGENT_NAME = "entity-extractor-agent";

    private final EntityExtractor<T> extractor;
    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;
    private final HitlPolicyFlyweightFactory hitlFactory;
    private final Mem0MemoryService memoryService;

    public EntityExtractionBlackboardAgent(
            EntityExtractor<T> extractor,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            HitlPolicyFlyweightFactory hitlFactory,
            Mem0MemoryService memoryService
    ) {
        this.extractor = extractor;
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.hitlFactory = hitlFactory;
        this.memoryService = memoryService;
    }

    @Override
    public String agentName() {
        return AGENT_NAME;
    }

    @Override
    public boolean supportsEventType(String eventType) {
        return "QUERY_PUBLISHED".equals(eventType);
    }

    @Override
    public void onEvent(BlackboardEvent event) {
        BlackboardState state = stateStore.load(event.userId(), event.sessionId()).orElse(null);
        if (state == null || state.slots().containsKey("extractionSummary")) {
            return;
        }

        List<ScoredMemory> memories = memoryService != null
                ? memoryService.searchMemoriesWithScores(event.userId(), state.query(), 5)
                : List.of();

        ExtractionResult<T> result = extractor.extract(state.query(), memories, state.slots());
        String policyKey = result.policyKey() != null ? result.policyKey() : "DEFAULT_ADVISORY";
        String traceId = state.slots().get("traceId") != null
                ? String.valueOf(state.slots().get("traceId"))
                : UUID.randomUUID().toString();

        // Evaluate shared HITL Policy Flyweight using calibrated ciLow as entityConfidence
        HitlPolicyFlyweight policy = hitlFactory.getPolicy(policyKey);
        HitlPolicyFlyweight.GateDecision decision = policy.evaluate(
                new HitlPolicyFlyweight.ExtrinsicContext(
                        traceId, state.sessionId(), state.userId(), policyKey, result.ciLow(), Map.of()
                )
        );

        boolean pauseForHitl = result.ambiguous() || decision.pauseForHitl();
        String hitlReason = result.ambiguous()
                ? "Ambiguous entities detected: " + result.candidateLabels()
                : decision.reason();

        Map<String, Object> extractionSummary = new LinkedHashMap<>();
        extractionSummary.put("entities", result.entities());
        extractionSummary.put("extractorWinner", result.extractorName());
        extractionSummary.put("confidence", result.confidence());
        extractionSummary.put("ciLow", result.ciLow());
        extractionSummary.put("ciHigh", result.ciHigh());
        extractionSummary.put("ambiguous", result.ambiguous());
        extractionSummary.put("candidateLabels", result.candidateLabels());
        extractionSummary.put("hitlPolicyKey", policyKey);
        extractionSummary.put("pauseForHitl", pauseForHitl);

        // Atomic Lua CAS slot merge onto BlackboardStateStore
        stateStore.mergeSlotWithRetry(
                state.userId(),
                state.sessionId(),
                AGENT_NAME,
                "extractionSummary",
                extractionSummary,
                s -> {
                    Map<String, Object> mergedSlots = new LinkedHashMap<>(s.slots());
                    mergedSlots.put("extractedEntities", result.entities());
                    mergedSlots.put("entityConfidence", result.ciLow());
                    mergedSlots.put("hitlPolicyKey", policyKey);
                    String nextStatus = pauseForHitl ? "AWAITING_HITL" : s.status();
                    return new BlackboardState(
                            s.sessionId(), s.userId(), s.version(), nextStatus,
                            s.query(), mergedSlots, s.contributors(), Instant.now()
                    );
                }
        );

        if (pauseForHitl) {
            log.warn("EntityExtractionBlackboardAgent paused session={} under [{}]: {}",
                    state.sessionId(), policyKey, hitlReason);
            streamBus.publish(BlackboardEvent.of(
                    state.sessionId(),
                    state.userId(),
                    "HITL_APPROVAL_REQUIRED",
                    AGENT_NAME,
                    event.traceparent(),
                    Map.of(
                            "traceId", traceId,
                            "policyKey", policyKey,
                            "reason", hitlReason,
                            "candidates", result.candidateLabels(),
                            "approverRoles", decision.approverRoles()
                    )
            ));
        } else {
            streamBus.publish(BlackboardEvent.of(
                    state.sessionId(),
                    state.userId(),
                    "ENTITIES_EXTRACTED",
                    AGENT_NAME,
                    event.traceparent(),
                    Map.of(
                            "traceId", traceId,
                            "extractorWinner", result.extractorName(),
                            "ciLow", result.ciLow()
                    )
            ));
        }
    }
}
