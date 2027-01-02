package com.aiops.context.memory;

import com.aiops.context.memory.TriModalInspectorService.ChannelMessageEvent;
import com.aiops.context.memory.TriModalInspectorService.TriModalQueryResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@RestController
@RequestMapping("/api/channels")
public class ChannelChatController {

    private static final Logger log = LoggerFactory.getLogger(ChannelChatController.class);
    private static final int MAX_HISTORY_PER_CHANNEL = 50;

    public record PostChannelMessageRequest(String speakerId, String text) {}

    private final TriModalInspectorService inspectorService;
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> channelEmitters = new ConcurrentHashMap<>();
    private final Map<String, List<ChannelMessageEvent>> channelHistory = new ConcurrentHashMap<>();

    public ChannelChatController(TriModalInspectorService inspectorService) {
        this.inspectorService = inspectorService;
    }

    @PostMapping("/{channelId}/messages")
    public ResponseEntity<ChannelMessageEvent> postMessage(
            @PathVariable("channelId") String channelId,
            @RequestBody PostChannelMessageRequest request
    ) {
        if (request == null || request.text() == null || request.text().isBlank()) {
            throw new IllegalArgumentException("Message text must not be blank");
        }
        String safeChannel = normalizeChannel(channelId);
        ChannelMessageEvent event = inspectorService.ingestMessage(
                safeChannel,
                request.speakerId(),
                request.text()
        );

        List<ChannelMessageEvent> history = channelHistory.computeIfAbsent(safeChannel, k -> new ArrayList<>());
        synchronized (history) {
            if (history.size() >= MAX_HISTORY_PER_CHANNEL) {
                history.remove(0);
            }
            history.add(event);
        }

        broadcast(safeChannel, "message", event);
        return ResponseEntity.ok(event);
    }

    @GetMapping("/{channelId}/query")
    public ResponseEntity<TriModalQueryResult> queryStores(
            @PathVariable("channelId") String channelId,
            @RequestParam("q") String q,
            @RequestParam(name = "limit", defaultValue = "5") int limit
    ) {
        if (q == null || q.isBlank()) {
            throw new IllegalArgumentException("Query parameter 'q' must not be blank");
        }
        String safeChannel = normalizeChannel(channelId);
        TriModalQueryResult result = inspectorService.queryTriModal(safeChannel, q.trim(), limit);
        broadcast(safeChannel, "query_result", result);
        return ResponseEntity.ok(result);
    }

    @GetMapping("/{channelId}/history")
    public ResponseEntity<List<ChannelMessageEvent>> getHistory(@PathVariable("channelId") String channelId) {
        String safeChannel = normalizeChannel(channelId);
        List<ChannelMessageEvent> history = channelHistory.getOrDefault(safeChannel, List.of());
        synchronized (history) {
            return ResponseEntity.ok(List.copyOf(history));
        }
    }

    @GetMapping(value = "/{channelId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChannel(@PathVariable("channelId") String channelId) {
        String safeChannel = normalizeChannel(channelId);
        SseEmitter emitter = new SseEmitter(0L);

        CopyOnWriteArrayList<SseEmitter> emitters = channelEmitters.computeIfAbsent(
                safeChannel, k -> new CopyOnWriteArrayList<>()
        );
        emitters.add(emitter);

        Runnable cleanup = () -> emitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        try {
            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(Map.of(
                            "channelId", safeChannel,
                            "activeSubscribers", emitters.size(),
                            "timestamp", Instant.now().toString()
                    )));
        } catch (IOException ex) {
            cleanup.run();
        }
        return emitter;
    }

    @Scheduled(fixedRate = 25_000)
    public void sendHeartbeats() {
        channelEmitters.forEach((channelId, emitters) -> {
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().comment("heartbeat"));
                } catch (IOException ex) {
                    emitters.remove(emitter);
                }
            }
        });
    }

    private void broadcast(String channelId, String eventName, Object payload) {
        List<SseEmitter> emitters = channelEmitters.get(channelId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(payload));
            } catch (IOException ex) {
                log.debug("Removing stale SSE emitter for channel={}", channelId);
                emitters.remove(emitter);
            }
        }
    }

    private static String normalizeChannel(String channelId) {
        return (channelId == null || channelId.isBlank()) ? "general" : channelId.trim().toLowerCase();
    }
}
