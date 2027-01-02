package com.aiops.context.memory;

import com.aiops.context.resolution.CompositeEntity;
import com.aiops.context.resolution.solr.SolrEntityIndexClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class TriModalInspectorService {

    private static final Logger log = LoggerFactory.getLogger(TriModalInspectorService.class);
    private static final String DOMAIN_CHANNEL_TURN = "channel_turn";

    public record StoreWriteTelemetry(
            String store,
            boolean written,
            long latencyMs,
            String status,
            Map<String, Object> payload
    ) {}

    public record ChannelMessageEvent(
            String messageId,
            String channelId,
            String speakerId,
            String text,
            Instant timestamp,
            SalienceNoiseFilter.FilterDecision filterDecision,
            Map<String, StoreWriteTelemetry> storeWrites
    ) {}

    public record StoreHit(
            String id,
            String content,
            double score
    ) {}

    public record StoreReadTelemetry(
            String store,
            long latencyMs,
            int hitCount,
            List<StoreHit> hits
    ) {}

    public record TriModalQueryResult(
            String channelId,
            String query,
            long totalLatencyMs,
            StoreReadTelemetry solr,
            StoreReadTelemetry vector,
            StoreReadTelemetry graphiti,
            List<String> mergedContext
    ) {}

    private final SalienceNoiseFilter noiseFilter;
    private final SolrEntityIndexClient solrClient;
    private final LongTermMemoryStore vectorStore;
    private final GraphitiMemoryService graphitiService;
    private final ExecutorService vtExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public TriModalInspectorService(
            SalienceNoiseFilter noiseFilter,
            ObjectProvider<SolrEntityIndexClient> solrClientProvider,
            LongTermMemoryStore vectorStore,
            ObjectProvider<GraphitiMemoryService> graphitiProvider,
            String solrBaseUrl,
            String solrCoreName,
            String graphitiBaseUrl
    ) {
        this.noiseFilter = noiseFilter;
        this.solrClient = solrClientProvider.getIfAvailable(
                () -> new SolrEntityIndexClient(solrBaseUrl, solrCoreName)
        );
        this.vectorStore = vectorStore;
        this.graphitiService = graphitiProvider.getIfAvailable(
                () -> new GraphitiMemoryService(graphitiBaseUrl, 5, true)
        );
    }
    public ChannelMessageEvent ingestMessage(String channelId, String speakerId, String rawText) {
        String safeChannel = (channelId == null || channelId.isBlank()) ? "general" : channelId.trim();
        String safeSpeaker = (speakerId == null || speakerId.isBlank()) ? "alice" : speakerId.trim();
        String messageId = UUID.randomUUID().toString();
        Instant now = Instant.now();

        SalienceNoiseFilter.FilterDecision decision = noiseFilter.evaluate(safeChannel, rawText);

        if (!decision.accepted()) {
            Map<String, StoreWriteTelemetry> skipped = new LinkedHashMap<>();
            skipped.put("solr", new StoreWriteTelemetry("Solr", false, 0L, "SKIPPED (" + decision.reason() + ")", Map.of()));
            skipped.put("vector", new StoreWriteTelemetry("Vector (Mem0)", false, 0L, "SKIPPED (" + decision.reason() + ")", Map.of()));
            skipped.put("graphiti", new StoreWriteTelemetry("Graphiti (FalkorDB)", false, 0L, "SKIPPED (" + decision.reason() + ")", Map.of()));
            return new ChannelMessageEvent(messageId, safeChannel, safeSpeaker, rawText, now, decision, skipped);
        }

        String attributedTurn = "[" + safeSpeaker + "]: " + rawText;
        String tenantGroup = "channel:" + safeChannel;

        CompletableFuture<StoreWriteTelemetry> solrFuture = CompletableFuture.supplyAsync(
                () -> writeSolr(safeChannel, safeSpeaker, rawText, now), vtExecutor
        );
        CompletableFuture<StoreWriteTelemetry> vectorFuture = CompletableFuture.supplyAsync(
                () -> writeVector(tenantGroup, safeSpeaker, attributedTurn), vtExecutor
        );
        CompletableFuture<StoreWriteTelemetry> graphitiFuture = CompletableFuture.supplyAsync(
                () -> writeGraphiti(tenantGroup, safeSpeaker, attributedTurn, now), vtExecutor
        );

        CompletableFuture.allOf(solrFuture, vectorFuture, graphitiFuture).join();

        Map<String, StoreWriteTelemetry> writes = new LinkedHashMap<>();
        writes.put("solr", solrFuture.join());
        writes.put("vector", vectorFuture.join());
        writes.put("graphiti", graphitiFuture.join());

        return new ChannelMessageEvent(messageId, safeChannel, safeSpeaker, rawText, now, decision, writes);
    }

    public TriModalQueryResult queryTriModal(String channelId, String query, int limit) {
        String safeChannel = (channelId == null || channelId.isBlank()) ? "general" : channelId.trim();
        String tenantGroup = "channel:" + safeChannel;
        int effectiveLimit = limit > 0 ? limit : 5;
        long totalStart = System.nanoTime();

        CompletableFuture<StoreReadTelemetry> solrFuture = CompletableFuture.supplyAsync(
                () -> readSolr(safeChannel, query, effectiveLimit), vtExecutor
        );
        CompletableFuture<StoreReadTelemetry> vectorFuture = CompletableFuture.supplyAsync(
                () -> readVector(tenantGroup, query, effectiveLimit), vtExecutor
        );
        CompletableFuture<StoreReadTelemetry> graphitiFuture = CompletableFuture.supplyAsync(
                () -> readGraphiti(tenantGroup, query, effectiveLimit), vtExecutor
        );

        CompletableFuture.allOf(solrFuture, vectorFuture, graphitiFuture).join();

        StoreReadTelemetry solr = solrFuture.join();
        StoreReadTelemetry vector = vectorFuture.join();
        StoreReadTelemetry graphiti = graphitiFuture.join();

        List<String> merged = new ArrayList<>();
        graphiti.hits().forEach(h -> merged.add("[Graph] " + h.content()));
        vector.hits().forEach(h -> merged.add("[Vector] " + h.content()));
        solr.hits().forEach(h -> merged.add("[Solr] " + h.content() + " (score=" + String.format("%.2f", h.score()) + ")"));

        long totalMs = (System.nanoTime() - totalStart) / 1_000_000L;
        return new TriModalQueryResult(safeChannel, query, totalMs, solr, vector, graphiti, merged);
    }

    private StoreWriteTelemetry writeSolr(String channelId, String speakerId, String text, Instant now) {
        long start = System.nanoTime();
        Map<String, Object> blockingKeys = Map.of(
                "speaker", speakerId,
                "utterance", text
        );
        Map<String, String> provenance = Map.of(
                "channelId", channelId,
                "speakerId", speakerId
        );
        CompositeEntity<Map<String, String>> entity = CompositeEntity.proposed(
                DOMAIN_CHANNEL_TURN,
                Map.of("speakerId", speakerId, "text", text),
                List.of(text),
                1.0,
                now,
                provenance
        );
        try {
            solrClient.upsertEntity(channelId, entity, blockingKeys);
            long ms = (System.nanoTime() - start) / 1_000_000L;
            return new StoreWriteTelemetry("Solr", true, ms, "INDEXED", Map.of(
                    "entityId", entity.entityId(),
                    "session_id_s", channelId,
                    "speaker_s", speakerId,
                    "blocking_text_t", text
            ));
        } catch (Exception ex) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            return new StoreWriteTelemetry("Solr", false, ms, "ERROR: " + ex.getMessage(), Map.of());
        }
    }

    private StoreWriteTelemetry writeVector(String tenantGroup, String speakerId, String attributedTurn) {
        long start = System.nanoTime();
        try {
            vectorStore.addConversationTurn(tenantGroup, attributedTurn, "");
            long ms = (System.nanoTime() - start) / 1_000_000L;
            return new StoreWriteTelemetry("Vector (Mem0)", true, ms, "EMBEDDED", Map.of(
                    "user_id", tenantGroup,
                    "speaker", speakerId,
                    "text", attributedTurn
            ));
        } catch (Exception ex) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            return new StoreWriteTelemetry("Vector (Mem0)", false, ms, "ERROR: " + ex.getMessage(), Map.of());
        }
    }

    private StoreWriteTelemetry writeGraphiti(String tenantGroup, String speakerId, String attributedTurn, Instant now) {
        long start = System.nanoTime();
        try {
            graphitiService.addEpisodeAt(tenantGroup, attributedTurn, now);
            long ms = (System.nanoTime() - start) / 1_000_000L;
            return new StoreWriteTelemetry("Graphiti (FalkorDB)", true, ms, "EPISODE_COMMITTED", Map.of(
                    "group_id", tenantGroup,
                    "speaker", speakerId,
                    "episode", attributedTurn,
                    "reference_time", now.toString()
            ));
        } catch (Exception ex) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            return new StoreWriteTelemetry("Graphiti (FalkorDB)", false, ms, "ERROR: " + ex.getMessage(), Map.of());
        }
    }

    private StoreReadTelemetry readSolr(String channelId, String query, int limit) {
        long start = System.nanoTime();
        try {
            Map<String, Double> scores = solrClient.searchCandidateScores(
                    DOMAIN_CHANNEL_TURN,
                    channelId,
                    Map.of("utterance", query),
                    List.of(query),
                    limit
            );
            List<StoreHit> hits = scores.entrySet().stream()
                    .map(e -> new StoreHit(e.getKey(), "Solr Doc " + e.getKey(), e.getValue()))
                    .toList();
            long ms = (System.nanoTime() - start) / 1_000_000L;
            return new StoreReadTelemetry("Solr", ms, hits.size(), hits);
        } catch (Exception ex) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            log.warn("Solr query failed: {}", ex.getMessage());
            return new StoreReadTelemetry("Solr", ms, 0, List.of());
        }
    }

    private StoreReadTelemetry readVector(String tenantGroup, String query, int limit) {
        long start = System.nanoTime();
        try {
            List<Mem0MemoryService.ScoredMemory> results = vectorStore.searchMemoriesWithScores(tenantGroup, query, limit);
            List<StoreHit> hits = new ArrayList<>();
            for (int i = 0; i < results.size(); i++) {
                Mem0MemoryService.ScoredMemory m = results.get(i);
                hits.add(new StoreHit("vec-" + (i + 1), m.memory(), m.score()));
            }
            long ms = (System.nanoTime() - start) / 1_000_000L;
            return new StoreReadTelemetry("Vector (Mem0)", ms, hits.size(), hits);
        } catch (Exception ex) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            log.warn("Vector query failed: {}", ex.getMessage());
            return new StoreReadTelemetry("Vector (Mem0)", ms, 0, List.of());
        }
    }

    private StoreReadTelemetry readGraphiti(String tenantGroup, String query, int limit) {
        long start = System.nanoTime();
        try {
            List<String> facts = graphitiService.searchMemories(tenantGroup, query, limit);
            List<StoreHit> hits = new ArrayList<>();
            for (int i = 0; i < facts.size(); i++) {
                hits.add(new StoreHit("edge-" + (i + 1), facts.get(i), 1.0));
            }
            long ms = (System.nanoTime() - start) / 1_000_000L;
            return new StoreReadTelemetry("Graphiti (FalkorDB)", ms, hits.size(), hits);
        } catch (Exception ex) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            log.warn("Graphiti query failed: {}", ex.getMessage());
            return new StoreReadTelemetry("Graphiti (FalkorDB)", ms, 0, List.of());
        }
    }
}
