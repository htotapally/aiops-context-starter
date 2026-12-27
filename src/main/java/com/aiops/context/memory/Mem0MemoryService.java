package com.aiops.context.memory;

import com.aiops.context.config.AiopsContextProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

public class Mem0MemoryService implements LongTermMemoryStore {

    private static final Logger log = LoggerFactory.getLogger(Mem0MemoryService.class);

    private final RestClient restClient;
    private final AiopsContextProperties.Mem0 config;

    public Mem0MemoryService(AiopsContextProperties.Mem0 config) {
        this.config = config;
        this.restClient = RestClient.builder()
                .baseUrl(config.getBaseUrl())
                .build();
    }

    @Override
    public List<String> searchMemories(String userId, String query, int limit) {
        int effectiveLimit = (limit > 0) ? limit : config.getSearchLimit();

        Map<String, Object> body = Map.of(
                "query", query,
                "filters", Map.of("user_id", userId),
                "limit", effectiveLimit
        );

        Map<String, Object> response = restClient.post()
                .uri("/search")
                .body(body)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});

        if (response == null || !response.containsKey("results")) {
            return List.of();
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");

        List<String> filtered = results.stream()
                .filter(r -> {
                    Object scoreObj = r.get("score");
                    double score = (scoreObj instanceof Number n) ? n.doubleValue() : 1.0;
                    return score >= config.getMinScore();
                })
                .map(r -> String.valueOf(r.getOrDefault("memory", "")))
                .filter(s -> !s.isBlank())
                .limit(effectiveLimit)
                .toList();

        log.debug("[Mem0MemoryService] Kept {}/{} memories (minScore={}, limit={}) for user={}",
                filtered.size(), results.size(), config.getMinScore(), effectiveLimit, userId);

        return filtered;
    }

    @Override
    public List<String> getAllMemories(String userId) {
        Map<String, Object> response = restClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/memories")
                        .queryParam("user_id", userId)
                        .build())
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});

        if (response == null || !response.containsKey("results")) {
            return List.of();
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
        return results.stream()
                .map(r -> String.valueOf(r.getOrDefault("memory", "")))
                .filter(s -> !s.isBlank())
                .toList();
    }

    @Override
    public void addConversationTurn(String userId, String userPrompt, String assistantReply) {
        if (userPrompt == null || userPrompt.isBlank()) {
            return;
        }
        List<Map<String, String>> messages = (config.isUserOnlyWrites() || assistantReply == null || assistantReply.isBlank())
                ? List.of(Map.of("role", "user", "content", userPrompt))
                : List.of(
                        Map.of("role", "user", "content", userPrompt),
                        Map.of("role", "assistant", "content", assistantReply)
                );

        Map<String, Object> body = Map.of(
                "user_id", userId,
                "messages", messages
        );

        restClient.post()
                .uri("/memories")
                .body(body)
                .retrieve()
                .toBodilessEntity();
    }
    
    @Override
    public void deleteUserMemories(String userId) {
        if (userId == null || userId.isBlank()) return;
        try {
            restClient.delete()
                    .uri(uriBuilder -> uriBuilder.path("/memories").queryParam("user_id", userId).build())
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.warn("Mem0 cleanup failed for userId={}: {}", userId, e.getMessage());
        }
    }
    
}
