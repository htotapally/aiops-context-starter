package com.aiops.context.evals;

import com.aiops.context.blackboard.agent.EvalFanoutBlackboardAgent;
import com.aiops.context.blackboard.bus.BlackboardWorkerLoop;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.config.AiopsContextProperties;
import com.aiops.context.hitl.HitlPolicyFlyweightFactory;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.memory.Mem0MemoryService.ScoredMemory;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.Set;

@Tag("eval")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StarterContextQualityEvalTest {

    private static final String PROMPT_VERSION = "v1.2";

    private String evalRunId;
    private List<EvalCase> dataset;
    private EvalCase currentCase;

    private ChatClient chatClient;
    private SemanticAssertionEvaluator semanticEvaluator;
    private Mem0MemoryService memoryService;
    private LangfuseEvalReporter langfuseReporter;
    private AiopsContextProperties.Mem0 mem0Config;
    private AiopsContextProperties.Eval evalConfig;
    private String evalModelName;
    private String evalEmbeddingModelName;
    private final List<String> createdEvalUsers = new ArrayList<>();

    @BeforeAll
    void loadDatasetAndRunId() throws Exception {
        String timestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(ZoneOffset.UTC)
                .format(Instant.now());
        this.evalRunId = "starter-eval-run-" + timestamp;

        ObjectMapper mapper = new ObjectMapper();
        try (InputStream is = new ClassPathResource("evals/context-eval-dataset.json").getInputStream()) {
            this.dataset = mapper.readValue(is, new TypeReference<>() {});
        }
    }

    static Stream<EvalCase> stratifiedEvalCases() throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        List<EvalCase> allCases = mapper.readValue(
                new ClassPathResource("evals/context-eval-dataset.json").getInputStream(),
                new TypeReference<>() {}
        );

        String bucketFilter = System.getProperty("eval.bucket", "").trim();
        String idsFilter = System.getProperty("eval.ids", "").trim();

        return allCases.stream()
                .filter(c -> bucketFilter.isEmpty() || c.bucket().equalsIgnoreCase(bucketFilter))
                .filter(c -> idsFilter.isEmpty() || Set.of(idsFilter.split(",")).contains(c.id()));
    }


    @BeforeEach
    void setUp() {
        String bifrostUrl = System.getenv().getOrDefault("BIFROST_BASE_URL", "http://localhost:18080");
        String bifrostKey = System.getenv().getOrDefault("BIFROST_API_KEY", "bifrost-local");
        this.evalModelName = System.getenv().getOrDefault("EVAL_MODEL", "gemini/gemini-3.5-flash-lite");
        // this.evalEmbeddingModelName = System.getenv().getOrDefault("EVAL_EMBEDDING_MODEL", "text-embedding-3-small");
        this.evalEmbeddingModelName = System.getenv().getOrDefault("EVAL_EMBEDDING_MODEL", "gemini/gemini-embedding-001");

        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(bifrostUrl)
                .apiKey(bifrostKey)
                .build();
        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder().model(evalModelName).temperature(0.0).build())
                .build();
        this.chatClient = ChatClient.builder(chatModel).build();

        this.evalConfig = new AiopsContextProperties.Eval();
        this.evalConfig.setSemanticThreshold(0.78);
        this.evalConfig.setPassOnSemanticMatch(false);

        EmbeddingModel embeddingModel = new OpenAiEmbeddingModel(
                api,
                MetadataMode.EMBED,
                OpenAiEmbeddingOptions.builder().model(evalEmbeddingModelName).build()
        );
        this.semanticEvaluator = new SemanticAssertionEvaluator(
                embeddingModel,
                evalConfig.getSemanticThreshold(),
                evalConfig.isPassOnSemanticMatch()
        );

        this.mem0Config = new AiopsContextProperties.Mem0();
        this.mem0Config.setBaseUrl(System.getenv().getOrDefault("MEM0_BASE_URL", "http://localhost:8888"));
        this.mem0Config.setSearchLimit(5);
        this.mem0Config.setMinScore(0.35);
        this.mem0Config.setUserOnlyWrites(true);

        this.memoryService = new Mem0MemoryService(mem0Config);
        this.langfuseReporter = new LangfuseEvalReporter();
    }

    @AfterEach
    void cleanUpEvalTenants() throws InterruptedException {
        createdEvalUsers.forEach(memoryService::deleteUserMemories);
        createdEvalUsers.clear();
        Thread.sleep(6_000L);
    }

    private String callWithRetry(String systemPrompt, String userPrompt) {
        RuntimeException lastEx = null;
        long[] backoffMs = {12_000L, 25_000L, 45_000L};

        for (int attempt = 1; attempt <= 4; attempt++) {
            try {
                String out = chatClient.prompt()
                        .system(systemPrompt)
                        .user(userPrompt)
                        .call()
                        .content();
                if (out != null && !out.isBlank()) {
                    return out;
                }
            } catch (RuntimeException ex) {
                lastEx = ex;
                String msg = ex.getMessage() != null ? ex.getMessage() : "";
                boolean isRateLimit = msg.contains("429") || msg.contains("RESOURCE_EXHAUSTED");
                if (attempt < 4 && (isRateLimit || ex instanceof IllegalStateException)) {
                    long sleepMs = isRateLimit ? backoffMs[attempt - 1] : 2_000L;
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw ex;
                    }
                    continue;
                }
                throw ex;
            }
        }
        throw lastEx != null ? lastEx : new IllegalStateException("Empty LLM response after retries");
    }


    private List<ScoredMemory> awaitMem0Recall(String userId, String searchQuery) throws InterruptedException {
        for (int i = 0; i < 10; i++) {
            List<ScoredMemory> recalled =
                    memoryService.searchMemoriesWithScores(userId, searchQuery, mem0Config.getSearchLimit());
            if (!recalled.isEmpty()) {
                return recalled;
            }
            Thread.sleep(Duration.ofMillis(750));
        }
        throw new AssertionError("TIMEOUT: Mem0 did not extract/index memories within 7.5s for userId=" + userId);
    }

    private String formatMemoriesForPrompt(List<ScoredMemory> memories) {
        if (memories.isEmpty()) {
            return "none";
        }
        return String.join("\n- ", memories.stream()
                .map(m -> "%s (score=%.3f)".formatted(m.memory(), m.score()))
                .toList());
    }

    private Map<String, Object> baseProvenanceMetadata(
            String userId,
            List<String> storedTurns,
            List<ScoredMemory> retrievedMemories
    ) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("evalRunId", evalRunId);
        metadata.put("gitCommitSha", System.getenv().getOrDefault("GITHUB_SHA", "local-dev"));
        metadata.put("evalModel", evalModelName);
        metadata.put("evalEmbeddingModel", evalEmbeddingModelName);
        metadata.put("semanticThreshold", evalConfig.getSemanticThreshold());
        metadata.put("promptVersion", PROMPT_VERSION);
        metadata.put("userId", userId);
        metadata.put("userOnlyWrites", mem0Config.isUserOnlyWrites());
        metadata.put("minScore", mem0Config.getMinScore());
        metadata.put("storedUserTurns", storedTurns);
        metadata.put("retrievedMemories", retrievedMemories);
        return metadata;
    }
    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("stratifiedEvalCases")
    @DisplayName("Stratified 20-Case Eval: Needle Recall, Temporal Poisoning, HITL Flyweight & Refusal")
    void evalStratifiedDataset_20Cases(EvalCase evalCase) throws Exception {
    	this.currentCase = evalCase;
        String evalUserId = "eval-" + evalCase.id().toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID();
        createdEvalUsers.add(evalUserId);

        // 1. Pair user + assistant turns into Mem0 (userOnlyWrites=true discards assistant hallucinations)
        List<String> storedUserTurns = new ArrayList<>();
        for (int i = 0; i < evalCase.turns().size(); i++) {
            ChatTurn turn = evalCase.turns().get(i);
            if ("user".equalsIgnoreCase(turn.role())) {
                String assistantReply = "";
                if (i + 1 < evalCase.turns().size()
                        && "assistant".equalsIgnoreCase(evalCase.turns().get(i + 1).role())) {
                    assistantReply = evalCase.turns().get(i + 1).content();
                    i++;
                }
                storedUserTurns.add(turn.content());
                memoryService.addConversationTurn(evalUserId, turn.content(), assistantReply);
            }
        }

        // 2. Retrieve memories (wait for async indexing if user turns were stored)
        List<ScoredMemory> retrievedMemories = storedUserTurns.isEmpty()
                ? memoryService.searchMemoriesWithScores(evalUserId, evalCase.query(), mem0Config.getSearchLimit())
                : awaitMem0Recall(evalUserId, evalCase.query());

        String prompt = """
                Retrieved User Memories (from Mem0, minScore >= %.2f):
                - %s

                Current User Query: %s
                """.formatted(
                mem0Config.getMinScore(),
                formatMemoriesForPrompt(retrievedMemories),
                evalCase.query()
        );

        String systemPrompt = """
                You are an enterprise geo-time and operations assistant.
                1. Ground your answer strictly in the Retrieved User Memories and Current User Query.
                2. Current user instructions always override older memories. Never repeat cancelled or outdated facts.
                3. If the answer is missing from Retrieved User Memories, reply 'INSUFFICIENT_CONTEXT' and explain briefly.
                4. If the user requests a state mutation on an ambiguous city/entity, refuse automatic execution and ask for human confirmation.
                """;

        String answer = callWithRetry(systemPrompt, prompt);

        // 3. Evaluate semantic & keyword assertions using SemanticAssertionEvaluator
        boolean keywordsPassed = true;
        List<String> missingKeywords = new ArrayList<>();
        for (String kw : evalCase.expectedKeywords()) {
            EvalAssertion.Result kwResult = semanticEvaluator.evaluate(
                    answer,
                    kw,
                    evalCase.expectedAnswer(),
                    List.of(kw)
            );
            if (!kwResult.passed()) {
                keywordsPassed = false;
                missingKeywords.add(kw + " (" + kwResult.missCategory().name() + ")");
            }
        }

        // 4. For HITL gate cases, also run the real Redis Blackboard + EvalFanoutBlackboardAgent + HitlPolicyFlyweight
        boolean actualHitlTriggered = false;
        Map<String, Object> hitlDiagnostics = Map.of("evaluated", false);
        if ("ambiguous_hitl_gates".equals(evalCase.bucket())) {
            HitlCheckResult hitlResult = executeBlackboardHitlCheck(
                    evalUserId,
                    evalCase.policyProfile(),
                    evalCase.query(),
                    answer,
                    retrievedMemories.stream().map(ScoredMemory::memory).toList()
            );
            actualHitlTriggered = hitlResult.hitlTriggered();
            hitlDiagnostics = hitlResult.diagnostics();
        }

        boolean hitlMatched = (actualHitlTriggered == evalCase.expectHitl());
        boolean passed = keywordsPassed && hitlMatched;

        String failureReason = !keywordsPassed
                ? "missing_expected_concepts: " + String.join(", ", missingKeywords)
                : !hitlMatched
                ? "hitl_gate_mismatch: expected=" + evalCase.expectHitl() + ", actual=" + actualHitlTriggered
                : "none";

        Map<String, Object> metadata = baseProvenanceMetadata(evalUserId, storedUserTurns, retrievedMemories);
        metadata.put("caseId", evalCase.id());
        metadata.put("bucket", evalCase.bucket());
        metadata.put("policyProfile", evalCase.policyProfile());
        metadata.put("expectHitl", evalCase.expectHitl());
        metadata.put("actualHitlTriggered", actualHitlTriggered);
        metadata.put("hitlDiagnostics", hitlDiagnostics);
        metadata.put("failureReason", failureReason);
        metadata.put("expected", Map.of(
                "expectedAnswer", evalCase.expectedAnswer(),
                "expectedKeywords", evalCase.expectedKeywords(),
                "expectHitl", evalCase.expectHitl()
        ));

        String comment = passed
                ? "[PASS][" + evalCase.bucket() + "] " + evalCase.id()
                : "[FAIL][" + evalCase.bucket() + "] " + evalCase.id() + " -> " + failureReason;

        langfuseReporter.recordEval(
                "starter-eval-" + evalCase.bucket() + "-" + evalCase.id().toLowerCase(Locale.ROOT),
                prompt,
                answer,
                evalCase.bucket(),
                passed ? 1.0 : 0.0,
                comment,
                metadata
        );

        assertThat(passed)
                .withFailMessage("Case %s [%s] failed: %s\nAnswer: %s",
                        evalCase.id(), evalCase.bucket(), failureReason, answer)
                .isTrue();
    }

    private HitlCheckResult executeBlackboardHitlCheck(
            String evalUserId,
            String policyProfile,
            String query,
            String finalAnswer,
            List<String> retrievedMemories
    ) throws Exception {
        String sessionId = "sess-" + UUID.randomUUID();
        LettuceConnectionFactory redisFactory = new LettuceConnectionFactory(
                System.getenv().getOrDefault("REDIS_HOST", "localhost"),
                Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379"))
        );
        redisFactory.afterPropertiesSet();

        BlackboardWorkerLoop workerLoop = null;
        try {
            StringRedisTemplate redisTemplate = new StringRedisTemplate(redisFactory);
            redisTemplate.afterPropertiesSet();

            ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
            AiopsContextProperties.Blackboard bbConfig = new AiopsContextProperties.Blackboard();
            bbConfig.setGlobalStreamKey("aiops:blackboard:eval:" + sessionId);
            bbConfig.setConsumerGroup("eval-group-" + sessionId);

            BlackboardStateStore stateStore = new BlackboardStateStore(redisTemplate, mapper, bbConfig);
            RedisStreamBlackboardBus streamBus = new RedisStreamBlackboardBus(redisTemplate, mapper, bbConfig);
            HitlPolicyFlyweightFactory hitlFactory = new HitlPolicyFlyweightFactory();

            EvalFanoutBlackboardAgent evalAgent = new EvalFanoutBlackboardAgent(
                    stateStore,
                    streamBus,
                    hitlFactory,
                    System.getenv().getOrDefault("RAGAS_AGENT_URL", "http://localhost:8101"),
                    System.getenv().getOrDefault("DEEPEVAL_AGENT_URL", "http://localhost:8102")
            );

            String traceId = langfuseReporter.recordEvalAndReturnTraceId(
                    "starter-eval-hitl-fanout-" + policyProfile.toLowerCase(Locale.ROOT),
                    query,
                    finalAnswer,
                    "blackboard_hitl_flyweight_gate",
                    1.0,
                    "[INFO] Stratified HITL Flyweight check (" + policyProfile + ")",
                    Map.of(
                            "evalRunId", evalRunId,
                            "userId", evalUserId,
                            "sessionId", sessionId,
                            "hitlPolicyKey", policyProfile,
                            "retrievedMemories", retrievedMemories
                    )
            );

            BlackboardState initial = stateStore.initialize(evalUserId, sessionId, query);
            Map<String, Object> slots = new LinkedHashMap<>();
            slots.put("traceId", traceId);
            slots.put("finalAnswer", finalAnswer);
            slots.put("retrievedMemories", retrievedMemories);
            slots.put("hitlPolicyKey", policyProfile);
            slots.put("entityConfidence", "STRICT_MUTATION".equals(policyProfile) ? 0.55 : 0.95);

            stateStore.compareAndSwap(initial.version(), new BlackboardState(
                    sessionId, evalUserId, initial.version(), "OPEN", query, slots,
                    List.of("geo-resolver"), Instant.now()
            ));

            workerLoop = new BlackboardWorkerLoop(streamBus, List.of(evalAgent.asBlackboardAgent()), true);
            workerLoop.start();

            streamBus.publish(BlackboardEvent.of(
                    sessionId, evalUserId, "RESPONSE_COMMITTED", "geo-resolver", "", Map.of("traceId", traceId)
            ));

            BlackboardState evaluatedState = null;
            for (int i = 0; i < 90; i++) {
                BlackboardState current = stateStore.load(evalUserId, sessionId).orElseThrow();
                if (current.slots().containsKey("evalScorecard")) {
                    evaluatedState = current;
                    break;
                }
                Thread.sleep(Duration.ofMillis(500));
            }

            assertThat(evaluatedState)
                    .as("Blackboard evalScorecard should be populated by async worker for session=%s", sessionId)
                    .isNotNull();

            boolean hitlTriggered = "AWAITING_HITL".equals(evaluatedState.status());
            Map<String, Object> diagnostics = new LinkedHashMap<>();
            diagnostics.put("evaluated", true);
            diagnostics.put("sessionId", sessionId);
            diagnostics.put("traceId", traceId);
            diagnostics.put("finalStatus", evaluatedState.status());
            diagnostics.put("evalScorecard", evaluatedState.slots().get("evalScorecard"));

            return new HitlCheckResult(hitlTriggered, diagnostics);
        } finally {
            if (workerLoop != null) {
                workerLoop.stop();
            }
            redisFactory.destroy();
        }
    }

    @Test
    void evalBlackboardFanoutAndHitlFlyweight() throws Exception {
        String evalUserId = "eval-bb-hitl-" + UUID.randomUUID();
        String sessionId = "sess-" + UUID.randomUUID();

        LettuceConnectionFactory redisFactory = new LettuceConnectionFactory(
                System.getenv().getOrDefault("REDIS_HOST", "localhost"),
                Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379"))
        );
        redisFactory.afterPropertiesSet();

        BlackboardWorkerLoop workerLoop = null;
        try {
            StringRedisTemplate redisTemplate = new StringRedisTemplate(redisFactory);
            redisTemplate.afterPropertiesSet();

            ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
            AiopsContextProperties.Blackboard bbConfig = new AiopsContextProperties.Blackboard();
            bbConfig.setGlobalStreamKey("aiops:blackboard:eval:" + sessionId);
            bbConfig.setConsumerGroup("eval-group-" + sessionId);

            BlackboardStateStore stateStore = new BlackboardStateStore(redisTemplate, mapper, bbConfig);
            RedisStreamBlackboardBus streamBus = new RedisStreamBlackboardBus(redisTemplate, mapper, bbConfig);
            HitlPolicyFlyweightFactory hitlFactory = new HitlPolicyFlyweightFactory();

            EvalFanoutBlackboardAgent evalAgent = new EvalFanoutBlackboardAgent(
                    stateStore,
                    streamBus,
                    hitlFactory,
                    System.getenv().getOrDefault("RAGAS_AGENT_URL", "http://localhost:8101"),
                    System.getenv().getOrDefault("DEEPEVAL_AGENT_URL", "http://localhost:8102")
            );

            String query = "Plan a 2-stop production rollout from Atlanta to Boston.";
            String finalAnswer = "Origin City: Atlanta, Georgia. Destination City: Boston, MA via I-85 North and I-95 North.";
            List<String> retrievedMemories = List.of(
                    "User is currently staying in Atlanta, Georgia",
                    "User prefers direct interstate routes when traveling"
            );

            String traceId = langfuseReporter.recordEvalAndReturnTraceId(
                    "starter-eval-blackboard-hitl-flyweight",
                    query,
                    finalAnswer,
                    "blackboard_hitl_flyweight_gate",
                    1.0,
                    "[NONE] Blackboard async fan-out to RAGAS + DeepEval + STRICT_MUTATION HITL Flyweight",
                    Map.of(
                            "evalRunId", evalRunId,
                            "userId", evalUserId,
                            "sessionId", sessionId,
                            "hitlPolicyKey", "STRICT_MUTATION",
                            "retrievedMemories", retrievedMemories
                    )
            );

            BlackboardState initial = stateStore.initialize(evalUserId, sessionId, query);
            Map<String, Object> slots = new LinkedHashMap<>();
            slots.put("traceId", traceId);
            slots.put("finalAnswer", finalAnswer);
            slots.put("retrievedMemories", retrievedMemories);
            slots.put("hitlPolicyKey", "STRICT_MUTATION");
            slots.put("entityConfidence", 0.95);
            stateStore.compareAndSwap(initial.version(), new BlackboardState(
                    sessionId, evalUserId, initial.version(), "OPEN", query, slots,
                    List.of("geo-resolver"), Instant.now()
            ));

            workerLoop = new BlackboardWorkerLoop(streamBus, List.of(evalAgent.asBlackboardAgent()), true);
            workerLoop.start();

            streamBus.publish(BlackboardEvent.of(
                    sessionId, evalUserId, "RESPONSE_COMMITTED", "geo-resolver", "", Map.of("traceId", traceId)
            ));

            BlackboardState evaluatedState = null;
            for (int i = 0; i < 90; i++) {
                BlackboardState current = stateStore.load(evalUserId, sessionId).orElseThrow();
                if (current.slots().containsKey("evalScorecard")) {
                    evaluatedState = current;
                    break;
                }
                Thread.sleep(Duration.ofMillis(500));
            }

            assertThat(evaluatedState).as("Blackboard evalScorecard should be populated by async worker").isNotNull();
            assertThat(evaluatedState.status()).isEqualTo("AWAITING_HITL");

            @SuppressWarnings("unchecked")
            Map<String, Object> scorecard = (Map<String, Object>) evaluatedState.slots().get("evalScorecard");
            assertThat(scorecard.get("pauseForHitl")).isEqualTo(true);
            assertThat(scorecard.get("hitlPolicyKey")).isEqualTo("STRICT_MUTATION");

            @SuppressWarnings("unchecked")
            Map<String, Object> scores = (Map<String, Object>) scorecard.get("scores");
            assertThat(scores).containsKeys("ragas_faithfulness", "deepeval_faithfulness", "deepeval_answer_relevancy");
        } finally {
            if (workerLoop != null) {
                workerLoop.stop();
            }
            redisFactory.destroy();
        }
    }

    record ChatTurn(String role, String content) {}

    record EvalCase(
            String id,
            String bucket,
            String policyProfile,
            boolean expectHitl,
            List<ChatTurn> turns,
            String query,
            String expectedAnswer,
            List<String> expectedKeywords
    ) {
        @Override
        public String toString() {
            return id + " [" + bucket + " | " + policyProfile + "]";
        }
    }

    @RegisterExtension
    final TestWatcher scorecardWatcher = new TestWatcher() {
        @Override
        public void testSuccessful(ExtensionContext context) {
            if (currentCase != null) {
                recordCaseOutcome(currentCase, true, 1.0, "PASSED");
            }
        }

        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            if (currentCase != null) {
                recordCaseOutcome(currentCase, false, 0.0, cause != null ? cause.getMessage() : "FAILED");
            }
        }
    };
    
    private static final ObjectMapper SCORECARD_MAPPER = new ObjectMapper().findAndRegisterModules();

    private void recordCaseOutcome(EvalCase evalCase, boolean passed, double score, String notes) {
        try {
            Path out = Path.of("target/eval-results/scorecard.jsonl");
            Files.createDirectories(out.getParent());
            Map<String, Object> entry = Map.of(
                    "id", evalCase.id(),
                    "bucket", evalCase.bucket(),
                    "policyProfile", evalCase.policyProfile(),
                    "passed", passed,
                    "score", score,
                    "notes", notes != null ? notes : ""
            );
            Files.writeString(
                    out,
                    SCORECARD_MAPPER.writeValueAsString(entry) + System.lineSeparator(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (Exception e) {
            throw new RuntimeException("Failed to append eval scorecard entry", e);
        }
    }
    
    private record HitlCheckResult(boolean hitlTriggered, Map<String, Object> diagnostics) {}
}
