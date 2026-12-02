package com.adventuregame.util;

import com.adventuregame.exception.StoryFormatException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.adventuregame.model.GameModels.Choice;
import static com.adventuregame.model.GameModels.Section;

/**
 * The fixed shape of every story. The model only writes prose; this class owns ids,
 * section types, outcomes and the links between sections, so a story can never contain
 * a dangling or wrong gotoId.
 *
 *   1 -> 2, 3
 *   2 -> 4, 5      3 -> 5, 6
 *   4, 5, 6 -> 7, 8
 *   7, 8 -> 9 (victory), 10 (failure)
 */
public final class StoryPlan {
    private StoryPlan() { }

    public static final int OPENING_ID = 1;
    public static final int VICTORY_ID = 9;
    public static final int DEFEAT_ID = 10;

    public static final Map<Integer, List<Integer>> LINKS = Map.of(
            1, List.of(2, 3),
            2, List.of(4, 5),
            3, List.of(5, 6),
            4, List.of(7, 8),
            5, List.of(7, 8),
            6, List.of(7, 8),
            7, List.of(VICTORY_ID, DEFEAT_ID),
            8, List.of(VICTORY_ID, DEFEAT_ID));

    /** Sections 2-10 are generated in these groups, in parallel. The first group is small so play can start early. */
    public static final List<List<Integer>> WAVES = List.of(
            List.of(2, 3),
            List.of(4, 5, 6),
            List.of(7, 8, 9, 10));

    public static final List<Integer> ALL_IDS = List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);

    public static boolean isEnding(int id) { return id == VICTORY_ID || id == DEFEAT_ID; }

    /** Builds a section from the model's prose and raw choices (gotoId on the raw choices is ignored). */
    public static Section assemble(int id, String text, List<Choice> raw) {
        if (isEnding(id)) {
            return new Section(id, text, "END", id == VICTORY_ID ? "VICTORY" : "ENDING", List.of());
        }
        List<Integer> targets = LINKS.get(id);
        if (targets == null) throw new StoryFormatException("Unexpected section id " + id + ".");
        if (raw == null || raw.size() < targets.size()) {
            throw new StoryFormatException("Section " + id + " needs " + targets.size() + " choices.");
        }
        List<Choice> options = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            Choice choice = raw.get(i);
            if (choice == null || choice.description() == null || choice.description().isBlank()) {
                throw new StoryFormatException("Section " + id + " has an empty choice.");
            }
            int change = choice.healthChange() == null ? 0 : Math.max(-10, Math.min(5, choice.healthChange()));
            String consequence = choice.consequenceText() == null ? "" : choice.consequenceText().strip();
            options.add(new Choice(choice.description().strip(), consequence, change, targets.get(i)));
        }
        return new Section(id, text, id == OPENING_ID ? "BEGIN" : "NODE", "NONE", List.copyOf(options));
    }
}
