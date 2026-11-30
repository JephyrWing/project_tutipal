package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** PT-134 claim code shape (12 chars of a 31-letter alphabet, ~59 bits), normalization and hashing. */
class ClaimCodesTest {

    @Test
    void generatedCodesAreGroupedHighEntropyAndUnique() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String code = ClaimCodes.generate();
            assertThat(code).matches("[A-HJKMNP-Z2-9]{4}-[A-HJKMNP-Z2-9]{4}-[A-HJKMNP-Z2-9]{4}");
            assertThat(ClaimCodes.normalize(code)).hasSize(ClaimCodes.LENGTH);
            seen.add(code);
        }
        assertThat(seen).hasSize(1000);
        assertThat(ClaimCodes.LENGTH).isGreaterThanOrEqualTo(10);
        assertThat(Math.pow(ClaimCodes.ALPHABET.length(), ClaimCodes.LENGTH)).isGreaterThan(Math.pow(2, 58));
    }

    @Test
    void normalizationIgnoresSpacesHyphensAndCaseAndRejectsOtherShapes() {
        assertThat(ClaimCodes.normalize(" abcd-efgh jkmn ")).isEqualTo("ABCDEFGHJKMN");
        assertThat(ClaimCodes.normalize("ABCDEFGHJKM")).isNull();
        assertThat(ClaimCodes.normalize("ABCDEFGHJKMNP")).isNull();
        assertThat(ClaimCodes.normalize("ABCDEFGHJKM0")).isNull();
        assertThat(ClaimCodes.normalize(null)).isNull();
    }

    @Test
    void hashIsHexSha256OfTheNormalizedCode() {
        assertThat(ClaimCodes.hash("ABCDEFGHJKMN")).hasSize(64).matches("[0-9a-f]{64}")
                .isEqualTo(ClaimCodes.hash(ClaimCodes.normalize("abcd-efgh-jkmn")))
                .isNotEqualTo(ClaimCodes.hash("ABCDEFGHJKMP"));
    }
}
