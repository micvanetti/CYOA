package com.adventuregame.service;

import com.adventuregame.config.AppProperties;
import com.adventuregame.db.GameStore;
import com.adventuregame.util.ResumeCode;
import com.adventuregame.util.StoryPlan;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.adventuregame.model.GameModels.*;

@Service
public class GameService {
    private static final Logger log = LoggerFactory.getLogger(GameService.class);
    private static final int MAX_SESSIONS = 50;

    private final OpeningPool openings;
    private final OpenAiStoryGenerator generator;
    private final GameStore store;
    private final Duration sessionTtl;
    private final Duration savedGameTtl;
    private final ConcurrentMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService janitor = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("game-janitor").factory());

    public GameService(OpeningPool openings, OpenAiStoryGenerator generator, AppProperties props, GameStore store) {
        this.openings = openings;
        this.generator = generator;
        this.store = store;
        this.sessionTtl = props.game().sessionTtl();
        this.savedGameTtl = props.game().savedGameTtl();
        // Games are removed once they have been idle for the whole TTL, even if nobody starts a new game.
        this.janitor.scheduleWithFixedDelay(this::sweep, 1, 1, TimeUnit.MINUTES);
    }

    @PreDestroy
    void shutdown() {
        janitor.shutdownNow();
        workers.shutdownNow();
    }

    // ---------------------------------------------------------------- starting a game

    /**
     * Takes a pooled opening. The rest of the story is written once the player has chosen a difficulty,
     * so it can be as dangerous as that level asks while the player reads the first page.
     */
    public GameState start(String genre) {
        requireCapacity();
        Opening opening = openings.take(genre);
        if (opening.adventure().sections() == null || opening.adventure().sections().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OpenAI returned no opening scene.");
        }
        Session session = new Session(UUID.randomUUID().toString(), opening);
        sessions.put(session.id, session);
        persist(session);
        return get(session.id);
    }

    /** Starts a game from a ready-made book. The whole story exists, so play can begin straight away. */
    public GameState startBook(Adventure adventure, int startId) {
        requireCapacity();
        // Library books have no difficulty choice: they are played exactly as written ("Medium" = values unchanged).
        Session session = new Session(UUID.randomUUID().toString(), adventure, startId, "Medium");
        session.library = true;
        sessions.put(session.id, session);
        persist(session);
        synchronized (session) { return session.view(); }
    }

    /** Hover/focus hint from the client: top up the opening pool for this genre. */
    public void warm(String genre) { openings.refill(genre); }

    /** Choosing the difficulty starts writing the rest of the story at that level. */
    public GameState chooseDifficulty(String id, String difficulty) {
        Session session = getSession(id);
        boolean writeStory;
        synchronized (session) {
            if (session.difficulty != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "A difficulty has already been chosen.");
            }
            session.difficulty = difficulty;
            writeStory = session.opening != null && !session.storyReady;
            session.storyGenerating = writeStory;
            session.revision++;
        }
        if (writeStory) spawnWaves(session, StoryPlan.WAVES);
        publish(session);
        persist(session);
        return get(id);
    }

    public GameState retryGeneration(String id) {
        Session session = getSession(id);
        List<List<Integer>> waves;
        synchronized (session) {
            if (session.storyReady) return session.view();
            if (session.difficulty == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Choose a difficulty first.");
            }
            if (session.storyGenerating) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "The story is already being prepared.");
            }
            waves = StoryPlan.WAVES.stream()
                    .map(wave -> wave.stream().filter(sectionId -> !session.sections.containsKey(sectionId)).toList())
                    .filter(wave -> !wave.isEmpty())
                    .toList();
            if (waves.isEmpty() || session.opening == null) {
                session.storyReady = true;
                session.storyError = null;
                session.revision++;
                persist(session);
                return session.view();
            }
            session.storyGenerating = true;
            session.storyError = null;
            session.revision++;
        }
        spawnWaves(session, waves);
        publish(session);
        persist(session);
        return get(id);
    }

    // ---------------------------------------------------------------- background generation

    private void spawnWaves(Session session, List<List<Integer>> waves) {
        AtomicInteger remaining = new AtomicInteger(waves.size());
        for (List<Integer> ids : waves) workers.submit(() -> runWave(session, ids, remaining));
    }

    private void runWave(Session session, List<Integer> ids, AtomicInteger remaining) {
        try {
            if (!sessions.containsKey(session.id)) return;                 // game was closed: don't spend tokens
            List<Section> written = generator.generateSections(session.opening, ids, session.difficulty);
            if (!sessions.containsKey(session.id)) return;
            synchronized (session) {
                for (Section section : written) session.sections.put(section.id(), section);
                session.revision++;
            }
            publish(session);
            persist(session);
        } catch (Exception exception) {
            log.warn("Generating sections {} failed for game {}: {}", ids, session.id, exception.getMessage());
        } finally {
            if (remaining.decrementAndGet() == 0) finishGeneration(session);
        }
    }

    private void finishGeneration(Session session) {
        synchronized (session) {
            boolean complete = StoryPlan.ALL_IDS.stream().allMatch(session.sections::containsKey);
            session.storyGenerating = false;
            session.storyReady = complete;
            session.storyError = complete ? null : "The rest of the story could not be generated. Try again.";
            session.revision++;
        }
        publish(session);
        persist(session);
    }

    // ---------------------------------------------------------------- live updates (server-sent events)

    public SseEmitter subscribe(String id) {
        Session session = getSession(id);
        SseEmitter emitter = new SseEmitter(5 * 60_000L);
        Runnable cleanup = () -> session.emitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(error -> cleanup.run());
        session.emitters.add(emitter);
        publish(session);                                                   // send the current state right away
        return emitter;
    }

    /** Sends the current state to every open stream. Closes the streams once generation has finished. */
    private void publish(Session session) {
        if (session.emitters.isEmpty()) return;
        synchronized (session.sendLock) {                                   // one sender at a time keeps events in revision order
            GameState state;
            synchronized (session) { state = session.view(); }
            boolean done = !state.storyGenerating();
            for (SseEmitter emitter : session.emitters) {
                try {
                    emitter.send(SseEmitter.event().name("state").data(state, MediaType.APPLICATION_JSON));
                    if (done) {
                        emitter.send(SseEmitter.event().name("done").data("done"));
                        emitter.complete();
                        session.emitters.remove(emitter);
                    }
                } catch (IOException | IllegalStateException exception) {
                    session.emitters.remove(emitter);
                }
            }
        }
    }

    // ---------------------------------------------------------------- playing

    public GameState get(String id) {
        Session session = getSession(id);
        synchronized (session) { return session.view(); }
    }

    public GameState choose(String id, int choiceIndex) {
        Session session = getSession(id);
        synchronized (session) {
            if (session.difficulty == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Choose a difficulty before making choices.");
            }
            if (session.finished) throw new ResponseStatusException(HttpStatus.CONFLICT, "This game has ended.");
            Section current = session.sections.get(session.currentSectionId);
            List<Choice> options = current == null || current.options() == null ? List.of() : current.options();
            if (choiceIndex < 0 || choiceIndex >= options.size() || options.get(choiceIndex) == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That choice is not available.");
            }
            Choice choice = options.get(choiceIndex);
            int healthChange = choice.healthChange() == null ? 0 : choice.healthChange();
            int nextHealth = Math.min(10, Math.max(0, session.health + healthChange));
            int targetId = choice.gotoId() == null ? current.id() : choice.gotoId();
            Section next = session.sections.get(targetId);

            // Nothing is changed until we know the destination exists, so a too-early click can simply be retried.
            if (nextHealth > 0 && next == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, session.storyGenerating
                        ? "That part of the story is still being written. Try again in a moment."
                        : "That part of the story is missing. Try generating it again.");
            }

            session.lastConsequence = choice.consequenceText();
            session.lastHealthChange = healthChange;
            if (nextHealth == 0) {
                session.health = 0;
                session.dead = true;
                session.finished = true;
                session.victory = false;
                session.revision++;
                persist(session);
                return session.view();
            }
            session.health = nextHealth;
            session.currentSectionId = targetId;
            if ("END".equals(next.type())) {
                session.finished = true;
                session.victory = "VICTORY".equals(next.outcome());
            }
            session.revision++;
            persist(session);
            return session.view();
        }
    }

    // ---------------------------------------------------------------- save and restore

    public GameSave save(String id) {
        Session session = getSession(id);
        synchronized (session) {
            if (!session.storyReady) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Wait until the story is ready before saving progress.");
            }
            if (session.difficulty == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Choose a difficulty before saving progress.");
            }
            return new GameSave("adventure-game-save", 1, session.id, session.adventure(), session.difficulty,
                    session.currentSectionId, session.health, session.finished, session.victory, session.dead,
                    session.library ? Boolean.TRUE : null);
        }
    }

    public GameState restore(GameSave save) {
        if (save == null || !"adventure-game-save".equals(save.format()) || save.version() != 1 || save.adventure() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "This is not a supported game save file.");
        }
        List<Section> sections = save.adventure().sections() == null ? List.of() : save.adventure().sections();
        boolean sectionExists = sections.stream().filter(section -> section != null)
                .anyMatch(section -> section.id() == save.currentSectionId());
        if (!sectionExists || save.health() < 0 || save.health() > 10) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The saved position or health value is invalid.");
        }
        String id = UUID.randomUUID().toString();
        String difficulty = save.difficulty() == null ? "Medium" : save.difficulty();
        Session session = new Session(id, save.adventure(), save.currentSectionId(), difficulty);
        session.library = Boolean.TRUE.equals(save.library());
        session.health = save.health();
        session.finished = save.finished();
        session.dead = save.dead() || save.health() == 0;
        Section current = session.sections.get(save.currentSectionId());
        session.victory = !session.dead && current != null && "END".equals(current.type()) && "VICTORY".equals(current.outcome());
        session.finished = session.finished || session.dead || (current != null && "END".equals(current.type()));
        sessions.put(id, session);
        persist(session);
        synchronized (session) { return session.view(); }
    }

    // ---------------------------------------------------------------- resume codes

    /** Stores the game on the server and returns a new code for it (the previous code of this game stops working). */
    public String createResumeCode(String id) {
        GameSave save = save(id);                    // checks that the story is ready and a difficulty is chosen
        // Short codes can collide with another game's code; draw again until a free one is found.
        for (int attempt = 0; attempt < 50; attempt++) {
            String code = ResumeCode.generate();
            try {
                store.putSave(ResumeCode.hash(code), id, save);
                return code;
            } catch (DuplicateKeyException collision) {
                // try another code
            } catch (DataAccessException exception) {
                throw unavailable(exception);
            }
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Could not create a resume code. Try again.");
    }

    public GameState resume(String code) {
        String normalized = ResumeCode.normalize(code);
        GameSave save;
        try {
            save = normalized == null ? null : store.findSave(ResumeCode.hash(normalized), savedGameTtl);
        } catch (DataAccessException exception) {
            throw unavailable(exception);
        }
        if (save == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "That resume code was not found or has expired.");
        return restore(save);
    }

    private static ResponseStatusException unavailable(Exception cause) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Saving is unavailable right now. Try again shortly.", cause);
    }

    // ---------------------------------------------------------------- session housekeeping

    public void stop(String id) {
        Session session = sessions.remove(id);
        if (session != null) session.emitters.forEach(SseEmitter::complete);
        workers.submit(() -> store.deleteGame(id));
    }

    /** Every new AI game costs several OpenAI calls, so the number of live games is capped. */
    private void requireCapacity() {
        evictExpired();
        if (sessions.size() >= MAX_SESSIONS) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many games are running right now. Try again in a few minutes.");
        }
    }

    private void sweep() {
        evictExpired();
        store.purge(sessionTtl, savedGameTtl);
    }

    /** Writes the game to the database in the background, so a click never waits for it. */
    private void persist(Session session) {
        Snapshot snapshot;
        synchronized (session) { snapshot = session.snapshot(); }
        workers.submit(() -> store.saveGame(snapshot));
    }

    /** After a restart the game is not in memory; bring it back from its autosave. */
    private Session recover(String id) {
        Snapshot snapshot = store.loadGame(id, sessionTtl);
        if (snapshot == null) return null;
        Session loaded = new Session(snapshot);
        Session existing = sessions.putIfAbsent(id, loaded);
        return existing != null ? existing : loaded;
    }

    private void evictExpired() {
        long cutoff = System.currentTimeMillis() - sessionTtl.toMillis();
        sessions.values().removeIf(session -> {
            if (session.lastAccess >= cutoff) return false;
            session.emitters.forEach(SseEmitter::complete);
            return true;
        });
    }

    private Session getSession(String id) {
        Session session = sessions.get(id);
        if (session != null && session.lastAccess < System.currentTimeMillis() - sessionTtl.toMillis()) {
            sessions.remove(id);                                            // expired but not swept yet
            session.emitters.forEach(SseEmitter::complete);
            session = null;
        }
        if (session == null) session = recover(id);
        if (session == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Game session not found.");
        session.lastAccess = System.currentTimeMillis();
        return session;
    }

    // ---------------------------------------------------------------- session state

    /** All mutable fields are guarded by synchronized (session). */
    private static final class Session {
        private final String id;
        private final Opening opening;                       // null for restored games (nothing left to generate)
        private final String title;
        private final String genre;
        private final TreeMap<Integer, Section> sections = new TreeMap<>();
        private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
        private final Object sendLock = new Object();
        private volatile long lastAccess = System.currentTimeMillis();
        private String difficulty;                           // null until the player chooses (never null for library books)
        private boolean library;                             // a ready-made book: no difficulty choice
        private boolean storyReady;
        private boolean storyGenerating;
        private String storyError;
        private int revision;
        private int currentSectionId;
        private int health = 10;
        private boolean finished;
        private boolean victory;
        private boolean dead;
        private String lastConsequence;
        private Integer lastHealthChange;

        /** A new game: only the opening exists, the rest is generated. */
        private Session(String id, Opening opening) {
            this.id = id;
            this.opening = opening;
            this.title = opening.adventure().title();
            this.genre = opening.adventure().genre();
            for (Section section : opening.adventure().sections()) {
                if (section != null) sections.put(section.id(), section);
            }
            this.currentSectionId = StoryPlan.OPENING_ID;
        }

        /** A restored game: the whole story is already in the save file. */
        private Session(String id, Adventure adventure, int currentSectionId, String difficulty) {
            this.id = id;
            this.opening = null;
            this.title = adventure.title();
            this.genre = adventure.genre();
            for (Section section : adventure.sections()) {
                if (section != null) sections.put(section.id(), section);
            }
            this.currentSectionId = currentSectionId;
            this.difficulty = difficulty;
            this.storyReady = true;
        }

        /** A game brought back from its autosave. Generation that was running when the backend stopped is lost, so say so. */
        private Session(Snapshot snapshot) {
            this.id = snapshot.id();
            this.opening = snapshot.opening();
            this.title = snapshot.adventure().title();
            this.genre = snapshot.adventure().genre();
            for (Section section : snapshot.adventure().sections()) {
                if (section != null) sections.put(section.id(), section);
            }
            this.difficulty = snapshot.difficulty();
            this.library = snapshot.library();
            this.currentSectionId = snapshot.currentSectionId();
            this.health = snapshot.health();
            this.finished = snapshot.finished();
            this.victory = snapshot.victory();
            this.dead = snapshot.dead();
            this.lastConsequence = snapshot.lastConsequence();
            this.lastHealthChange = snapshot.lastHealthChange();
            this.storyReady = snapshot.storyReady();
            this.storyError = snapshot.storyGenerating() ? "The story was interrupted. Try again." : snapshot.storyError();
            this.revision = snapshot.revision() + 1;
        }

        private Snapshot snapshot() {
            return new Snapshot(id, adventure(), opening, difficulty, library, currentSectionId, health, finished, victory, dead,
                    lastConsequence, lastHealthChange, storyReady, storyGenerating, storyError, revision);
        }

        private Adventure adventure() {
            return new Adventure(title, genre, List.copyOf(sections.values()));
        }

        private GameState view() {
            return new GameState(id, adventure(), difficulty, currentSectionId, health,
                    finished, victory, dead, lastConsequence, lastHealthChange,
                    storyReady, storyGenerating, storyError, revision, library);
        }
    }
}