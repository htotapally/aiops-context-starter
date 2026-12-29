package com.aiops.context.extraction;

import java.util.List;

public record ExtractionResult<T>(
        String extractorName,
        T entities,
        double confidence,
        double ciLow,
        double ciHigh,
        boolean ambiguous,
        List<String> candidateLabels,
        String policyKey
) {
    public static <T> ExtractionResult<T> confident(
            String extractorName,
            T entities,
            double confidence,
            double ciLow,
            double ciHigh,
            String policyKey
    ) {
        return new ExtractionResult<>(
                extractorName, entities, confidence, ciLow, ciHigh, false, List.of(), policyKey
        );
    }

    public static <T> ExtractionResult<T> ambiguous(
            String extractorName,
            T entities,
            double confidence,
            double ciLow,
            double ciHigh,
            List<String> candidateLabels,
            String policyKey
    ) {
        return new ExtractionResult<>(
                extractorName, entities, confidence, ciLow, ciHigh, true, candidateLabels, policyKey
        );
    }
}
