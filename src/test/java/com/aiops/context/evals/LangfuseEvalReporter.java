package com.aiops.context.evals;

import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class LangfuseEvalReporter {

    private final RestClient restClient;
    private final boolean enabled;

    public LangfuseEvalReporter() {
        String baseUrl = System.getenv().getOrDefault("LANGFUSE_BASE_URL", "http://127.0.0.1:3000");
        String pk = System.getenv("LANGFUSE_PUBLIC_KEY");
        String sk = System.getenv("LANGFUSE_SECRET_KEY");
        String explicitHeader = System.getenv("OTLP_TRACING_AUTH_HEADER");

        String authHeader = "";
        if (pk != null && !pk.isBlank() && sk != null && !sk.isBlank()) {
            String token = Base64.getEncoder().encodeToString((pk + ":" + sk).getBytes(StandardCharsets.UTF_8));
            authHeader = "Basic " + token;
        } else if (explicitHeader != null && !explicitHeader.isBlank()) {
            authHeader = explicitHeader;
        }

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(5000);
        requestFactory.setReadTimeout(5000);

        this.enabled = !authHeader.isBlank();
        this.restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .baseUrl(baseUrl)
                .defaultHeader("Authorization", authHeader)
                .build();
    }

    /**
     * Convenience overload that automatically merges {@link EvalAssertion.Result}
     * diagnostics (missCategory, cosineSimilarity, matchedSentence, failureReason)
     * into the Langfuse trace metadata, tags, and score payload.
     */
    public void recordEval(
            String evalName,
            String input,
            String output,
            String metricName,
            EvalAssertion.Result assertionResult,
            Map<String, Object> provenanceMetadata
    ) {
        Map<String, Object> mergedMetadata = new LinkedHashMap<>();
        if (provenanceMetadata != null) {
            mergedMetadata.putAll(provenanceMetadata);
        }
        if (assertionResult.traceMetadata() != null) {
            mergedMetadata.putAll(assertionResult.traceMetadata());
        }
        mergedMetadata.put("passed", assertionResult.passed());
        mergedMetadata.put("missCategory", assertionResult.missCategory().name());

        String resolvedComment = (assertionResult.failureReason() != null && !assertionResult.failureReason().isBlank())
                ? "[" + assertionResult.missCategory().name() + "] " + assertionResult.failureReason()
                : "[" + assertionResult.missCategory().name() + "] Passed";

        recordEval(
                evalName,
                input,
                output,
                metricName,
                assertionResult.score(),
                resolvedComment,
                mergedMetadata
        );
    }

    public void recordEval(
            String evalName,
            String input,
            String output,
            String metricName,
            double score,
            String comment,
            Map<String, Object> metadata
    ) {
        if (!enabled) return;

        String traceId = UUID.randomUUID().toString();
        String now = Instant.now().toString();

        List<String> tags = new ArrayList<>(List.of("aiops-context-starter", "ci-eval", "live-mem0"));
        if (metadata != null && metadata.get("missCategory") != null) {
            String missCategory = String.valueOf(metadata.get("missCategory"));
            if (!missCategory.isBlank() && !"NONE".equals(missCategory)) {
                tags.add("miss:" + missCategory);
            }
        }

        Map<String, Object> traceBody = new LinkedHashMap<>();
        traceBody.put("id", traceId);
        traceBody.put("name", evalName);
        traceBody.put("input", input);
        traceBody.put("output", output);
        traceBody.put("tags", tags);
        if (metadata != null && !metadata.isEmpty()) {
            traceBody.put("metadata", metadata);
        }

        Map<String, Object> scoreBody = new LinkedHashMap<>();
        scoreBody.put("id", UUID.randomUUID().toString());
        scoreBody.put("traceId", traceId);
        scoreBody.put("name", metricName);
        scoreBody.put("value", score);
        if (comment != null && !comment.isBlank()) {
            scoreBody.put("comment", comment);
        }

        Map<String, Object> batch = Map.of(
                "batch", List.of(
                        Map.of(
                                "id", UUID.randomUUID().toString(),
                                "timestamp", now,
                                "type", "trace-create",
                                "body", traceBody
                        ),
                        Map.of(
                                "id", UUID.randomUUID().toString(),
                                "timestamp", now,
                                "type", "score-create",
                                "body", scoreBody
                        )
                )
        );

        restClient.post()
                .uri("/api/public/ingestion")
                .contentType(MediaType.APPLICATION_JSON)
                .body(batch)
                .retrieve()
                .toBodilessEntity();
    }
}
