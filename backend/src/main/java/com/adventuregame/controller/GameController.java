package com.adventuregame.controller;

import com.adventuregame.model.GameCatalog;
import com.adventuregame.service.GameService;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static com.adventuregame.model.GameModels.*;

@RestController
@RequestMapping("/api/games")
public class GameController {
    private final GameService games;

    public GameController(GameService games) { this.games = games; }

    @PostMapping
    public GameState start(@RequestBody GenreRequest request) {
        requireGenre(request);
        return games.start(request.genre());
    }

    /** Called when the player hovers or focuses a genre: tops up the opening pool, creates no game. */
    @PostMapping("/warm")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void warm(@RequestBody GenreRequest request) {
        requireGenre(request);
        games.warm(request.genre());
    }

    @GetMapping("/{id}")
    public GameState get(@PathVariable String id) { return games.get(id); }

    /** Live story-generation updates. Sends "state" events and a final "done" event, then closes. */
    @GetMapping(path = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String id) { return games.subscribe(id); }

    @PostMapping("/{id}/retry-generation")
    public GameState retryGeneration(@PathVariable String id) { return games.retryGeneration(id); }

    @PostMapping("/{id}/difficulty")
    public GameState chooseDifficulty(@PathVariable String id, @RequestBody DifficultyRequest request) {
        if (request == null || request.difficulty() == null || !GameCatalog.DIFFICULTIES.contains(request.difficulty())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose Easy, Medium, Hard, or Very Hard.");
        }
        return games.chooseDifficulty(id, request.difficulty());
    }

    @PostMapping("/{id}/choices")
    public GameState choose(@PathVariable String id, @RequestBody ChoiceRequest request) {
        if (request == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose one of the available options.");
        return games.choose(id, request.choiceIndex());
    }

    /** Stores the game on the server and returns a code the player can use later, on any device. */
    @PostMapping("/{id}/resume-code")
    public ResumeCodeResponse createResumeCode(@PathVariable String id) {
        return new ResumeCodeResponse(games.createResumeCode(id));
    }

    @PostMapping("/resume")
    public GameState resume(@RequestBody ResumeRequest request) {
        return games.resume(request == null ? null : request.code());
    }

    @DeleteMapping("/{id}")
    public void removeSession(@PathVariable String id) { games.stop(id); }

    private static void requireGenre(GenreRequest request) {
        if (request == null || request.genre() == null || !GameCatalog.GENRES.contains(request.genre())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose one of the listed genres.");
        }
    }
}
