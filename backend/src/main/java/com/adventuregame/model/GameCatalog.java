package com.adventuregame.model;

import java.util.Set;

/** The genres and difficulty levels the app accepts. */
public final class GameCatalog {
    private GameCatalog() { }

    public static final Set<String> GENRES = Set.of(
            "Fantasy Quest", "Science Fiction", "Mystery & Detective", "Horror",
            "Historical Fiction", "Espionage & Spy", "Steampunk & Alternate Reality", "Prison Break");

    public static final Set<String> DIFFICULTIES = Set.of("Easy", "Medium", "Hard", "Very Hard");
}
