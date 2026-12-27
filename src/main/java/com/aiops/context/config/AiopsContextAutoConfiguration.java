package com.aiops.context.config;

import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.bus.BlackboardWorkerLoop;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.repository.BlackboardRepository;
import com.aiops.context.blackboard.repository.RedisBlackboardRepository;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.evals.LangfuseEvalReporter;
import com.aiops.context.evals.SemanticAssertionEvaluator;
import com.aiops.context.memory.LongTermMemoryStore;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.memory.NoOpMemoryStore;
import com.aiops.context.observability.LangfuseObservationHandler;
import com.aiops.context.observability.LangfuseObservationPredicate;
import com.aiops.context.observability.LangfuseSpanObservationFilter;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.observation.aop.ObservedAspect;
import io.opentelemetry.api.trace.Span;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

@AutoConfiguration(afterName = {
        "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
        "org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration"
})
@EnableConfigurationProperties(AiopsContextProperties.class)
public class AiopsContextAutoConfiguration {

    // --- Layer 2: Long-Term Episodic Memory ---

    @Bean
    @ConditionalOnMissingBean(LongTermMemoryStore.class)
    @ConditionalOnProperty(prefix = "aiops.mem0", name = "enabled", havingValue = "true", matchIfMissing = true)
    public LongTermMemoryStore mem0MemoryService(AiopsContextProperties properties) {
        return new Mem0MemoryService(properties.getMem0());
    }

    @Bean
    @ConditionalOnMissingBean(LongTermMemoryStore.class)
    @ConditionalOnProperty(prefix = "aiops.mem0", name = "enabled", havingValue = "false")
    public LongTermMemoryStore noOpMemoryStore() {
        return new NoOpMemoryStore();
    }

    // --- Layer 1: Langfuse OpenTelemetry Observability ---

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "aiops.langfuse", name = "enabled", havingValue = "true", matchIfMissing = true)
    public LangfuseObservationPredicate langfuseObservationPredicate(AiopsContextProperties properties) {
        return new LangfuseObservationPredicate(properties.getLangfuse());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(ChatModelObservationContext.class)
    @ConditionalOnProperty(prefix = "aiops.langfuse", name = "enabled", havingValue = "true", matchIfMissing = true)
    public LangfuseSpanObservationFilter langfuseSpanObservationFilter() {
        return new LangfuseSpanObservationFilter();
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass({ObservedAspect.class, Span.class})
    @ConditionalOnProperty(prefix = "aiops.langfuse", name = "enabled", havingValue = "true", matchIfMissing = true)
    public LangfuseObservationHandler langfuseObservationHandler() {
        return new LangfuseObservationHandler();
    }

    // --- Layer 3: Redis Stream Blackboard & State Orchestration ---

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({StringRedisTemplate.class, ObjectMapper.class})
    @ConditionalOnProperty(prefix = "aiops.blackboard", name = "enabled", havingValue = "true", matchIfMissing = true)
    public BlackboardStateStore blackboardStateStore(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            AiopsContextProperties properties
    ) {
        return new BlackboardStateStore(redisTemplate, objectMapper, properties.getBlackboard());
    }

    @Bean
    @ConditionalOnMissingBean(BlackboardRepository.class)
    @ConditionalOnBean(BlackboardStateStore.class)
    @ConditionalOnProperty(prefix = "aiops.blackboard", name = "enabled", havingValue = "true", matchIfMissing = true)
    public BlackboardRepository blackboardRepository(BlackboardStateStore stateStore) {
        return new RedisBlackboardRepository(stateStore);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({StringRedisTemplate.class, ObjectMapper.class})
    @ConditionalOnProperty(prefix = "aiops.blackboard", name = "enabled", havingValue = "true", matchIfMissing = true)
    public RedisStreamBlackboardBus redisStreamBlackboardBus(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            AiopsContextProperties properties
    ) {
        return new RedisStreamBlackboardBus(redisTemplate, objectMapper, properties.getBlackboard());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(RedisStreamBlackboardBus.class)
    @ConditionalOnProperty(prefix = "aiops.blackboard", name = "enabled", havingValue = "true", matchIfMissing = true)
    public BlackboardWorkerLoop blackboardWorkerLoop(
            RedisStreamBlackboardBus streamBus,
            List<BlackboardAgent> agents,
            AiopsContextProperties properties
    ) {
        return new BlackboardWorkerLoop(streamBus, agents, properties.getBlackboard().isWorkerEnabled());
    }

    // --- Evaluation & Semantic Assertion Support ---

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(EmbeddingModel.class)
    public SemanticAssertionEvaluator semanticAssertionEvaluator(
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            AiopsContextProperties properties
    ) {
        return new SemanticAssertionEvaluator(
                embeddingModelProvider.getIfAvailable(),
                properties.getEval().getSemanticThreshold(),
                properties.getEval().isPassOnSemanticMatch()
        );
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "aiops.langfuse", name = "enabled", havingValue = "true", matchIfMissing = true)
    public LangfuseEvalReporter langfuseEvalReporter(AiopsContextProperties properties) {
        return new LangfuseEvalReporter(properties.getLangfuse());
    }
}
