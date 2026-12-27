package com.aiops.context.evals;

import org.junit.jupiter.api.Test;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

class EvalAssertionTest {

    @Test
    void normalize_isImmuneToTurkishLocaleDotlessI() {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));

            // Demonstrate the Java trap: default locale lowercases 'I' to '\u0131' (dotless i)
            assertThat("ISTANBUL".toLowerCase()).isNotEqualTo("istanbul");

            // Locale.ROOT fix passes reliably
            EvalAssertion.Result result = EvalAssertion.assertContainsCanonical(
                    "Your connecting flight departs from ISTANBUL at 14:00.",
                    "istanbul",
                    List.of("IST")
            );

            assertThat(result.passed()).isTrue();
            assertThat(result.score()).isEqualTo(1.0);
            assertThat(result.missCategory()).isEqualTo(EvalAssertion.MissCategory.NONE);
            assertThat(result.traceMetadata()).containsEntry("matchType", "EXACT_LEXICAL");
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void normalize_handlesUnicodeNfcAccentedCityNames() {
        String decomposedZurich = Normalizer.normalize("Zürich", Normalizer.Form.NFD);
        String precomposedZurich = Normalizer.normalize("Zürich", Normalizer.Form.NFC);

        EvalAssertion.Result result = EvalAssertion.assertContainsCanonical(
                "Layover scheduled in " + decomposedZurich + ".",
                precomposedZurich,
                List.of("ZRH")
        );

        assertThat(result.passed()).isTrue();
        assertThat(result.missCategory()).isEqualTo(EvalAssertion.MissCategory.NONE);
    }

    @Test
    void assertContainsCanonical_distinguishesEmptyAliasAndTotalMiss() {
        List<String> atlantaAliases = List.of("ATL", "Hartsfield-Jackson");

        // 1. Blank / null input -> EMPTY_OR_ERROR
        EvalAssertion.Result emptyResult = EvalAssertion.assertContainsCanonical("   ", "Atlanta", atlantaAliases);
        assertThat(emptyResult.passed()).isFalse();
        assertThat(emptyResult.score()).isEqualTo(0.0);
        assertThat(emptyResult.missCategory()).isEqualTo(EvalAssertion.MissCategory.EMPTY_OR_ERROR);

        // 2. Alias used instead of canonical string -> MENTIONED_DIFFERENTLY
        EvalAssertion.Result aliasResult = EvalAssertion.assertContainsCanonical(
                "The user prefers connecting through ATL.",
                "Atlanta",
                atlantaAliases
        );
        assertThat(aliasResult.passed()).isFalse();
        assertThat(aliasResult.score()).isEqualTo(0.0);
        assertThat(aliasResult.missCategory()).isEqualTo(EvalAssertion.MissCategory.MENTIONED_DIFFERENTLY);
        assertThat(aliasResult.traceMetadata()).containsEntry("matchedAlias", "ATL");
        assertThat(aliasResult.failureReason()).contains("Mentioned differently");

        // 3. Completely omitted -> DID_NOT_MENTION
        EvalAssertion.Result totalMiss = EvalAssertion.assertContainsCanonical(
                "The user prefers connecting through Denver.",
                "Atlanta",
                atlantaAliases
        );
        assertThat(totalMiss.passed()).isFalse();
        assertThat(totalMiss.score()).isEqualTo(0.0);
        assertThat(totalMiss.missCategory()).isEqualTo(EvalAssertion.MissCategory.DID_NOT_MENTION);
        assertThat(totalMiss.failureReason()).contains("Did not mention");
    }
}
