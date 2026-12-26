package com.aiops.context.config;

import com.aiops.context.memory.LongTermMemoryStore;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.memory.NoOpMemoryStore;
import com.aiops.context.observability.LangfuseObservationPredicate;
import com.aiops.context.observability.LangfuseSpanObservationFilter;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

@AutoConfiguration
@EnableConfigurationProperties(AiopsContextProperties.class)
public class AiopsContextAutoConfiguration {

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
}
