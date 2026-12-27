package com.aiops.context.config;

import com.aiops.context.evals.EvalAssertion;
import com.aiops.context.evals.SemanticAssertionEvaluator;
import com.aiops.context.memory.LongTermMemoryStore;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.memory.NoOpMemoryStore;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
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
    
    @Test
    void semanticAssertionEvaluator_autoWiresWithoutEmbeddingModelAndFallsBackToLexical() {
        contextRunner
                .withPropertyValues("aiops.mem0.enabled=false") // isolate from live Mem0 if needed
                .run(context -> {
                    assertThat(context).hasSingleBean(SemanticAssertionEvaluator.class);

                    SemanticAssertionEvaluator evaluator = context.getBean(SemanticAssertionEvaluator.class);
                    // Verify Tier A lexical check works when no EmbeddingModel bean is registered
                    EvalAssertion.Result pass = evaluator.evaluate(
                            "Departing from Atlanta soon.",
                            "Atlanta",
                            "The city of Atlanta, Georgia",
                            List.of("ATL")
                    );
                    assertThat(pass.passed()).isTrue();

                    // Verify Tier C gracefully degrades to DID_NOT_MENTION without NPE
                    EvalAssertion.Result miss = evaluator.evaluate(
                            "Departing from Georgia's capital soon.",
                            "Atlanta",
                            "The city of Atlanta, Georgia",
                            List.of("ATL")
                    );
                    assertThat(miss.passed()).isFalse();
                    assertThat(miss.missCategory()).isEqualTo(EvalAssertion.MissCategory.DID_NOT_MENTION);
                });
    }

    @Test
    void semanticAssertionEvaluator_wiresEmbeddingModelAndEvalPropertiesWhenPresent() {
        EmbeddingModel stubEmbeddingModel = new EmbeddingModel() {
            @Override
            public float[] embed(String text) {
                return "The city of Atlanta, Georgia".equals(text)
                        ? new float[]{1.0f, 0.0f}
                        : new float[]{0.92f, 0.3919f}; // cosine similarity = 0.92
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                return texts.stream().map(this::embed).toList();
            }

            @Override
            public org.springframework.ai.embedding.EmbeddingResponse call(
                    org.springframework.ai.embedding.EmbeddingRequest request) {
                return new org.springframework.ai.embedding.EmbeddingResponse(List.of());
            }

            @Override
            public float[] embed(org.springframework.ai.document.Document document) {
                return embed(document.getText());
            }
        };

        contextRunner
                .withBean(EmbeddingModel.class, () -> stubEmbeddingModel)
                .withPropertyValues(
                        "aiops.mem0.enabled=false",
                        "aiops.eval.semantic-threshold=0.85",
                        "aiops.eval.pass-on-semantic-match=true"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(SemanticAssertionEvaluator.class);

                    SemanticAssertionEvaluator evaluator = context.getBean(SemanticAssertionEvaluator.class);
                    EvalAssertion.Result result = evaluator.evaluate(
                            "Departing from Georgia's capital.",
                            "Atlanta",
                            "The city of Atlanta, Georgia",
                            List.of("ATL")
                    );

                    assertThat(result.passed()).isTrue();
                    assertThat(result.missCategory()).isEqualTo(EvalAssertion.MissCategory.MENTIONED_DIFFERENTLY);
                    assertThat(result.traceMetadata()).containsEntry("matchTier", "SEMANTIC_EMBEDDING");
                });
    }


    @Test
    void semanticAssertionEvaluator_backsOffWhenUserDefinesCustomBean() {
        SemanticAssertionEvaluator customEvaluator = new SemanticAssertionEvaluator(null, 0.95, true);

        contextRunner
                .withBean("customSemanticEvaluator", SemanticAssertionEvaluator.class, () -> customEvaluator)
                .withPropertyValues("aiops.mem0.enabled=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(SemanticAssertionEvaluator.class);
                    assertThat(context.getBean(SemanticAssertionEvaluator.class)).isSameAs(customEvaluator);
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
