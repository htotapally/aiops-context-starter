package com.aiops.context.resolution;

import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.hitl.HitlPolicyFlyweightFactory;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.memory.TriModalInspectorService;
import com.aiops.context.resolution.solr.SolrEntityIndexClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.ResolvableType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import com.aiops.context.memory.ChannelChatController;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;

@AutoConfiguration
public class ResolutionAutoConfiguration {

    @Bean
    public ResolutionAgentRegistry resolutionAgentRegistry(
            List<DomainResolutionPlugin<?>> plugins,
            ObjectProvider<EntityExtractor<?>> extractors,
            CandidateScorer scorer,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            HitlPolicyFlyweightFactory hitlFactory,
            ObjectProvider<Mem0MemoryService> memoryServiceProvider,
            ObjectMapper objectMapper
    ) {
        Mem0MemoryService memoryService = memoryServiceProvider.getIfAvailable();

        Map<String, CompositeEntityResolutionAgent<?>> agentsByDomain = plugins.stream()
                .map(plugin -> buildAgent(
                        plugin, extractors, scorer, stateStore, streamBus, hitlFactory, memoryService, objectMapper
                ))
                .collect(Collectors.toUnmodifiableMap(
                        CompositeEntityResolutionAgent::domainType,
                        Function.identity()
                ));

        return new ResolutionAgentRegistry(agentsByDomain);
    }

    @SuppressWarnings("unchecked")
    private <C> CompositeEntityResolutionAgent<C> buildAgent(
            DomainResolutionPlugin<C> plugin,
            ObjectProvider<EntityExtractor<?>> extractors,
            CandidateScorer scorer,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            HitlPolicyFlyweightFactory hitlFactory,
            Mem0MemoryService memoryService,
            ObjectMapper objectMapper
    ) {
        ResolvableType compositeEntityType = ResolvableType.forClassWithGenerics(
                CompositeEntity.class, plugin.coreSchemaType()
        );
        ResolvableType targetExtractorType = ResolvableType.forClassWithGenerics(
                EntityExtractor.class, compositeEntityType
        );

        EntityExtractor<CompositeEntity<C>> matchingExtractor = extractors.stream()
                .filter(ext -> targetExtractorType.isInstance(ext))
                .map(ext -> (EntityExtractor<CompositeEntity<C>>) ext)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "No EntityExtractor<CompositeEntity<" + plugin.coreSchemaType().getSimpleName()
                                + ">> bean registered for domainType: " + plugin.domainType()
                ));

        return new CompositeEntityResolutionAgent<>(
                plugin,
                matchingExtractor,
                scorer,
                stateStore,
                streamBus,
                hitlFactory,
                memoryService,
                objectMapper
        );
    }

    public record ResolutionAgentRegistry(Map<String, CompositeEntityResolutionAgent<?>> agents) {
        @SuppressWarnings("unchecked")
        public <C> CompositeEntityResolutionAgent<C> forDomain(String domainType) {
            CompositeEntityResolutionAgent<?> agent = agents.get(domainType);
            if (agent == null) {
                throw new IllegalArgumentException("Unregistered resolution domain: " + domainType);
            }
            return (CompositeEntityResolutionAgent<C>) agent;
        }
    }
    
    @Bean
    @ConditionalOnProperty(name = "aiops.solr.enabled", havingValue = "true")
    @ConditionalOnMissingBean
    public SolrEntityIndexClient solrEntityIndexClient(
            @Value("${aiops.solr.base-url:http://localhost:8983}") String baseUrl,
            @Value("${aiops.solr.core-name:entity_resolution}") String coreName
    ) {
        return new SolrEntityIndexClient(baseUrl, coreName);
    }
    
    @Bean
    @ConditionalOnMissingBean
    public CandidateScorer candidateScorer(ObjectProvider<SolrEntityIndexClient> solrClientProvider) {
        return FellegiSunterCandidateScorer.withDefaultPriors(solrClientProvider.getIfAvailable());
    }
    
    @Bean
    public MultiPluginResolutionSummaryAgent multiPluginResolutionSummaryAgent(
            List<DomainResolutionPlugin<?>> plugins,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus
    ) {
        return new MultiPluginResolutionSummaryAgent(plugins, stateStore, streamBus);
    }

    @Bean
    public List<BlackboardAgent> resolutionBlackboardAgents(
            ResolutionAgentRegistry registry,
            MultiPluginResolutionSummaryAgent summaryAgent
    ) {
        List<BlackboardAgent> agents = new ArrayList<>(registry.agents().values());
        agents.add(summaryAgent);
        return List.copyOf(agents);
    }
    
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnProperty(prefix = "aiops.channels", name = "enabled", havingValue = "true", matchIfMissing = true)
    public ChannelChatController channelChatController(TriModalInspectorService triModalInspectorService) {
        return new ChannelChatController(triModalInspectorService);
    }
    
}
