package com.adventuregame.util;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.adventuregame.model.GameModels.Choice;
import static com.adventuregame.model.GameModels.Section;

/**
 * Rates a library book from its story graph (sections are nodes, choices are edges that cost health).
 * Score = the damage you cannot avoid on the cheapest path to a victory (Bellman-Ford shortest path)
 * plus how risky the choices are in general (0 to 10, the share of choices that hurt).
 * The same walk doubles as a check: a book where no winning END can be reached from BEGIN is rejected.
 */
public final class BookDifficulty {
    private BookDifficulty() { }

    /** @throws IllegalArgumentException when no winning END can be reached from the start */
    public static String rate(List<Section> sections, int startId) {
        Map<Integer, Integer> cost = new HashMap<>(Map.of(startId, 0));
        for (int round = 0; round < sections.size(); round++) {
            for (Section section : sections) {
                Integer here = cost.get(section.id());
                if (here == null) continue;
                for (Choice choice : section.options()) {
                    cost.merge(choice.gotoId(), Math.max(-10, here - change(choice)), Math::min);   // healing is capped at 10
                }
            }
        }
        int cheapestWin = sections.stream().filter(s -> "END".equals(s.type()) && "VICTORY".equals(s.outcome()))
                .map(s -> cost.get(s.id())).filter(c -> c != null).min(Integer::compare)
                .orElseThrow(() -> new IllegalArgumentException("no winning END can be reached from BEGIN"));
        long choices = sections.stream().mapToLong(s -> s.options().size()).sum();
        long harmful = sections.stream().flatMap(s -> s.options().stream()).filter(c -> change(c) < 0).count();
        double score = cheapestWin + 10.0 * harmful / Math.max(1, choices);
        return score < 1 ? "Easy" : score < 5 ? "Medium" : score < 12 ? "Hard" : "Very Hard";
    }

    private static int change(Choice choice) { return choice.healthChange() == null ? 0 : choice.healthChange(); }
}
