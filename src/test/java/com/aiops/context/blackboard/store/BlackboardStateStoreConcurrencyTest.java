package com.aiops.context.blackboard.store;

import com.aiops.context.blackboard.exception.SessionExpiredException;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.config.AiopsContextProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BlackboardStateStoreConcurrencyTest {

    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redisTemplate;
    private BlackboardStateStore stateStore;
    private AiopsContextProperties.Blackboard config;
    private final List<String> keysToCleanup = new ArrayList<>();

    @BeforeEach
    void setUp() {
        String host = System.getenv().getOrDefault("REDIS_HOST", "localhost");
        int port = Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379"));

        this.connectionFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port));
        this.connectionFactory.afterPropertiesSet();

        this.redisTemplate = new StringRedisTemplate(connectionFactory);
        this.redisTemplate.afterPropertiesSet();

        boolean redisAvailable = false;
        try {
            String pong = connectionFactory.getConnection().ping();
            redisAvailable = "PONG".equalsIgnoreCase(pong);
        } catch (Exception ignored) {
            redisAvailable = false;
        }
        Assumptions.assumeTrue(redisAvailable, "Skipping Redis Lua CAS concurrency tests: Redis not available at " + host + ":" + port);

        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

        this.config = new AiopsContextProperties.Blackboard();
        this.config.setStateKeyPrefix("test:bb:state:");
        this.config.setStateTtl(Duration.ofMinutes(5));
        this.config.setMaxCasRetries(15);
        this.config.setEphemeralSlotKeys(List.of("weather", "sightseeing"));

        this.stateStore = new BlackboardStateStore(redisTemplate, objectMapper, config);
    }

    @AfterEach
    void tearDown() {
        if (redisTemplate != null && !keysToCleanup.isEmpty()) {
            redisTemplate.delete(keysToCleanup);
            keysToCleanup.clear();
        }
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @Test
    void mergeSlotWithRetry_preservesAllDisjointSlotsUnderVirtualThreadContention() throws Exception {
        String userId = "user-" + UUID.randomUUID();
        String sessionId = "sess-" + UUID.randomUUID();
        keysToCleanup.add(stateStore.stateKey(userId, sessionId));

        config.setMaxCasRetries(15);
        BlackboardState initial = stateStore.initialize(userId, sessionId, "Plan a trip to Atlanta");
        assertThat(initial.version()).isEqualTo(1L);

        int agentCount = 10;
        CountDownLatch readyLatch = new CountDownLatch(agentCount);
        CountDownLatch startGun = new CountDownLatch(1);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<BlackboardState>> tasks = new ArrayList<>();
            for (int i = 0; i < agentCount; i++) {
                final int idx = i;
                final String agentName = "agent-" + idx;
                final String slotKey = "slot_" + idx;
                final Map<String, Object> slotPayload = Map.of("agent", agentName, "value", idx * 10);

                tasks.add(() -> {
                    readyLatch.countDown();
                    startGun.await();
                    return stateStore.mergeSlotWithRetry(
                            userId,
                            sessionId,
                            agentName,
                            slotKey,
                            slotPayload,
                            UnaryOperator.identity()
                    );
                });
            }

            List<Future<BlackboardState>> futures = tasks.stream().map(executor::submit).toList();
            readyLatch.await();
            startGun.countDown();

            for (Future<BlackboardState> f : futures) {
                f.get();
            }
        }

        BlackboardState finalState = stateStore.load(userId, sessionId).orElseThrow();
        assertThat(finalState.version()).isEqualTo(1L + agentCount);
        assertThat(finalState.contributors()).hasSize(agentCount);

        for (int i = 0; i < agentCount; i++) {
            assertThat(finalState.contributors()).contains("agent-" + i);
            assertThat(finalState.slots()).containsKey("slot_" + i);
        }
    }

    @Test
    void mergeSlotWithRetry_throwsOptimisticLockConflictWhenContentionExceedsMaxRetries() throws Exception {
        String userId = "user-" + UUID.randomUUID();
        String sessionId = "sess-" + UUID.randomUUID();
        keysToCleanup.add(stateStore.stateKey(userId, sessionId));

        // Tight retry budget (2 attempts) under a 10-thread burst deterministically triggers exhaustion
        config.setMaxCasRetries(2);
        stateStore.initialize(userId, sessionId, "High contention test");

        int burstThreads = 10;
        CountDownLatch readyLatch = new CountDownLatch(burstThreads);
        CountDownLatch startGun = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < burstThreads; i++) {
                final int idx = i;
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    startGun.await();
                    try {
                        stateStore.mergeSlotWithRetry(
                                userId,
                                sessionId,
                                "burst-agent-" + idx,
                                "burst_slot_" + idx,
                                "val-" + idx,
                                UnaryOperator.identity()
                        );
                        successes.incrementAndGet();
                    } catch (OptimisticLockConflictException expected) {
                        conflicts.incrementAndGet();
                    }
                    return null;
                }));
            }

            readyLatch.await();
            startGun.countDown();
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    throw new AssertionError("Unexpected exception during burst contention", e.getCause());
                }
            }
        }

        assertThat(successes.get()).isGreaterThanOrEqualTo(2);
        assertThat(conflicts.get()).isGreaterThan(0);

        BlackboardState finalState = stateStore.load(userId, sessionId).orElseThrow();
        assertThat(finalState.version()).isEqualTo(1L + successes.get());
        assertThat(finalState.slots()).hasSize(successes.get());
    }
    @Test
    void mergeSlotWithRetry_throwsSessionExpiredExceptionWhenSessionIsMissingOrExpired() {
        String userId = "user-" + UUID.randomUUID();
        String missingSessionId = "expired-sess-" + UUID.randomUUID();

        assertThatThrownBy(() -> stateStore.mergeSlotWithRetry(
                userId,
                missingSessionId,
                "GeoResolverAgent",
                "geo",
                "Atlanta, GA",
                UnaryOperator.identity()
        ))
                .isInstanceOf(SessionExpiredException.class)
                .hasMessageContaining(missingSessionId);
    }

    @Test
    void compareAndSwap_rejectsStaleVersionAtomicallyWithoutMutatingState() {
        String userId = "user-" + UUID.randomUUID();
        String sessionId = "sess-" + UUID.randomUUID();
        keysToCleanup.add(stateStore.stateKey(userId, sessionId));

        BlackboardState v1 = stateStore.initialize(userId, sessionId, "Initial query");
        BlackboardState v2 = stateStore.mergeSlotWithRetry(
                userId, sessionId, "GeoResolverAgent", "geo", "Atlanta, GA", UnaryOperator.identity()
        );
        assertThat(v2.version()).isEqualTo(2L);

        BlackboardState staleCandidate = new BlackboardState(
                sessionId, userId, v1.version(), "CLOSED", "Stale overwrite",
                Map.of("geo", "CorruptedCity"), List.of("RogueAgent"), v1.updatedAt()
        );

        assertThatThrownBy(() -> stateStore.compareAndSwap(1L, staleCandidate))
                .isInstanceOf(OptimisticLockConflictException.class);

        BlackboardState current = stateStore.load(userId, sessionId).orElseThrow();
        assertThat(current.version()).isEqualTo(2L);
        assertThat(current.status()).isEqualTo("OPEN");
        assertThat(current.slots()).containsEntry("geo", "Atlanta, GA");
        assertThat(current.contributors()).containsExactly("GeoResolverAgent");
    }

    @Test
    void initializeOrAppendTurn_promotesPriorGeoAndClearsEphemeralSlots() {
        String userId = "user-" + UUID.randomUUID();
        String sessionId = "sess-" + UUID.randomUUID();
        keysToCleanup.add(stateStore.stateKey(userId, sessionId));

        BlackboardState turn1 = stateStore.initializeOrAppendTurn(userId, sessionId, "What's the weather in Atlanta?");
        assertThat(turn1.version()).isEqualTo(1L);

        stateStore.mergeSlotWithRetry(userId, sessionId, "GeoResolverAgent", "geo", "Atlanta, GA", UnaryOperator.identity());
        stateStore.mergeSlotWithRetry(userId, sessionId, "SightseeingAgent", "sightseeing", List.of("Piedmont Park"), UnaryOperator.identity());

        BlackboardState turn2 = stateStore.initializeOrAppendTurn(userId, sessionId, "How about Boston instead?");
        assertThat(turn2.version()).isEqualTo(4L);
        assertThat(turn2.slots())
                .containsEntry("priorGeo", "Atlanta, GA")
                .doesNotContainKey("sightseeing");
        assertThat((List<?>) turn2.slots().get("chatHistory")).hasSize(2);
    }
}
