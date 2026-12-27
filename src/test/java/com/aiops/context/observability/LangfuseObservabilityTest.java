package com.aiops.context.observability;

import com.aiops.context.config.AiopsContextProperties;
import io.micrometer.observation.Observation;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.http.server.observation.ServerRequestObservationContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LangfuseObservabilityTest {

    @Test
    void predicate_dropsSecurityAndPollingSpans_keepsApiMutations() {
        LangfuseObservationPredicate predicate =
                new LangfuseObservationPredicate(new AiopsContextProperties.Langfuse());

        assertThat(predicate.test("spring.security.filterchains", new Observation.Context())).isFalse();

        HttpServletRequest pollReq = mock(HttpServletRequest.class);
        when(pollReq.getMethod()).thenReturn("GET");
        when(pollReq.getRequestURI()).thenReturn("/api/blackboard/sessions/bb-123");
        assertThat(predicate.test("http.server.requests", new ServerRequestObservationContext(pollReq, null))).isFalse();

        HttpServletRequest queryReq = mock(HttpServletRequest.class);
        when(queryReq.getMethod()).thenReturn("POST");
        when(queryReq.getRequestURI()).thenReturn("/api/blackboard/query");
        assertThat(predicate.test("http.server.requests", new ServerRequestObservationContext(queryReq, null))).isTrue();
    }

    @Test
    void filter_capturesSystemUserPromptAndAssistantCompletion() {
        LangfuseSpanObservationFilter filter = new LangfuseSpanObservationFilter();

        Prompt prompt = new Prompt(List.of(
                new SystemMessage("Be deterministic."),
                new UserMessage("Plan trip to Boston")
        ));
        ChatModelObservationContext ctx = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("openai")
                .build();

        ChatResponse response = new ChatResponse(List.of(
                new Generation(new AssistantMessage("Route: Atlanta -> Boston"))
        ));
        ctx.setResponse(response);

        filter.map(ctx);

        assertThat(ctx.getHighCardinalityKeyValues())
                .anyMatch(kv -> kv.getKey().equals("gen_ai.prompt")
                        && kv.getValue().contains("[SYSTEM]\nBe deterministic.")
                        && kv.getValue().contains("[USER]\nPlan trip to Boston"))
                .anyMatch(kv -> kv.getKey().equals("gen_ai.completion")
                        && kv.getValue().equals("Route: Atlanta -> Boston"));
    }
}
