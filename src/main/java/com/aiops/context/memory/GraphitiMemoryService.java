package com.aiops.context.memory;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

public class GraphitiMemoryService implements LongTermMemoryStore {

    private static final Logger log = LoggerFactory.getLogger(GraphitiMemoryService.class);

    private final RestTemplate restTemplate;
    private final String baseUrl;
    private final int searchLimit;
    private final boolean userOnlyWrites;

    public GraphitiMemoryService(String baseUrl, int searchLimit, boolean userOnlyWrites) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.searchLimit = searchLimit > 0 ? searchLimit : 5;
        this.userOnlyWrites = userOnlyWrites;
        this.restTemplate = buildHttp11RestTemplate();
    }

    private static RestTemplate buildHttp11RestTemplate() {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(240));
        return new RestTemplate(factory);
    }

    @Override
    public void addConversationTurn(String userId, String userMessage, String assistantReply) {
        if (userId == null || userId.isBlank() || userMessage == null || userMessage.isBlank()) {
            return;
        }
        String episodeBody = userOnlyWrites || assistantReply == null || assistantReply.isBlank()
                ? "User: " + userMessage
                : "User: " + userMessage + "\nAssistant: " + assistantReply;

        addEpisodeAt(userId, episodeBody, Instant.now());
    }

    /**
     * Bi-temporal ingestion overload allowing explicit referenceTime for temporal invalidation benchmarks.
     */
    public void addEpisodeAt(String userId, String episodeBody, Instant referenceTime) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("user_id", userId);
        payload.put("content", episodeBody);
        payload.put("source_description", "aiops_context_turn");
        payload.put("reference_time", (referenceTime != null ? referenceTime : Instant.now()).toString());

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        try {
            restTemplate.exchange(
                    baseUrl + "/episodes",
                    HttpMethod.POST,
                    new HttpEntity<>(payload, headers),
                    new ParameterizedTypeReference<Map<String, Object>>() {}
            );
        } catch (Exception ex) {
            log.warn("[GraphitiMemoryService] Failed ingesting episode for user={}: {}", userId, ex.getMessage());
        }
    }

    public List<String> searchMemories(String userId, String query) {
        return searchMemories(userId, query, searchLimit);
    }

    @Override
    public List<String> searchMemories(String userId, String query, int limit) {
        if (userId == null || userId.isBlank() || query == null || query.isBlank()) {
            return Collections.emptyList();
        }
        int effectiveLimit = limit > 0 ? limit : searchLimit;
        Map<String, Object> payload = Map.of(
                "user_id", userId,
                "query", query,
                "limit", effectiveLimit
        );

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        try {
            ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                    baseUrl + "/search",
                    HttpMethod.POST,
                    new HttpEntity<>(payload, headers),
                    new ParameterizedTypeReference<>() {}
            );
            Map<String, Object> body = response.getBody();
            if (body == null || !(body.get("results") instanceof List<?> items)) {
                return Collections.emptyList();
            }
            List<String> facts = new ArrayList<>();
            for (Object item : items) {
                if (item instanceof Map<?, ?> entry && entry.get("memory") != null) {
                    facts.add(entry.get("memory").toString());
                }
            }
            return facts;
        } catch (Exception ex) {
            log.warn("[GraphitiMemoryService] Search failed for user={}: {}", userId, ex.getMessage());
            return Collections.emptyList();
        }
    }

    @Override
    public List<String> getAllMemories(String userId) {
        return searchMemories(userId, "user facts preferences locations routes", Math.max(searchLimit, 10));
    }

}
