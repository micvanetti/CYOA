package com.adventuregame.util;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ResumeCodeTest {

    @Test
    void generatedCodesHaveEightCharactersFromTheReadableAlphabet() {
        for (int i = 0; i < 200; i++) {
            assertThat(ResumeCode.generate()).matches("[0-9A-HJKMNP-TV-Z]{8}");
        }
    }

    @Test
    void normalizeIgnoresCaseSpacesAndDashes() {
        assertThat(ResumeCode.normalize(" k7q2-m9xd ")).isEqualTo("K7Q2M9XD");
    }

    @Test
    void normalizeRejectsAnythingThatCannotBeACode() {
        assertThat(ResumeCode.normalize(null)).isNull();
        assertThat(ResumeCode.normalize("")).isNull();
        assertThat(ResumeCode.normalize("SHORT")).isNull();
        assertThat(ResumeCode.normalize("K7Q2M9XDD")).isNull();      // too long
        assertThat(ResumeCode.normalize("K7Q2M9XU")).isNull();       // U is not in the alphabet
        assertThat(ResumeCode.normalize("K7Q2M9X!")).isNull();
    }

}
