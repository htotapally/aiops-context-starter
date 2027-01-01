package com.aiops.context.blackboard.agent;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.hitl.HitlPolicyFlyweightFactory;

public class EvalFanoutBlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(EvalFanoutBlackboardAgent.class);

    private static final int MAX_ATTEMPTS = 3;
    private static final long INITIAL_BACKOFF_MS = 500L;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(240);

    private static final int FAILURE_THRESHOLD = 4;
    private static final long CIRCUIT_OPEN_DURATION_MS = 30_000L;
    private static final int CAS_MAX_RETRIES = 5;

    private final RestTemplate restTemplate;
    private final BlackboardStateStore stateStore;
    private final String ragasUrl;
    private final String deepevalUrl;

    private final Semaphore edgeJudgePermits = new Semaphore(1, true);
    private final CircuitBreakerState ragasCircuit = new CircuitBreakerState("ragas-eval-agent");
    private final CircuitBreakerState deepevalCircuit = new CircuitBreakerState("deepeval-agent");

    private final RedisStreamBlackboardBus streamBus;
    private final HitlPolicyFlyweightFactory policyFactory;

    public EvalFanoutBlackboardAgent(
            BlackboardStateStore stateStore,
            String ragasUrl,
            String deepevalUrl) {
        this(stateStore, null, new HitlPolicyFlyweightFactory(), ragasUrl, deepevalUrl);
    }


    public EvalFanoutBlackboardAgent(
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            HitlPolicyFlyweightFactory policyFactory,
            String ragasUrl,
            String deepevalUrl) {
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.policyFactory = policyFactory;
        this.ragasUrl = normalizeEvalUrl(ragasUrl);
        this.deepevalUrl = normalizeEvalUrl(deepevalUrl);
        this.restTemplate = buildHttp11RestTemplate();
    }

    private static String normalizeEvalUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return baseUrl;
        }
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        // If no path beyond http://host:port is provided, append /evaluate
        int schemeIdx = trimmed.indexOf("://");
        int pathIdx = trimmed.indexOf('/', schemeIdx >= 0 ? schemeIdx + 3 : 0);
        return (pathIdx < 0) ? trimmed + "/evaluate" : trimmed;
    }

    
    @SuppressWarnings("unchecked")
    public Map<String, Object> onEvent(BlackboardEvent event) {
        if (event == null || !supportsEventType(event.type())) {
            return Collections.emptyMap();
        }
        String userId = event.userId() != null ? event.userId() : "anonymous";
        String sessionId = event.sessionId();

        Map<String, Object> raw = new LinkedHashMap<>();
        if (event.payload() != null) {
            raw.putAll(event.payload());
        }
        if (sessionId != null && stateStore != null) {
            stateStore.load(userId, sessionId).ifPresent(state -> {
                raw.putIfAbsent("question", state.query());
                raw.putIfAbsent("query", state.query());
                raw.putIfAbsent("slots", state.slots());
            });
        }

        Map<String, Object> slots = raw.get("slots") instanceof Map<?, ?> s
                ? (Map<String, Object>) s
                : Collections.emptyMap();

        Object traceId = raw.getOrDefault("trace_id",
                raw.getOrDefault("traceId", slots.getOrDefault("traceId", sessionId)));
        Object question = raw.getOrDefault("question", raw.getOrDefault("query", ""));
        Object answer = raw.getOrDefault("answer",
                raw.getOrDefault("finalAnswer", slots.getOrDefault("finalAnswer", "")));

        Object rawContexts = raw.getOrDefault("contexts",
                raw.getOrDefault("retrievedMemories", slots.get("retrievedMemories")));
        java.util.List<String> contexts = new java.util.ArrayList<>();
        if (rawContexts instanceof java.util.Collection<?> col) {
            for (Object item : col) {
                if (item != null) contexts.add(item.toString());
            }
        } else if (rawContexts != null) {
            contexts.add(rawContexts.toString());
        }
        if (contexts.isEmpty() && !slots.isEmpty()) {
            contexts.add(slots.toString());
        }

        Map<String, Object> evalPayload = new LinkedHashMap<>();
        evalPayload.put("trace_id", String.valueOf(traceId));
        evalPayload.put("question", String.valueOf(question));
        evalPayload.put("answer", String.valueOf(answer));
        evalPayload.put("contexts", contexts);

        Object groundTruth = raw.getOrDefault("ground_truth",
                raw.getOrDefault("groundTruth", slots.get("groundTruth")));
        if (groundTruth != null) {
            evalPayload.put("ground_truth", String.valueOf(groundTruth));
        }

        return onResponseCommitted(userId, sessionId, evalPayload);
    }


    public BlackboardAgent asBlackboardAgent() {
        return new BlackboardAgent() {
            @Override
            public boolean supportsEventType(String eventType) {
                return EvalFanoutBlackboardAgent.this.supportsEventType(eventType);
            }

            @Override
            public void onEvent(BlackboardEvent event) {
                EvalFanoutBlackboardAgent.this.onEvent(event);
            }

			@Override
			public String agentName() {
				return "EvalFanoutBlackboardAgent";
			}
        };
    }


    public boolean supportsEventType(String eventType) {
        return "RESPONSE_COMMITTED".equals(eventType);
    }
	
    private static RestTemplate buildHttp11RestTemplate() {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(READ_TIMEOUT);
        return new RestTemplate(factory);
    }

    public Map<String, Object> onResponseCommitted(String userId, String sessionId, Map<String, Object> evalPayload) {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<Map<String, Object>> ragasFuture = CompletableFuture.supplyAsync(
                    () -> invokeEvalContainer("ragas", ragasUrl, evalPayload, ragasCircuit),
                    executor
            );
            CompletableFuture<Map<String, Object>> deepevalFuture = CompletableFuture.supplyAsync(
                    () -> invokeEvalContainer("deepeval", deepevalUrl, evalPayload, deepevalCircuit),
                    executor
            );

            CompletableFuture.allOf(ragasFuture, deepevalFuture).join();

            Map<String, Object> mergedScorecard = new LinkedHashMap<>();
            mergedScorecard.putAll(ragasFuture.join());
            mergedScorecard.putAll(deepevalFuture.join());

            if (!mergedScorecard.isEmpty() && stateStore != null && sessionId != null) {
                mergeScorecardViaCas(userId, sessionId, mergedScorecard);
            }
            return mergedScorecard;
        }
    }

    @SuppressWarnings("unchecked")
    private void mergeScorecardViaCas(String userId, String sessionId, Map<String, Object> newScores) {
        try {
            Map<String, Object> combinedScores = new LinkedHashMap<>();
            stateStore.load(userId, sessionId).ifPresent(existing -> {
                if (existing.slots().get("evalScorecard") instanceof Map<?, ?> scorecardMap) {
                    if (scorecardMap.get("scores") instanceof Map<?, ?> inner) {
                        combinedScores.putAll((Map<String, Object>) inner);
                    } else {
                        combinedScores.putAll((Map<String, Object>) scorecardMap);
                    }
                }
            });
            combinedScores.putAll(newScores);

            Map<String, Object> envelope = new LinkedHashMap<>(combinedScores);
            envelope.put("scores", combinedScores);

            stateStore.mergeSlotWithRetry(
                    userId,
                    sessionId,
                    "EvalFanoutBlackboardAgent",
                    "evalScorecard",
                    envelope,
                    UnaryOperator.identity()
            );
        } catch (Exception ex) {
            log.warn("[EvalFanout] Failed merging evalScorecard via Lua CAS for session={}: {}",
                    sessionId, ex.getMessage());
        }
    }

    private Map<String, Object> invokeEvalContainer(
            String providerName,
            String endpointUrl,
            Map<String, Object> payload,
            CircuitBreakerState circuit) {

        if (!circuit.allowRequest()) {
            log.warn("[EvalFanout] Circuit OPEN for {} ({}), skipping", providerName, endpointUrl);
            return Collections.emptyMap();
        }

        boolean permitAcquired = false;
        try {
            edgeJudgePermits.acquire();
            permitAcquired = true;

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(payload, headers);

            long backoffMs = INITIAL_BACKOFF_MS;

            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                try {
                    ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                            endpointUrl,
                            HttpMethod.POST,
                            entity,
                            new ParameterizedTypeReference<>() {}
                    );

                    Map<String, Object> body = response.getBody();
                    if (body != null && !body.isEmpty()) {
                        circuit.recordSuccess();
                        return normalizeMetricKeys(providerName, body);
                    }
                    log.warn("[EvalFanout] {} empty body on attempt {}/{}", providerName, attempt, MAX_ATTEMPTS);

                } catch (HttpClientErrorException ex) {
                    if (ex.getStatusCode().value() == 429 && attempt < MAX_ATTEMPTS) {
                        log.warn("[EvalFanout] {} hit 429 on attempt {}/{}", providerName, attempt, MAX_ATTEMPTS);
                    } else {
                        log.error("[EvalFanout] {} non-retryable 4xx ({}): {}", providerName, ex.getStatusCode(), ex.getMessage());
                        circuit.recordFailure();
                        return Collections.emptyMap();
                    }
                } catch (ResourceAccessException | HttpServerErrorException ex) {
                    log.warn("[EvalFanout] {} transient error on attempt {}/{}: {}",
                            providerName, attempt, MAX_ATTEMPTS, ex.getMessage());
                    if (attempt == MAX_ATTEMPTS) {
                        circuit.recordFailure();
                        return Collections.emptyMap();
                    }
                } catch (RestClientException ex) {
                    log.error("[EvalFanout] {} unexpected error: {}", providerName, ex.getMessage());
                    circuit.recordFailure();
                    return Collections.emptyMap();
                }

                long jitter = ThreadLocalRandom.current().nextLong(100L, 350L);
                Thread.sleep(backoffMs + jitter);
                backoffMs *= 2;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            log.warn("[EvalFanout] Interrupted waiting for permit ({})", providerName);
        } finally {
            if (permitAcquired) {
                edgeJudgePermits.release();
            }
        }

        circuit.recordFailure();
        return Collections.emptyMap();
    }

    private Map<String, Object> normalizeMetricKeys(String prefix, Map<String, Object> raw) {
        Object nested = raw.containsKey("scores") ? raw.get("scores") : raw.get("metrics");
        Map<?, ?> source = (nested instanceof Map<?, ?> m) ? m : raw;

        Map<String, Object> normalized = new LinkedHashMap<>();
        String expectedPrefix = prefix + "_";
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (entry.getKey() != null && (entry.getValue() instanceof Number || entry.getValue() instanceof Boolean)) {
                String key = entry.getKey().toString();
                String finalKey = key.startsWith(expectedPrefix) ? key : expectedPrefix + key;
                normalized.put(finalKey, entry.getValue());
            }
        }
        return normalized;
    }

    static final class CircuitBreakerState {
        private final String name;
        private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
        private final AtomicLong openUntilEpochMs = new AtomicLong(0L);

        CircuitBreakerState(String name) {
            this.name = name;
        }

        boolean allowRequest() {
            long openUntil = openUntilEpochMs.get();
            if (openUntil == 0L) {
                return true;
            }
            long now = System.currentTimeMillis();
            if (now >= openUntil) {
                return openUntilEpochMs.compareAndSet(openUntil, 0L);
            }
            return false;
        }

        void recordSuccess() {
            consecutiveFailures.set(0);
            openUntilEpochMs.set(0L);
        }

        void recordFailure() {
            int failures = consecutiveFailures.incrementAndGet();
            if (failures >= FAILURE_THRESHOLD) {
                long openUntil = System.currentTimeMillis() + CIRCUIT_OPEN_DURATION_MS;
                if (openUntilEpochMs.compareAndSet(0L, openUntil)) {
                    LoggerFactory.getLogger(CircuitBreakerState.class)
                            .warn("[CircuitBreaker] {} tripped OPEN for {}ms after {} consecutive failures",
                                    name, CIRCUIT_OPEN_DURATION_MS, failures);
                }
            }
        }
    }


}

