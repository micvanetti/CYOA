package com.adventuregame;

import java.util.List;

public final class GameModels {
    private GameModels() { }

    public record Adventure(String title, String genre, List<Section> sections) { }
    public record Section(int id, String text, String type, String outcome, List<Choice> options) { }
    public record Choice(String description, String consequenceText, Integer healthChange, Integer gotoId) { }
    public record GenreRequest(String genre) { }
    public record DifficultyRequest(String difficulty) { }
    public record ChoiceRequest(int choiceIndex) { }
    public record Decision(int fromSectionId, String choice, int toSectionId,
                           int healthChange, String consequenceText, int healthAfter) { }

    /** What the generator returns for a new game: the opening scene plus the plan for the rest. */
    public record Opening(Adventure adventure, String premise, List<String> outline) { }

    /**
     * "revision" increases on every change, so the client can ignore out-of-order updates.
     * "library" marks a ready-made book: it has no difficulty choice and is played at its written balance.
     */
    public record GameState(String gameId, Adventure adventure, String difficulty, int currentSectionId, int health,
                            List<Integer> visitedSections, List<Decision> decisions,
                            boolean finished, boolean victory, boolean dead,
                            String lastConsequence, Integer lastHealthChange,
                            boolean storyReady, boolean storyGenerating, String storyError,
                            int revision, boolean library) { }

    public record GameSave(String format, int version, String gameId, Adventure adventure, String difficulty,
                           int currentSectionId, int health, List<Integer> visitedSections,
                           List<Decision> decisions, boolean paused, boolean finished,
                           boolean victory, boolean dead, Boolean library) { }
}