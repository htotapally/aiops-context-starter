package com.aiops.context.config;

import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.agent.EvalFanoutBlackboardAgent;
import com.aiops.context.blackboard.bus.BlackboardWorkerLoop;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.repository.BlackboardRepository;
import com.aiops.context.blackboard.repository.RedisBlackboardRepository;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.evals.LangfuseEvalReporter;
import com.aiops.context.evals.SemanticAssertionEvaluator;
import com.aiops.context.extraction.CompositeEntityExtractor;
import com.aiops.context.extraction.EntityExtractionBlackboardAgent;
import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.hitl.HitlPolicyFlyweightFactory;
import com.aiops.context.memory.ChannelChatController;
import com.aiops.context.memory.GraphitiMemoryService;
import com.aiops.context.memory.LongTermMemoryStore;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.memory.NoOpMemoryStore;
import com.aiops.context.memory.SalienceNoiseFilter;
import com.aiops.context.memory.TriModalInspectorService;
import com.aiops.context.observability.LangfuseObservationHandler;
import com.aiops.context.observability.LangfuseObservationPredicate;
import com.aiops.context.observability.LangfuseSpanObservationFilter;
import com.aiops.context.resolution.solr.SolrEntityIndexClient;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.observation.aop.ObservedAspect;
import io.opentelemetry.api.trace.Span;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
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
    
    @Bean
    @ConditionalOnMissingBean
    public HitlPolicyFlyweightFactory hitlPolicyFlyweightFactory() {
        return new HitlPolicyFlyweightFactory();
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({BlackboardStateStore.class, RedisStreamBlackboardBus.class})
    @ConditionalOnProperty(prefix = "aiops.eval", name = "blackboard-fanout-enabled", havingValue = "true", matchIfMissing = true)
    public EvalFanoutBlackboardAgent evalFanoutBlackboardAgent(
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            HitlPolicyFlyweightFactory hitlFactory
    ) {
        String ragasUrl = System.getenv().getOrDefault("RAGAS_AGENT_URL", "http://localhost:8101");
        String deepEvalUrl = System.getenv().getOrDefault("DEEPEVAL_AGENT_URL", "http://localhost:8102");
        return new EvalFanoutBlackboardAgent(stateStore, streamBus, hitlFactory, ragasUrl, deepEvalUrl);
    }
    
    @Bean
    @ConditionalOnBean(EntityExtractor.class)
    public <T> EntityExtractionBlackboardAgent<T> entityExtractionBlackboardAgent(
            List<EntityExtractor<T>> extractors,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            HitlPolicyFlyweightFactory hitlFactory,
            ObjectProvider<Mem0MemoryService> memoryServiceProvider
    ) {
        CompositeEntityExtractor<T> composite = new CompositeEntityExtractor<>(
                extractors,
                CompositeEntityExtractor.Mode.PARALLEL_QUORUM,
                0.88
        );
        return new EntityExtractionBlackboardAgent<>(
                composite,
                stateStore,
                streamBus,
                hitlFactory,
                memoryServiceProvider.getIfAvailable()
        );
    }
    
    @Bean
    @ConditionalOnMissingBean
    public SalienceNoiseFilter salienceNoiseFilter() {
        return new SalienceNoiseFilter();
    }    
    
    @Bean
    @ConditionalOnMissingBean
    public TriModalInspectorService triModalInspectorService(
            SalienceNoiseFilter salienceNoiseFilter,
            ObjectProvider<SolrEntityIndexClient> solrClientProvider,
            LongTermMemoryStore vectorStore,
            ObjectProvider<GraphitiMemoryService> graphitiProvider,
            @Value("${SOLR_BASE_URL:http://localhost:8983}") String solrBaseUrl,
            @Value("${SOLR_CORE_NAME:entity_resolution}") String solrCoreName,
            @Value("${GRAPHITI_BASE_URL:http://localhost:8005}") String graphitiBaseUrl
    ) {
        return new TriModalInspectorService(
                salienceNoiseFilter,
                solrClientProvider,
                vectorStore,
                graphitiProvider,
                solrBaseUrl,
                solrCoreName,
                graphitiBaseUrl
        );
    }
   
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnProperty(prefix = "aiops.channels", name = "enabled", havingValue = "true", matchIfMissing = true)
    public ChannelChatController channelChatController(TriModalInspectorService triModalInspectorService) {
        return new ChannelChatController(triModalInspectorService);
    }
    
}
