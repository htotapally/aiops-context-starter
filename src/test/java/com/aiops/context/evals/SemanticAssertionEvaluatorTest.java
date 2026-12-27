package com.aiops.context.evals;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class SemanticAssertionEvaluatorTest {

    /**
     * Deterministic stub mapping text snippets to unit vectors.
     * - Reference target: [1.0, 0.0, 0.0]
     * - High-similarity paraphrase ("Georgia's capital"): [0.90, 0.4359, 0.0] -> cosine = 0.90
     * - Unrelated sentence ("Weather is sunny"): [0.0, 0.0, 1.0] -> cosine = 0.00
     */
    private static EmbeddingModel stubEmbeddingModel(Map<String, float[]> vectors) {
        return new EmbeddingModel() {
            @Override
            public float[] embed(String text) {
                return vectors.getOrDefault(text, new float[]{0.0f, 0.0f, 1.0f});
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                return texts.stream().map(this::embed).toList();
            }

            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                List<String> instructions = request.getInstructions();
                List<Embedding> embeddings = java.util.stream.IntStream.range(0, instructions.size())
                        .mapToObj(i -> new Embedding(embed(instructions.get(i)), i))
                        .toList();
                return new EmbeddingResponse(embeddings);
            }

            @Override
            public float[] embed(Document document) {
                return embed(document.getText());
            }
        };
    }

    @Test
    void evaluate_detectsSemanticParaphraseAboveThresholdAndLogsMetadata() {
        String reference = "The city of Atlanta, Georgia";
        String paraphraseSentence = "You will depart from Georgia's capital tomorrow morning";
        String fillerSentence = "Pack a light jacket for the flight";

        EmbeddingModel stub = stubEmbeddingModel(Map.of(
                reference, new float[]{1.0f, 0.0f, 0.0f},
                paraphraseSentence, new float[]{0.90f, 0.4358899f, 0.0f},
                fillerSentence, new float[]{0.0f, 0.0f, 1.0f}
        ));

        // Strict mode: passOnSemanticMatch = false -> flags MENTIONED_DIFFERENTLY as diagnostic fail
        SemanticAssertionEvaluator strictEvaluator = new SemanticAssertionEvaluator(stub, 0.78, false);
        String fullAnswer = fillerSentence + ". " + paraphraseSentence + ".";

        EvalAssertion.Result strictResult = strictEvaluator.evaluate(
                fullAnswer,
                "Atlanta",
                reference,
                List.of("ATL")
        );

        assertThat(strictResult.passed()).isFalse();
        assertThat(strictResult.missCategory()).isEqualTo(EvalAssertion.MissCategory.MENTIONED_DIFFERENTLY);
        assertThat(strictResult.score()).isCloseTo(0.90, within(0.001));
        assertThat(strictResult.traceMetadata())
                .containsEntry("matchTier", "SEMANTIC_EMBEDDING")
                .containsEntry("matchedSentence", paraphraseSentence);

        // Permissive mode: passOnSemanticMatch = true -> passes while preserving MENTIONED_DIFFERENTLY telemetry
        SemanticAssertionEvaluator permissiveEvaluator = new SemanticAssertionEvaluator(stub, 0.78, true);
        EvalAssertion.Result permissiveResult = permissiveEvaluator.evaluate(
                fullAnswer,
                "Atlanta",
                reference,
                List.of("ATL")
        );

        assertThat(permissiveResult.passed()).isTrue();
        assertThat(permissiveResult.missCategory()).isEqualTo(EvalAssertion.MissCategory.MENTIONED_DIFFERENTLY);
        assertThat(permissiveResult.score()).isCloseTo(0.90, within(0.001));
    }

    @Test
    void evaluate_returnsDidNotMentionWhenBelowThreshold() {
        String reference = "The city of Atlanta, Georgia";
        String unrelatedSentence = "Your flight arrives in Chicago at noon";

        EmbeddingModel stub = stubEmbeddingModel(Map.of(
                reference, new float[]{1.0f, 0.0f, 0.0f},
                unrelatedSentence, new float[]{0.20f, 0.9797959f, 0.0f} // cosine = 0.20 < 0.78
        ));

        SemanticAssertionEvaluator evaluator = new SemanticAssertionEvaluator(stub, 0.78, true);
        EvalAssertion.Result result = evaluator.evaluate(
                unrelatedSentence + ".",
                "Atlanta",
                reference,
                List.of("ATL")
        );

        assertThat(result.passed()).isFalse();
        assertThat(result.score()).isEqualTo(0.0);
        assertThat(result.missCategory()).isEqualTo(EvalAssertion.MissCategory.DID_NOT_MENTION);
        assertThat(result.traceMetadata())
                .containsEntry("closestSentence", unrelatedSentence)
                .containsKey("maxCosineSimilarity");
    }

    @Test
    void evaluate_gracefullyFallsBackWhenEmbeddingModelThrowsRuntimeException() {
        EmbeddingModel failingModel = new EmbeddingModel() {
            @Override
            public float[] embed(String text) {
                throw new RestClientException("404 Not Found: embedding route not configured on local Bifrost");
            }

            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                throw new RestClientException("404 Not Found");
            }

            @Override
            public float[] embed(Document document) {
                throw new RestClientException("404 Not Found");
            }
        };

        SemanticAssertionEvaluator evaluator = new SemanticAssertionEvaluator(failingModel, 0.78, false);
        EvalAssertion.Result result = evaluator.evaluate(
                "Departing from Georgia's capital.",
                "Atlanta",
                "The city of Atlanta, Georgia",
                List.of("ATL")
        );

        assertThat(result.passed()).isFalse();
        assertThat(result.score()).isEqualTo(0.0);
        assertThat(result.missCategory()).isEqualTo(EvalAssertion.MissCategory.DID_NOT_MENTION);
        assertThat(result.failureReason()).contains("semantic embedding fallback: RestClientException");
        assertThat(result.traceMetadata())
                .containsEntry("semanticTierSkipped", true)
                .containsKey("semanticFallbackReason");
    }

    @Test
    void evaluate_degradesCleanlyWhenEmbeddingModelIsNull() {
        SemanticAssertionEvaluator evaluator = new SemanticAssertionEvaluator(null, 0.78, true);

        // Tier B alias still works when passOnSemanticMatch = true
        EvalAssertion.Result aliasMatch = evaluator.evaluate(
                "Connecting through ATL.",
                "Atlanta",
                "The city of Atlanta, Georgia",
                List.of("ATL")
        );
        assertThat(aliasMatch.passed()).isTrue();
        assertThat(aliasMatch.missCategory()).isEqualTo(EvalAssertion.MissCategory.MENTIONED_DIFFERENTLY);

        // Missing term cleanly returns DID_NOT_MENTION without NPE
        EvalAssertion.Result miss = evaluator.evaluate(
                "Connecting through Boston.",
                "Atlanta",
                "The city of Atlanta, Georgia",
                List.of("ATL")
        );
        assertThat(miss.passed()).isFalse();
        assertThat(miss.missCategory()).isEqualTo(EvalAssertion.MissCategory.DID_NOT_MENTION);
    }
}
