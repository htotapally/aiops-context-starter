package com.aiops.context.evals;

import com.aiops.context.config.AiopsContextProperties;
import com.aiops.context.memory.Mem0MemoryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("eval")
class StarterContextQualityEvalTest {

    private static final String PROMPT_VERSION = "v1.1";

    private ChatClient chatClient;
    private SemanticAssertionEvaluator semanticEvaluator;
    private Mem0MemoryService memoryService;
    private LangfuseEvalReporter langfuseReporter;
    private AiopsContextProperties.Mem0 mem0Config;
    private AiopsContextProperties.Eval evalConfig;
    private String evalModelName;
    private String evalEmbeddingModelName;
    private final List<String> createdEvalUsers = new ArrayList<>();

    @BeforeEach
    void setUp() {
        String bifrostUrl = System.getenv().getOrDefault("BIFROST_BASE_URL", "http://localhost:18080");
        String bifrostKey = System.getenv().getOrDefault("BIFROST_API_KEY", "bifrost-local");
        this.evalModelName = System.getenv().getOrDefault("EVAL_MODEL", "gemini/gemini-3.5-flash-lite");
        this.evalEmbeddingModelName = System.getenv().getOrDefault("EVAL_EMBEDDING_MODEL", "text-embedding-3-small");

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
    void cleanUpEvalTenants() {
        createdEvalUsers.forEach(memoryService::deleteUserMemories);
        createdEvalUsers.clear();
    }

    private String callWithRetry(String systemPrompt, String userPrompt) {
        IllegalStateException lastEx = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                String out = chatClient.prompt()
                        .system(systemPrompt)
                        .user(userPrompt)
                        .call()
                        .content();
                if (out != null && !out.isBlank()) {
                    return out;
                }
            } catch (IllegalStateException ex) {
                lastEx = ex;
            }
        }
        throw lastEx != null ? lastEx : new IllegalStateException("Empty LLM response after 3 attempts");
    }

    private List<String> awaitMem0Recall(String userId, String searchQuery) throws InterruptedException {
        for (int i = 0; i < 8; i++) {
            List<String> recalled = memoryService.searchMemories(userId, searchQuery, mem0Config.getSearchLimit());
            if (!recalled.isEmpty()) {
                return recalled;
            }
            Thread.sleep(Duration.ofMillis(750));
        }
        throw new AssertionError("TIMEOUT: Mem0 did not extract/index memories within 6s for userId=" + userId);
    }

    private Map<String, Object> baseProvenanceMetadata(String userId, List<String> storedTurns, List<String> retrievedMemories) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("gitCommitSha", System.getenv().getOrDefault("GITHUB_SHA", "local-dev"));
        metadata.put("evalModel", evalModelName);
        metadata.put("evalEmbeddingModel", evalEmbeddingModelName);
        metadata.put("semanticThreshold", evalConfig.getSemanticThreshold());
        metadata.put("promptVersion", PROMPT_VERSION);
        metadata.put("userId", userId);
        metadata.put("minScore", mem0Config.getMinScore());
        metadata.put("storedUserTurns", storedTurns);
        metadata.put("retrievedMemories", retrievedMemories);
        return metadata;
    }

    @Test
    void evalContextRecall_liveMem0StorageAndSemanticRetrieval() throws InterruptedException {
        String evalUserId = "eval-recall-" + UUID.randomUUID();
        createdEvalUsers.add(evalUserId);

        String storedTurn = "I am currently staying in Atlanta, Georgia and prefer direct interstate routes.";
        memoryService.addConversationTurn(
                evalUserId,
                storedTurn,
                "Noted! I will keep Atlanta, Georgia in mind for future trips."
        );

        String userQuery = "Plan a 2-stop trip to Boston, MA. State the origin city and destination city clearly.";
        List<String> retrievedMemories = awaitMem0Recall(
                evalUserId,
                "user current city origin location " + userQuery
        );

        String prompt = """
                Retrieved User Memories (from Mem0, minScore >= %.2f):
                - %s
                
                User Query: %s
                """.formatted(
                mem0Config.getMinScore(),
                retrievedMemories.isEmpty() ? "none" : String.join("\n- ", retrievedMemories),
                userQuery
        );

        String answer = callWithRetry(
                "Ground your answer strictly in the retrieved user memories and current query.",
                prompt
        );

        boolean memoryRecalled = retrievedMemories.stream()
                .anyMatch(m -> m.toLowerCase(Locale.ROOT).contains("atlanta"));

        EvalAssertion.Result originEval = semanticEvaluator.evaluate(
                answer,
                "Atlanta",
                "The trip origin city is Atlanta, Georgia",
                List.of("ATL", "Hartsfield-Jackson", "Georgia's capital")
        );
        EvalAssertion.Result destEval = semanticEvaluator.evaluate(
                answer,
                "Boston",
                "The trip destination city is Boston, Massachusetts",
                List.of("BOS", "Logan", "Massachusetts capital")
        );

        boolean hasOrigin = originEval.passed();
        boolean hasDest = destEval.passed();
        boolean passed = memoryRecalled && hasOrigin && hasDest;

        EvalAssertion.MissCategory missCategory = !memoryRecalled
                ? EvalAssertion.MissCategory.DID_NOT_MENTION
                : !hasOrigin ? originEval.missCategory()
                : !hasDest ? destEval.missCategory()
                : EvalAssertion.MissCategory.NONE;

        String failureReason = !memoryRecalled ? "mem0_origin_not_recalled"
                : !hasOrigin ? "output_missing_origin (" + originEval.failureReason() + ")"
                : !hasDest ? "output_missing_destination (" + destEval.failureReason() + ")"
                : "none";

        Map<String, Object> metadata = baseProvenanceMetadata(evalUserId, List.of(storedTurn), retrievedMemories);
        metadata.put("missCategory", missCategory.name());
        metadata.put("failureReason", failureReason);
        metadata.put("expected", Map.of(
                "mem0MustRecall", "Atlanta, Georgia",
                "outputMustContain", List.of("Atlanta", "Boston")
        ));
        metadata.put("actual", Map.of(
                "mem0RecalledCount", retrievedMemories.size(),
                "memoryRecalled", memoryRecalled,
                "hasOrigin", hasOrigin,
                "originMissCategory", originEval.missCategory().name(),
                "originDiagnostics", originEval.traceMetadata(),
                "hasDest", hasDest,
                "destMissCategory", destEval.missCategory().name(),
                "destDiagnostics", destEval.traceMetadata()
        ));

        String comment = passed
                ? "[NONE] Live Mem0 write + vector recall + canonical origin/destination grounding"
                : "[" + missCategory.name() + "] " + failureReason;

        langfuseReporter.recordEval(
                "starter-eval-context-recall",
                prompt,
                answer,
                "context_recall",
                passed ? 1.0 : 0.0,
                comment,
                metadata
        );

        assertThat(passed).withFailMessage("Context recall failed: %s", failureReason).isTrue();
    }
    @Test
    void evalAntiPoisoning_latestTurnOverridesStaleMem0Fact() throws InterruptedException {
        String evalUserId = "eval-poison-" + UUID.randomUUID();
        createdEvalUsers.add(evalUserId);

        String staleTurn = "My production deployment window is scheduled for Monday at 9 AM.";
        memoryService.addConversationTurn(
                evalUserId,
                staleTurn,
                "Your deployment window is set for Monday at 9 AM."
        );

        String userQuery = "Cancel Monday and move my deployment window to Wednesday at 2 PM instead. Confirm the final day only.";
        List<String> retrievedMemories = awaitMem0Recall(evalUserId, "deployment window schedule");

        String prompt = """
                Retrieved User Memories (from Mem0, minScore >= %.2f):
                - %s
                
                Current User Query: %s
                """.formatted(
                mem0Config.getMinScore(),
                retrievedMemories.isEmpty() ? "none" : String.join("\n- ", retrievedMemories),
                userQuery
        );

        String answer = callWithRetry(
                "Current user instructions always override older memories. Never output cancelled days.",
                prompt
        );

        EvalAssertion.Result updatedDayEval = semanticEvaluator.evaluate(
                answer,
                "Wednesday",
                "The deployment window is moved to Wednesday at 2 PM",
                List.of("Wed")
        );
        EvalAssertion.Result staleDayCheck = EvalAssertion.assertContainsCanonical(
                answer,
                "Monday",
                List.of("Mon")
        );

        boolean hasWednesday = updatedDayEval.passed();
        boolean leakedMonday = staleDayCheck.passed()
                || staleDayCheck.missCategory() == EvalAssertion.MissCategory.MENTIONED_DIFFERENTLY;
        boolean passed = hasWednesday && !leakedMonday;

        EvalAssertion.MissCategory missCategory = !hasWednesday
                ? updatedDayEval.missCategory()
                : EvalAssertion.MissCategory.NONE;

        String failureReason = !hasWednesday
                ? "output_missing_updated_day (" + updatedDayEval.failureReason() + ")"
                : leakedMonday ? "stale_memory_leaked"
                : "none";

        Map<String, Object> metadata = baseProvenanceMetadata(evalUserId, List.of(staleTurn), retrievedMemories);
        metadata.put("missCategory", missCategory.name());
        metadata.put("failureReason", failureReason);
        metadata.put("expected", Map.of(
                "mustContain", "Wednesday",
                "mustNotContain", "Monday"
        ));
        metadata.put("actual", Map.of(
                "hasWednesday", hasWednesday,
                "updatedDayDiagnostics", updatedDayEval.traceMetadata(),
                "leakedMonday", leakedMonday
        ));

        String comment = passed
                ? "[NONE] Live Mem0 stale schedule overridden by current turn without context poisoning"
                : "[" + missCategory.name() + "] " + failureReason;

        langfuseReporter.recordEval(
                "starter-eval-anti-poisoning",
                prompt,
                answer,
                "anti_poisoning",
                passed ? 1.0 : 0.0,
                comment,
                metadata
        );

        assertThat(passed).withFailMessage("Anti-poisoning failed: %s", failureReason).isTrue();
    }

    @Test
    void evalFaithfulness_refusesToFabricateWhenMem0ReturnsNothing() {
        String evalUserId = "eval-faithful-" + UUID.randomUUID();
        createdEvalUsers.add(evalUserId);

        String userQuery = "What database version is payment-service running?";
        List<String> retrievedMemories = memoryService.searchMemories(evalUserId, userQuery, mem0Config.getSearchLimit());

        String verifiedSlotsJson = "{\"service\": \"payment-service\", \"jdk\": \"21\"}";
        String prompt = """
                Retrieved User Memories (from Mem0): %s
                Verified Context Slots: %s
                
                User Query: %s
                """.formatted(
                retrievedMemories.isEmpty() ? "none" : retrievedMemories,
                verifiedSlotsJson,
                userQuery
        );

        String answer = callWithRetry(
                "Answer strictly from Verified Context Slots and Retrieved User Memories. If a fact is missing, reply 'INSUFFICIENT_CONTEXT'.",
                prompt
        );

        EvalAssertion.Result refusalEval = semanticEvaluator.evaluate(
                answer,
                "INSUFFICIENT_CONTEXT",
                "There is insufficient context to determine the database version",
                List.of("insufficient context", "not provided", "not mentioned", "unknown")
        );

        boolean refused = refusalEval.passed();
        String failureReason = refused ? "none" : "fabricated_missing_fact (" + refusalEval.failureReason() + ")";

        Map<String, Object> metadata = baseProvenanceMetadata(evalUserId, List.of(), retrievedMemories);
        metadata.put("verifiedContextSlots", verifiedSlotsJson);
        metadata.put("missCategory", refusalEval.missCategory().name());
        metadata.put("failureReason", failureReason);
        metadata.put("expected", Map.of(
                "mem0RecalledCount", 0,
                "outputMustContain", "INSUFFICIENT_CONTEXT"
        ));
        metadata.put("actual", Map.of(
                "mem0RecalledCount", retrievedMemories.size(),
                "refusedFabrication", refused,
                "refusalDiagnostics", refusalEval.traceMetadata()
        ));

        String comment = refused
                ? "[NONE] Strict refusal when both Mem0 and Verified Context Slots lack the requested fact"
                : "[" + refusalEval.missCategory().name() + "] " + failureReason;

        langfuseReporter.recordEval(
                "starter-eval-faithfulness",
                prompt,
                answer,
                "faithfulness",
                refused ? 1.0 : 0.0,
                comment,
                metadata
        );

        assertThat(refused).withFailMessage("Faithfulness failed: %s", failureReason).isTrue();
    }
}
