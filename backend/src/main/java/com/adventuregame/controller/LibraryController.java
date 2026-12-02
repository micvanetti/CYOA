package com.adventuregame.controller;

import com.adventuregame.service.LibraryService;

import com.adventuregame.service.GameService;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static com.adventuregame.model.GameModels.GameState;
import static com.adventuregame.service.LibraryService.BookSummary;

/** Read-only: books are added by placing files in the library folder on the server. */
@RestController
@RequestMapping("/api/library")
public class LibraryController {
    private final LibraryService library;
    private final GameService games;

    public LibraryController(LibraryService library, GameService games) {
        this.library = library;
        this.games = games;
    }

    @GetMapping
    public List<BookSummary> list() { return library.list(); }

    /** Starts a new game from a book. The player still chooses a difficulty next. */
    @PostMapping("/{id}/games")
    public GameState start(@PathVariable String id) {
        LibraryService.Started book = library.open(id);
        if (book == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "That book is not in the library.");
        return games.startBook(book.adventure(), book.startId());
    }
}