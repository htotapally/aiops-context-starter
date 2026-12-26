package com.aiops.context.observability;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationFilter;
import org.springframework.ai.chat.observation.ChatModelObservationContext;

import java.util.stream.Collectors;

public class LangfuseSpanObservationFilter implements ObservationFilter {

    @Override
    public Observation.Context map(Observation.Context context) {
        if (context instanceof ChatModelObservationContext chatCtx) {
            if (chatCtx.getRequest() != null && chatCtx.getRequest().getInstructions() != null) {
                String promptText = chatCtx.getRequest().getInstructions().stream()
                        .map(msg -> "[" + msg.getMessageType().name() + "]\n" + msg.getText())
                        .collect(Collectors.joining("\n\n"));
                chatCtx.addHighCardinalityKeyValue(KeyValue.of("gen_ai.prompt", promptText));
            }
            if (chatCtx.getResponse() != null && chatCtx.getResponse().getResult() != null
                    && chatCtx.getResponse().getResult().getOutput() != null) {
                String completionText = chatCtx.getResponse().getResult().getOutput().getText();
                if (completionText != null) {
                    chatCtx.addHighCardinalityKeyValue(KeyValue.of("gen_ai.completion", completionText));
                }
            }
        }
        return context;
    }
}
