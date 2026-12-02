package com.adventuregame;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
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

import static com.adventuregame.GameModels.*;

@Service
public class GameService {
    private static final Logger log = LoggerFactory.getLogger(GameService.class);

    private final OpeningPool openings;
    private final OpenAiStoryGenerator generator;
    private final Duration sessionTtl;
    private final ConcurrentMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService janitor = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("game-janitor").factory());

    public GameService(OpeningPool openings, OpenAiStoryGenerator generator, AppProperties props) {
        this.openings = openings;
        this.generator = generator;
        this.sessionTtl = props.game().sessionTtl();
        // Games are removed once they have been idle for the whole TTL, even if nobody starts a new game.
        this.janitor.scheduleWithFixedDelay(this::evictExpired, 1, 1, TimeUnit.MINUTES);
    }

    @PreDestroy
    void shutdown() {
        janitor.shutdownNow();
        workers.shutdownNow();
    }

    // ---------------------------------------------------------------- starting a game

    /** Takes a pooled opening and starts generating the rest of the story straight away. */
    public GameState start(String genre) {
        evictExpired();
        Opening opening = openings.take(genre);
        if (opening.adventure().sections() == null || opening.adventure().sections().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "OpenAI returned no opening scene.");
        }
        Session session = new Session(UUID.randomUUID().toString(), opening);
        session.storyGenerating = true;
        sessions.put(session.id, session);
        spawnWaves(session, StoryPlan.WAVES);
        return get(session.id);
    }

    /** Starts a game from a ready-made book. The whole story exists, so play can begin straight away. */
    public GameState startBook(Adventure adventure, int startId) {
        evictExpired();
        // Library books have no difficulty choice: they are played exactly as written ("Medium" = values unchanged).
        Session session = new Session(UUID.randomUUID().toString(), adventure, startId, "Medium");
        session.library = true;
        session.visitedSections.add(startId);
        sessions.put(session.id, session);
        synchronized (session) { return session.view(); }
    }

    /** Hover/focus hint from the client: top up the opening pool for this genre. */
    public void warm(String genre) { openings.refill(genre); }

    /** Difficulty only changes how health changes are tuned while playing, so it never waits on generation. */
    public GameState chooseDifficulty(String id, String difficulty) {
        Session session = getSession(id);
        synchronized (session) {
            if (session.difficulty != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "A difficulty has already been chosen.");
            }
            session.difficulty = difficulty;
            session.revision++;
        }
        publish(session);
        return get(id);
    }

    public GameState retryGeneration(String id) {
        Session session = getSession(id);
        List<List<Integer>> waves;
        synchronized (session) {
            if (session.storyReady) return session.view();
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
                return session.view();
            }
            session.storyGenerating = true;
            session.storyError = null;
            session.revision++;
        }
        spawnWaves(session, waves);
        publish(session);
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
            List<Section> written = generator.generateSections(session.opening, ids);
            if (!sessions.containsKey(session.id)) return;
            synchronized (session) {
                for (Section section : written) session.sections.put(section.id(), section);
                session.revision++;
            }
            publish(session);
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
            int healthChange = tune(choice.healthChange() == null ? 0 : choice.healthChange(), session.difficulty);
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
                session.decisions.add(new Decision(current.id(), choice.description(), targetId, healthChange, choice.consequenceText(), 0));
                session.revision++;
                return session.view();
            }
            session.health = nextHealth;
            session.decisions.add(new Decision(current.id(), choice.description(), targetId, healthChange, choice.consequenceText(), nextHealth));
            session.currentSectionId = targetId;
            if (!session.visitedSections.contains(targetId)) session.visitedSections.add(targetId);
            if ("END".equals(next.type())) {
                session.finished = true;
                session.victory = "VICTORY".equals(next.outcome());
            }
            session.revision++;
            return session.view();
        }
    }

    /**
     * Stories are written (or generated) at Medium balance; difficulty is applied here, when a choice is made.
     * Gains are never changed. Easy halves losses, Hard x1.5, Very Hard x1.8, and no loss exceeds 10.
     */
    static int tune(int change, String difficulty) {
        if (change >= 0) return change;
        int base = Math.min(10, -change);
        int loss = switch (difficulty == null ? "Medium" : difficulty) {
            case "Easy" -> (int) Math.ceil(base * 0.5);
            case "Hard" -> Math.min(10, (int) Math.ceil(base * 1.5));
            case "Very Hard" -> Math.min(10, (int) Math.ceil(base * 1.8));
            default -> base;
        };
        return -loss;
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
                    session.currentSectionId, session.health, List.copyOf(session.visitedSections),
                    List.copyOf(session.decisions), false, session.finished, session.victory, session.dead,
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
        session.visitedSections.addAll(save.visitedSections() == null ? List.of() : save.visitedSections());
        if (!session.visitedSections.contains(save.currentSectionId())) session.visitedSections.add(save.currentSectionId());
        session.decisions.addAll(save.decisions() == null ? List.of() : save.decisions());
        session.finished = save.finished();
        session.dead = save.dead() || save.health() == 0;
        Section current = session.sections.get(save.currentSectionId());
        session.victory = !session.dead && current != null && "END".equals(current.type()) && "VICTORY".equals(current.outcome());
        session.finished = session.finished || session.dead || (current != null && "END".equals(current.type()));
        sessions.put(id, session);
        synchronized (session) { return session.view(); }
    }

    // ---------------------------------------------------------------- session housekeeping

    public void stop(String id) {
        Session session = sessions.remove(id);
        if (session != null) session.emitters.forEach(SseEmitter::complete);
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
        private final List<Integer> visitedSections = new ArrayList<>();
        private final List<Decision> decisions = new ArrayList<>();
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
            this.visitedSections.add(StoryPlan.OPENING_ID);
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

        private Adventure adventure() {
            return new Adventure(title, genre, List.copyOf(sections.values()));
        }

        private GameState view() {
            return new GameState(id, adventure(), difficulty, currentSectionId, health, List.copyOf(visitedSections),
                    List.copyOf(decisions), finished, victory, dead, lastConsequence, lastHealthChange,
                    storyReady, storyGenerating, storyError, revision, library);
        }
    }
}