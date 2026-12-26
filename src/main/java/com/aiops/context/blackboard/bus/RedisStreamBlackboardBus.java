package com.aiops.context.blackboard.bus;

import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.config.AiopsContextProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.*;

public class RedisStreamBlackboardBus {

    private static final Logger log = LoggerFactory.getLogger(RedisStreamBlackboardBus.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AiopsContextProperties.Blackboard config;

    public RedisStreamBlackboardBus(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this(redisTemplate, objectMapper, new AiopsContextProperties.Blackboard());
    }

    public RedisStreamBlackboardBus(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            AiopsContextProperties.Blackboard config
    ) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.config = config;
    }

    public String sessionStreamKey(String userId, String sessionId) {
        String safeUser = (userId == null || userId.isBlank()) ? "anonymous" : userId;
        return config.getSessionStreamPrefix() + safeUser + ":" + sessionId;
    }

    public void ensureConsumerGroup(String streamKey, String groupName) {
        try {
            redisTemplate.opsForStream().createGroup(streamKey, ReadOffset.from("0"), groupName);
        } catch (Exception e) {
            if (e.getMessage() == null || !e.getMessage().contains("BUSYGROUP")) {
                log.debug("Consumer group init note for {}: {}", streamKey, e.getMessage());
            }
        }
    }

    public RecordId publish(BlackboardEvent event) {
        try {
            String eventJson = objectMapper.writeValueAsString(event);
            String traceparent = !event.traceparent().isBlank() ? event.traceparent() : currentTraceparent();
            Map<String, String> fields = Map.of(
                    "eventId", event.eventId(), "sessionId", event.sessionId(),
                    "userId", event.userId(), "type", event.type(),
                    "sourceAgent", event.sourceAgent(), "traceparent", traceparent,
                    "payload", eventJson
            );
            String perSessionKey = sessionStreamKey(event.userId(), event.sessionId());
            redisTemplate.opsForStream().add(
                    StreamRecords.string(fields).withStreamKey(perSessionKey),
                    XAddOptions.maxlen(500).approximateTrimming(true));
            redisTemplate.expire(perSessionKey, config.getSessionStreamTtl());

            String globalStream = config.getGlobalStreamKey();
            String workerGroup = config.getConsumerGroup();
            ensureConsumerGroup(globalStream, workerGroup);
            return redisTemplate.opsForStream().add(
                    StreamRecords.string(fields).withStreamKey(globalStream),
                    XAddOptions.maxlen(5000).approximateTrimming(true));
        } catch (Exception e) {
            throw new IllegalStateException("Failed publishing BlackboardEvent to Redis Stream", e);
        }
    }

    public List<MapRecord<String, String, String>> readBatch(String consumerName, int count, Duration blockTimeout) {
        String globalStream = config.getGlobalStreamKey();
        String workerGroup = config.getConsumerGroup();
        ensureConsumerGroup(globalStream, workerGroup);
        return castRecords(redisTemplate.opsForStream().read(
                Consumer.from(workerGroup, consumerName),
                StreamReadOptions.empty().count(count).block(blockTimeout),
                StreamOffset.create(globalStream, ReadOffset.lastConsumed())));
    }

    public long acknowledge(RecordId recordId) {
        Long acked = redisTemplate.opsForStream().acknowledge(
                config.getGlobalStreamKey(), config.getConsumerGroup(), recordId);
        return acked != null ? acked : 0L;
    }

    public List<MapRecord<String, String, String>> reclaimStaleMessages(String recoveryConsumerName, Duration minIdleTime) {
        String globalStream = config.getGlobalStreamKey();
        String workerGroup = config.getConsumerGroup();
        ensureConsumerGroup(globalStream, workerGroup);
        PendingMessages pending = redisTemplate.opsForStream().pending(
                globalStream, workerGroup, Range.unbounded(), 100L);
        if (pending.isEmpty()) return List.of();
        RecordId[] staleIds = pending.stream()
                .filter(pm -> pm.getElapsedTimeSinceLastDelivery().compareTo(minIdleTime) >= 0)
                .map(PendingMessage::getId)
                .toArray(RecordId[]::new);
        if (staleIds.length == 0) return List.of();
        return castRecords(redisTemplate.opsForStream().claim(
                globalStream, workerGroup, recoveryConsumerName, minIdleTime, staleIds));
    }

    public BlackboardEvent deserialize(MapRecord<String, String, String> record) {
        try {
            return objectMapper.readValue(record.getValue().get("payload"), BlackboardEvent.class);
        } catch (Exception e) {
            throw new IllegalStateException("Failed deserializing BlackboardEvent from stream record " + record.getId(), e);
        }
    }

    private List<MapRecord<String, String, String>> castRecords(List<MapRecord<String, Object, Object>> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<MapRecord<String, String, String>> out = new ArrayList<>(raw.size());
        for (MapRecord<String, Object, Object> rec : raw) {
            Map<String, String> strMap = new LinkedHashMap<>();
            rec.getValue().forEach((k, v) -> strMap.put(String.valueOf(k), String.valueOf(v)));
            out.add(StreamRecords.string(strMap).withStreamKey(rec.getStream()).withId(rec.getId()));
        }
        return out;
    }

    private String currentTraceparent() {
        SpanContext ctx = Span.current().getSpanContext();
        return !ctx.isValid() ? "" : "00-" + ctx.getTraceId() + "-" + ctx.getSpanId() + "-" + ctx.getTraceFlags().asHex();
    }
}
