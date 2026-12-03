package com.adventuregame;

import com.adventuregame.config.AppProperties;
import com.adventuregame.util.StoryPlan;

import java.time.Duration;
import java.util.List;

import static com.adventuregame.model.GameModels.Adventure;
import static com.adventuregame.model.GameModels.Choice;
import static com.adventuregame.model.GameModels.Opening;
import static com.adventuregame.model.GameModels.Section;
import static com.adventuregame.model.GameModels.Snapshot;

/** Small stories and settings shared by the tests. */
public final class TestData {
    private TestData() { }

    public static AppProperties props(String libraryDirectory) {
        return new AppProperties(
                new AppProperties.OpenAi("https://api.openai.com", "test-key", "m", "m",
                        Duration.ofSeconds(1), Duration.ofSeconds(1), 0, 1),
                new AppProperties.Game(0, false, Duration.ofMinutes(30), Duration.ofDays(90)),
                new AppProperties.Library(libraryDirectory),
                new AppProperties.RateLimit(true, 20, 300, Duration.ofHours(1)),
                new AppProperties.Usage("", null));
    }

    public static Choice choice(String text, int healthChange, int gotoId) {
        return new Choice(text, healthChange < 0 ? "Ouch." : "", healthChange, gotoId);
    }

    public static Section node(int id, Choice... choices) {
        return new Section(id, "Scene " + id, id == 1 ? "BEGIN" : "NODE", "NONE", List.of(choices));
    }

    public static Section victory(int id) { return new Section(id, "You win.", "END", "VICTORY", List.of()); }

    public static Section defeat(int id) { return new Section(id, "You lose.", "END", "ENDING", List.of()); }

    /**
     * 1 -> bridge (2) or river (3, loses 3); 2 -> castle (4) or run (5, loses 2); 3 -> 4.
     * 4 is a victory and 5 an ending. The cheapest win costs nothing; two of five choices hurt.
     */
    public static Adventure tinyBook() {
        return new Adventure("Tiny", "Library", List.of(
                node(1, choice("Take the bridge", 0, 2), choice("Swim the river", -3, 3)),
                node(2, choice("Cross carefully", 0, 4), choice("Run", -2, 5)),
                node(3, choice("Climb out", 0, 4)),
                victory(4), defeat(5)));
    }

    /** Section 1 offers a heal (+5), a deadly leap (-10) and a safe wait; section 3 is the victory. */
    public static Adventure deadlyBook() {
        return new Adventure("Deadly", "Library", List.of(
                node(1, choice("Heal", 5, 2), choice("Leap", -10, 2), choice("Wait", 0, 3)),
                node(2, choice("Go on", 0, 3)),
                victory(3)));
    }

    /** A pooled opening, as the model would return it. */
    public static Opening opening() {
        Section begin = StoryPlan.assemble(StoryPlan.OPENING_ID, "Opening scene.",
                List.of(new Choice("Go left", "", 0, null), new Choice("Go right", "", 0, null)));
        return new Opening(new Adventure("Generated", "Horror", List.of(begin)), "A premise.",
                List.of("s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "s10"));
    }

    /** What the model returns for some of sections 2-10. */
    public static List<Section> generated(List<Integer> ids) {
        return ids.stream().map(id -> StoryPlan.assemble(id, "Scene " + id, StoryPlan.isEnding(id) ? List.of()
                : List.of(new Choice("Left " + id, "", 0, null), new Choice("Right " + id, "", 0, null)))).toList();
    }

    public static Snapshot snapshot(String id, int revision, int health) {
        return new Snapshot(id, tinyBook(), null, "Medium", true, 2, health, false, false, false,
                "Ouch.", -3, true, false, null, revision);
    }
}
