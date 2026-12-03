package com.adventuregame.util;

import com.adventuregame.exception.StoryFormatException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.adventuregame.model.GameModels.Choice;
import static com.adventuregame.model.GameModels.Section;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StoryPlanTest {

    private static Choice raw(String text, Integer change) { return new Choice(text, " Careful. ", change, 99); }

    @Test
    void linksComeFromThePlanAndNotFromTheModel() {
        Section section = StoryPlan.assemble(5, "Middle", List.of(raw("A", 0), raw("B", 0)));

        assertThat(section.type()).isEqualTo("NODE");
        assertThat(section.options()).extracting(Choice::gotoId).containsExactly(7, 8);   // the model's 99 is ignored
        assertThat(section.options()).extracting(Choice::consequenceText).containsOnly("Careful.");
    }

    @Test
    void theWavesCoverSectionsTwoToTenExactlyOnce() {
        assertThat(StoryPlan.WAVES.stream().flatMap(List::stream).toList()).containsExactly(2, 3, 4, 5, 6, 7, 8, 9, 10);
        assertThat(StoryPlan.ALL_IDS).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
    }
}
