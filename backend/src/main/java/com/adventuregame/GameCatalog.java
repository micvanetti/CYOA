package com.adventuregame;

import java.util.Set;

/** The genres and difficulty levels the app accepts. */
final class GameCatalog {
    private GameCatalog() { }

    static final Set<String> GENRES = Set.of(
            "Fantasy Quest", "Science Fiction", "Mystery & Detective", "Horror",
            "Historical Fiction", "Espionage & Spy", "Steampunk & Alternate Reality", "Prison Break");

    static final Set<String> DIFFICULTIES = Set.of("Easy", "Medium", "Hard", "Very Hard");
}
