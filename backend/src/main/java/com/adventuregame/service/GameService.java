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
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.adventuregame.model.GameModels.*;

@Service
public class GameService {
    private static final Logger log = LoggerFactory.getLogger(GameService.class);

    private final OpenAiStoryGenerator generator;
    private final GameStore store;
    private final Duration sessionTtl;
    private final Duration savedGameTtl;
    private final int maxGames;
    private final int maxSaves;
    private final ConcurrentMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService janitor = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("game-janitor").factory());

    public GameService(OpenAiStoryGenerator generator, AppProperties props, GameStore store) {
        this.generator = generator;
        this.store = store;
        this.sessionTtl = props.game().sessionTtl();
        this.savedGameTtl = props.game().savedGameTtl();
        this.maxGames = props.game().maxGames();
        this.maxSaves = props.game().maxSaves();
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
     * Writes the opening. The rest of the story is written once the player has chosen a difficulty,
     * so it can be as dangerous as that level asks while the player reads the first page.
     */
    public GameState start(String genre) {
        requireCapacity();
        Opening opening = generator.generateOpening(genre);
        if (opening.adventure().sections() == null || opening.adventure().sections().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OpenAI returned no opening scene.");
        }
        Session session = new Session(UUID.randomUUID().toString(),
                newGame(opening.adventure(), opening, null, false, StoryPlan.OPENING_ID));
        sessions.put(session.id, session);
        persist(session);
        return get(session.id);
    }

    /** Starts a game from a ready-made book. The whole story exists, so play can begin straight away. */
    public GameState startBook(Adventure adventure, int startId) {
        // No capacity check: a library game costs no AI call, and starting them is rate-limited.
        // Library books have no difficulty choice: they are played exactly as written ("Medium" = values unchanged).
        Session session = new Session(UUID.randomUUID().toString(), newGame(adventure, null, "Medium", true, startId));
        sessions.put(session.id, session);
        persist(session);
        synchronized (session) { return session.view(); }
    }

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
        persist(session);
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

    // ---------------------------------------------------------------- resume codes

    /** Stores the game on the server and returns a new code for it (the previous code of this game stops working). */
    public String createResumeCode(String id) {
        Session session = getSession(id);
        Snapshot snapshot;
        synchronized (session) {
            if (!session.storyReady) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Wait until the story is ready before saving progress.");
            }
            if (session.difficulty == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Choose a difficulty before saving progress.");
            }
            snapshot = session.snapshot();
        }
        try {
            if (store.countSaves() >= maxSaves) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Saving is full right now. Try again later.");
            }
        } catch (DataAccessException exception) {
            throw unavailable(exception);
        }
        // Short codes can collide with another game's code; draw again until a free one is found.
        for (int attempt = 0; attempt < 50; attempt++) {
            String code = ResumeCode.generate();
            try {
                store.putSave(ResumeCode.hash(code), id, snapshot);
                return code;
            } catch (DuplicateKeyException collision) {
                // try another code
            } catch (DataAccessException exception) {
                throw unavailable(exception);
            }
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Could not create a resume code. Try again.");
    }

    /** Continues a stored game as a new game, so the same code can be used again on another device. */
    public GameState resume(String code) {
        String normalized = ResumeCode.normalize(code);
        Snapshot snapshot;
        try {
            snapshot = normalized == null ? null : store.findSave(ResumeCode.hash(normalized), savedGameTtl);
        } catch (DataAccessException exception) {
            throw unavailable(exception);
        }
        if (snapshot == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "That resume code was not found or has expired.");
        if (!snapshot.library()) requireCapacity();
        Session session = new Session(UUID.randomUUID().toString(), snapshot);
        sessions.put(session.id, session);
        persist(session);
        synchronized (session) { return session.view(); }
    }

    private static ResponseStatusException unavailable(Exception cause) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Saving is unavailable right now. Try again shortly.", cause);
    }

    // ---------------------------------------------------------------- session housekeeping

    public void stop(String id) {
        sessions.remove(id);
        store.deleteGame(id);                       // at once, so a reload cannot bring the game back from its autosave
    }

    /** Every AI game costs several OpenAI calls, so the number of live AI games is capped. Library games do not count. */
    private void requireCapacity() {
        evictExpired();
        if (sessions.values().stream().filter(session -> !session.library).count() >= maxGames) {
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
        workers.submit(() -> { if (sessions.containsKey(snapshot.id())) store.saveGame(snapshot); });   // not for a closed game
    }

    /** After a restart the game is not in memory; bring it back from its autosave. */
    private Session recover(String id) {
        Snapshot snapshot = store.loadGame(id, sessionTtl);
        if (snapshot == null) return null;
        Session loaded = new Session(snapshot.id(), snapshot);
        Session existing = sessions.putIfAbsent(id, loaded);
        return existing != null ? existing : loaded;
    }

    private void evictExpired() {
        long cutoff = System.currentTimeMillis() - sessionTtl.toMillis();
        sessions.values().removeIf(session -> session.lastAccess < cutoff);
    }

    private Session getSession(String id) {
        Session session = sessions.get(id);
        if (session != null && session.lastAccess < System.currentTimeMillis() - sessionTtl.toMillis()) {
            sessions.remove(id);                                            // expired but not swept yet
            session = null;
        }
        if (session == null) session = recover(id);
        if (session == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Game session not found.");
        session.lastAccess = System.currentTimeMillis();
        return session;
    }

    /** The starting position of a new game: full health, nothing played yet. A library book has its whole story and is ready. */
    private static Snapshot newGame(Adventure adventure, Opening opening, String difficulty, boolean library, int startId) {
        return new Snapshot(null, adventure, opening, difficulty, library, startId, 10, false, false, false, null, null,
                library, false, null, 0);
    }

    // ---------------------------------------------------------------- session state

    /** All mutable fields are guarded by synchronized (session). */
    private static final class Session {
        private final String id;
        private final Opening opening;                       // null for library books (nothing left to generate)
        private final String title;
        private final String genre;
        private final TreeMap<Integer, Section> sections = new TreeMap<>();
        private volatile long lastAccess = System.currentTimeMillis();
        private String difficulty;                           // null until the player chooses (never null for library books)
        private final boolean library;                       // a ready-made book: no difficulty choice
        private boolean storyReady;
        private boolean storyGenerating;
        private String storyError;
        private int revision;
        private int currentSectionId;
        private int health;
        private boolean finished;
        private boolean victory;
        private boolean dead;
        private String lastConsequence;
        private Integer lastHealthChange;

        /**
         * Every game is built from a snapshot: a new one (see newGame), one stored behind a resume code, or one brought back
         * from its autosave. Generation that was running when the backend stopped is lost, so say so.
         */
        private Session(String id, Snapshot snapshot) {
            this.id = id;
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