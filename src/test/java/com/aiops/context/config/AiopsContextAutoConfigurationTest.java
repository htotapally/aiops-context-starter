package com.aiops.context.config;

import com.aiops.context.memory.LongTermMemoryStore;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.memory.NoOpMemoryStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AiopsContextAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AiopsContextAutoConfiguration.class));

    @Test
    void registersMem0MemoryServiceByDefault() {
        contextRunner.run(ctx -> {
            assertThat(ctx).hasSingleBean(LongTermMemoryStore.class);
            assertThat(ctx.getBean(LongTermMemoryStore.class)).isInstanceOf(Mem0MemoryService.class);
        });
    }

    @Test
    void fallsBackToNoOpMemoryStoreWhenDisabled() {
        contextRunner.withPropertyValues("aiops.mem0.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(LongTermMemoryStore.class);
                    assertThat(ctx.getBean(LongTermMemoryStore.class)).isInstanceOf(NoOpMemoryStore.class);
                });
    }

    @Test
    void backsOffWhenCustomLongTermMemoryStoreProvided() {
        contextRunner.withUserConfiguration(CustomMemoryConfig.class)
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(LongTermMemoryStore.class);
                    assertThat(ctx.getBean(LongTermMemoryStore.class)).isNotInstanceOf(Mem0MemoryService.class);
                });
    }

    @Configuration
    static class CustomMemoryConfig {
        @Bean
        LongTermMemoryStore customStore() {
            return new LongTermMemoryStore() {
                @Override public List<String> searchMemories(String u, String q, int l) { return List.of("custom"); }
                @Override public List<String> getAllMemories(String u) { return List.of("custom"); }
                @Override public void addConversationTurn(String u, String p, String r) {}
            };
        }
    }
}
