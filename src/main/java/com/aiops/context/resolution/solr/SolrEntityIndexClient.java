package com.aiops.context.resolution.solr;

import com.aiops.context.resolution.CompositeEntity;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import java.net.http.HttpClient;
import java.time.Duration;

/**
 * Lightweight Spring RestClient integration with Apache Solr (:8983) for
 * domain-agnostic entity indexing, candidate blocking, and fuzzy BM25 scoring.
 */
public class SolrEntityIndexClient {

    private static final Logger log = LoggerFactory.getLogger(SolrEntityIndexClient.class);

    private final RestClient restClient;
    private final String coreName;

    public SolrEntityIndexClient(String baseUrl, String coreName) {
        HttpClient http1Client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(new JdkClientHttpRequestFactory(http1Client))
                .build();
        this.coreName = coreName;
    }

    public <C> void upsertEntity(
            String sessionId,
            CompositeEntity<C> entity,
            Map<String, Object> blockingKeys
    ) {
        try {
            String blockingText = blockingKeys.entrySet().stream()
                    .map(e -> e.getKey() + ":" + e.getValue() + " " + e.getValue())
                    .collect(Collectors.joining(" "));

            String overflowText = String.join(" ", entity.overflowContext());

            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("id", entity.entityId());
            doc.put("session_id_s", sessionId);
            doc.put("domain_type_s", entity.domainType());
            doc.put("status_s", entity.status().name());
            doc.put("blocking_text_t", blockingText);
            doc.put("overflow_text_t", overflowText);
            doc.put("confidence_d", entity.confidence());
            doc.put("asserted_at_dt", entity.assertedAt().toString());

            restClient.post()
                    .uri("/solr/{core}/update?commitWithin=200", coreName)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(List.of(doc))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception ex) {
            log.warn("Non-fatal Solr upsert failure for entityId={}: {}", entity.entityId(), ex.getMessage());
        }
    }

    public Map<String, Double> searchCandidateScores(
            String domainType,
            String sessionId,
            Map<String, Object> blockingKeys,
            List<String> overflowContext,
            int maxRows
    ) {
        try {
            String terms = blockingKeys.values().stream()
                    .map(v -> sanitize(String.valueOf(v)))
                    .filter(s -> !s.isBlank())
                    .flatMap(phrase -> java.util.Arrays.stream(phrase.split("\\s+")))
                    .filter(token -> token.length() >= 3)
                    .map(token -> "(blocking_text_t:" + token + "^2.0 OR blocking_text_t:" + token + "~1)")
                    .collect(Collectors.joining(" OR "));


            if (terms.isBlank()) {
                return Map.of();
            }

            String fq = "domain_type_s:\"" + sanitize(domainType) + "\""
                    + (sessionId != null && !sessionId.isBlank()
                    ? " AND session_id_s:\"" + sanitize(sessionId) + "\""
                    : "");

            JsonNode root = restClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/solr/{core}/select")
                            .queryParam("q", terms)
                            .queryParam("fq", fq)
                            .queryParam("fl", "id,score")
                            .queryParam("rows", maxRows)
                            .queryParam("wt", "json")
                            .build(coreName))
                    .retrieve()
                    .body(JsonNode.class);

            if (root == null || !root.has("response")) {
                return Map.of();
            }

            JsonNode response = root.get("response");
            double maxScore = response.path("maxScore").asDouble(0.0);
            if (maxScore <= 0.0) {
                return Map.of();
            }

            Map<String, Double> scores = new LinkedHashMap<>();
            for (JsonNode doc : response.path("docs")) {
                String id = doc.path("id").asText();
                double rawScore = doc.path("score").asDouble(0.0);
                scores.put(id, Math.min(1.0, rawScore / maxScore));
            }
            return scores;
        } catch (Exception ex) {
            log.warn("Solr candidate search unavailable (failing open to in-memory scorer): {}", ex.getMessage());
            return Map.of();
        }
    }

    private static String sanitize(String input) {
        return input.replaceAll("[^a-zA-Z0-9_.\\-: ]", " ").trim();
    }

}
