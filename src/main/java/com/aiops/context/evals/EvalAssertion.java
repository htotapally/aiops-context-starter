package com.aiops.context.evals;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class EvalAssertion {

    public enum MissCategory {
        NONE,
        MENTIONED_DIFFERENTLY,
        DID_NOT_MENTION,
        EMPTY_OR_ERROR
    }

    public record Result(
            boolean passed,
            double score,
            MissCategory missCategory,
            String failureReason,
            Map<String, Object> traceMetadata
    ) {}

    private EvalAssertion() {}

    public static Result assertContainsCanonical(
            String actual,
            String canonicalExpected,
            List<String> knownAliases
    ) {
        if (actual == null || actual.isBlank()) {
            return new Result(
                    false,
                    0.0,
                    MissCategory.EMPTY_OR_ERROR,
                    "Response was null or blank",
                    Map.of(
                            "expectedCanonical", canonicalExpected,
                            "missCategory", MissCategory.EMPTY_OR_ERROR.name()
                    )
            );
        }

        String normActual = normalize(actual);
        String normExpected = normalize(canonicalExpected);

        if (normActual.contains(normExpected)) {
            return new Result(
                    true,
                    1.0,
                    MissCategory.NONE,
                    "",
                    Map.of(
                            "expectedCanonical", canonicalExpected,
                            "matchType", "EXACT_LEXICAL",
                            "missCategory", MissCategory.NONE.name()
                    )
            );
        }

        // Check if the model mentioned the entity differently via known aliases/codes
        String matchedAlias = knownAliases.stream()
                .filter(alias -> normActual.contains(normalize(alias)))
                .findFirst()
                .orElse(null);

        if (matchedAlias != null) {
            String reason = "Mentioned differently: matched alias '" + matchedAlias
                    + "' instead of canonical '" + canonicalExpected + "'";
            return new Result(
                    false, // or true if your eval policy accepts aliases, while still logging the lexical delta
                    0.0,
                    MissCategory.MENTIONED_DIFFERENTLY,
                    reason,
                    Map.of(
                            "expectedCanonical", canonicalExpected,
                            "matchedAlias", matchedAlias,
                            "missCategory", MissCategory.MENTIONED_DIFFERENTLY.name(),
                            "failureReason", reason
                    )
            );
        }

        String reason = "Did not mention '" + canonicalExpected + "' or any known alias " + knownAliases;
        return new Result(
                false,
                0.0,
                MissCategory.DID_NOT_MENTION,
                reason,
                Map.of(
                        "expectedCanonical", canonicalExpected,
                        "checkedAliases", knownAliases,
                        "missCategory", MissCategory.DID_NOT_MENTION.name(),
                        "failureReason", reason
                )
        );
    }

    static String normalize(String input) {
        String nfc = Normalizer.normalize(input, Normalizer.Form.NFC);
        return nfc.toLowerCase(Locale.ROOT).trim();
    }
}
