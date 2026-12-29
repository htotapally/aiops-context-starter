package com.aiops.context.blackboard.agent;

import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.hitl.HitlPolicyFlyweight;
import com.aiops.context.hitl.HitlPolicyFlyweightFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

public class EvalFanoutBlackboardAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(EvalFanoutBlackboardAgent.class);
    private static final String AGENT_NAME = "eval-fanout-agent";
    private static final Set<String> SUPPORTED_TYPES = Set.of("RESPONSE_COMMITTED", "FINAL_ANSWER_READY");

    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;
    private final HitlPolicyFlyweightFactory hitlFactory;
    private final RestClient ragasClient;
    private final RestClient deepEvalClient;

    public EvalFanoutBlackboardAgent(
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            HitlPolicyFlyweightFactory hitlFactory,
            String ragasBaseUrl,
            String deepEvalBaseUrl
    ) {
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.hitlFactory = hitlFactory;
        this.ragasClient = RestClient.builder().baseUrl(ragasBaseUrl).build();
        this.deepEvalClient = RestClient.builder().baseUrl(deepEvalBaseUrl).build();
    }

    @Override
    public String agentName() {
        return AGENT_NAME;
    }

    @Override
    public boolean supportsEventType(String eventType) {
        return eventType != null && SUPPORTED_TYPES.contains(eventType);
    }

    @Override
    public void onEvent(BlackboardEvent event) {
        BlackboardState state = stateStore.load(event.userId(), event.sessionId()).orElse(null);
        if (state == null || state.slots().containsKey("evalScorecard")) {
            return;
        }

        String traceId = extractTraceId(event, state);
        String answer = String.valueOf(state.slots().getOrDefault("finalAnswer", ""));
        if (answer.isBlank()) {
            return;
        }

        @SuppressWarnings("unchecked")
        List<String> contexts = (List<String>) state.slots().getOrDefault("retrievedMemories", List.of());
        String groundTruth = state.slots().containsKey("groundTruth")
                ? String.valueOf(state.slots().get("groundTruth"))
                : null;

        // 1. Parallel fan-out to RAGAS (:8101) & DeepEval (:8102) on Java 21 Virtual Threads
        Map<String, Double> combinedScores = new LinkedHashMap<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<Map<String, Double>> ragasFuture = CompletableFuture.supplyAsync(
                    () -> invokeEvalContainer(ragasClient, traceId, state.query(), answer, contexts, groundTruth),
                    executor
            );
            CompletableFuture<Map<String, Double>> deepEvalFuture = CompletableFuture.supplyAsync(
                    () -> invokeEvalContainer(deepEvalClient, traceId, state.query(), answer, contexts, null),
                    executor
            );
            combinedScores.putAll(ragasFuture.join());
            combinedScores.putAll(deepEvalFuture.join());
        }

        // 2. Evaluate shared HITL Policy Flyweight against extrinsic trace scores
        String policyKey = String.valueOf(state.slots().getOrDefault("hitlPolicyKey", "DEFAULT_ADVISORY"));
        double entityConfidence = state.slots().get("entityConfidence") instanceof Number n ? n.doubleValue() : 1.0;

        HitlPolicyFlyweight policy = hitlFactory.getPolicy(policyKey);
        HitlPolicyFlyweight.GateDecision decision = policy.evaluate(
                new HitlPolicyFlyweight.ExtrinsicContext(
                        traceId, state.sessionId(), state.userId(), policyKey, entityConfidence, combinedScores
                )
        );

        Map<String, Object> scorecardSlot = Map.of(
                "traceId", traceId,
                "scores", combinedScores,
                "hitlPolicyKey", decision.policyKey(),
                "pauseForHitl", decision.pauseForHitl(),
                "hitlReason", decision.reason()
        );

        // 3. Atomic Lua CAS slot merge onto BlackboardStateStore
        stateStore.mergeSlotWithRetry(
                state.userId(),
                state.sessionId(),
                AGENT_NAME,
                "evalScorecard",
                scorecardSlot,
                s -> decision.pauseForHitl()
                        ? new BlackboardState(s.sessionId(), s.userId(), s.version(), "AWAITING_HITL",
                                s.query(), s.slots(), s.contributors(), Instant.now())
                        : s
        );

        // 4. Emit HITL approval event on Redis Stream if Flyweight gate paused execution
        if (decision.pauseForHitl()) {
            log.warn("HITL Flyweight [{}] paused session={} traceId={}: {}",
                    decision.policyKey(), state.sessionId(), traceId, decision.reason());
            streamBus.publish(BlackboardEvent.of(
                    state.sessionId(),
                    state.userId(),
                    "HITL_APPROVAL_REQUIRED",
                    AGENT_NAME,
                    event.traceparent(),
                    Map.of(
                            "traceId", traceId,
                            "policyKey", decision.policyKey(),
                            "reason", decision.reason(),
                            "approverRoles", decision.approverRoles()
                    )
            ));
        }
    }

    private Map<String, Double> invokeEvalContainer(
            RestClient client, String traceId, String question, String answer, List<String> contexts, String groundTruth
    ) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("trace_id", traceId);
            body.put("question", question);
            body.put("answer", answer);
            body.put("contexts", contexts);
            if (groundTruth != null && !groundTruth.isBlank()) {
                body.put("ground_truth", groundTruth);
            }
            Map<String, Object> resp = client.post()
                    .uri("/evaluate")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            if (resp == null || !(resp.get("scores") instanceof Map<?, ?> rawScores)) {
                return Map.of();
            }
            Map<String, Double> out = new LinkedHashMap<>();
            rawScores.forEach((k, v) -> {
                if (v instanceof Number n) {
                    out.put(String.valueOf(k), n.doubleValue());
                }
            });
            return out;
        } catch (Exception ex) {
            log.warn("Eval container call failed for traceId={}: {}", traceId, ex.getMessage());
            return Map.of();
        }
    }

    private String extractTraceId(BlackboardEvent event, BlackboardState state) {
        if (state.slots().get("traceId") != null) {
            return String.valueOf(state.slots().get("traceId"));
        }
        String tp = event.traceparent();
        if (tp != null && tp.split("-").length >= 2) {
            return tp.split("-")[1];
        }
        return UUID.randomUUID().toString();
    }
}
