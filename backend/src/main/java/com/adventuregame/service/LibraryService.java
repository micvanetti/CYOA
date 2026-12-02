package com.adventuregame.service;

import com.adventuregame.config.AppProperties;
import com.adventuregame.util.BookDifficulty;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Stream;

import static com.adventuregame.model.GameModels.*;

/**
 * Reads ready-made books (one .json file each) from a folder on the server.
 * There is no upload endpoint: whoever can write to the folder is the admin.
 * The folder is re-read whenever a file is added, changed or removed, so no restart is needed.
 */
@Service
public class LibraryService {
    private static final Logger log = LoggerFactory.getLogger(LibraryService.class);

    // ---- the on-disk book format (unknown fields such as "difficulty" are ignored)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record BookFile(String title, String author, String genre, String description, List<BookSection> sections) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record BookSection(Integer id, String text, String type, String outcome, List<BookOption> options) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record BookOption(String description, Integer gotoId, BookConsequence consequence) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record BookConsequence(String type, String value, String text) { }

    /**
     * What the library list shows. description and genre come from the book file when it defines them,
     * otherwise from Ollama; "pending" means Ollama has not answered yet.
     */
    public record BookSummary(String id, String title, String author, String description, String genre,
                              String difficulty, int sections, boolean pending) { }

    private record Book(String id, String title, String author, String fileDescription, String fileGenre,
                        Adventure adventure, int startId, String difficulty, Path file) { }

    private static final long RETRY_AFTER_MS = 60_000;

    private final ObjectMapper objectMapper;
    private final OllamaBookDescriber describer;
    private final Path directory;
    /** Answers from Ollama, shown at once; they are also written into the book's file, which is where they live. */
    private final ConcurrentMap<String, OllamaBookDescriber.Described> described = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> retryAt = new ConcurrentHashMap<>();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final ExecutorService describing = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("library-describer").factory());
    private String signature = null;
    private Map<String, Book> books = Map.of();

    public LibraryService(AppProperties props, ObjectMapper objectMapper, OllamaBookDescriber describer) {
        this.objectMapper = objectMapper;
        this.describer = describer;
        this.directory = Path.of(props.library().directory()).toAbsolutePath();
        try {
            Files.createDirectories(directory);
        } catch (IOException exception) {
            log.warn("Could not create the library folder {}: {}", directory, exception.getMessage());
        }
        log.info("Library folder: {}", directory);
    }

    @PreDestroy
    void shutdown() { describing.shutdownNow(); }

    public List<BookSummary> list() {
        Map<String, Book> current = refresh();
        scheduleDescriptions(current.values());
        return current.values().stream().map(this::summary).toList();
    }

    /** The adventure and its first section id, or null when there is no such book. */
    public Started open(String id) {
        Book book = refresh().get(id);
        if (book == null) return null;
        Adventure adventure = book.adventure();
        String genre = summary(book).genre();
        return new Started(new Adventure(adventure.title(), genre == null ? "Library" : genre, adventure.sections()), book.startId());
    }

    public record Started(Adventure adventure, int startId) { }

    // ---------------------------------------------------------------- descriptions from Ollama

    private BookSummary summary(Book book) {
        OllamaBookDescriber.Described answer = described.get(book.id());
        String description = book.fileDescription() != null ? book.fileDescription() : answer != null ? answer.description() : null;
        String genre = book.fileGenre() != null ? book.fileGenre() : answer != null ? answer.genre() : null;
        boolean needed = description == null || genre == null;
        Long retry = retryAt.get(book.id());
        boolean waiting = describer.enabled() && needed && (retry == null || System.currentTimeMillis() >= retry);
        if (genre == null && !waiting) genre = "Library";
        return new BookSummary(book.id(), book.title(), book.author(), description, genre, book.difficulty(), book.adventure().sections().size(), waiting);
    }

    /** Queues one Ollama request per book that still needs a description or genre. Runs one at a time. */
    private void scheduleDescriptions(Iterable<Book> all) {
        if (!describer.enabled()) return;
        for (Book book : all) {
            if (!summary(book).pending() || !inFlight.add(book.id())) continue;
            describing.submit(() -> describe(book));
        }
    }

    private void describe(Book book) {
        try {
            OllamaBookDescriber.Described answer = describer.describe(book.title(), book.author(), book.adventure());
            answer = new OllamaBookDescriber.Described(answer.description(), answer.genre() == null ? "Library" : answer.genre());
            described.put(book.id(), answer);
            writeIntoFile(book, answer);
            log.info("Catalogued library book {}: {}", book.id(), answer.genre());
        } catch (Exception exception) {
            log.warn("Could not catalogue library book {} with Ollama ({}). Is Ollama running and the model pulled?",
                    book.id(), exception.getMessage());
            retryAt.put(book.id(), System.currentTimeMillis() + RETRY_AFTER_MS);
        } finally {
            inFlight.remove(book.id());
        }
    }

    /** Adds the missing "genre" and "description" at the top of the book file and leaves the rest of the file as it was. */
    private void writeIntoFile(Book book, OllamaBookDescriber.Described answer) {
        try {
            String text = Files.readString(book.file());
            int open = text.indexOf('{');
            if (open < 0) return;
            StringBuilder added = new StringBuilder();
            if (book.fileGenre() == null) added.append("\n  \"genre\": ").append(objectMapper.writeValueAsString(answer.genre())).append(',');
            if (book.fileDescription() == null) added.append("\n  \"description\": ").append(objectMapper.writeValueAsString(answer.description())).append(',');
            if (added.isEmpty()) return;
            Path temporary = book.file().resolveSibling(book.file().getFileName() + ".tmp");
            Files.writeString(temporary, text.substring(0, open + 1) + added + text.substring(open + 1));
            Files.move(temporary, book.file(), StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception exception) {
            log.warn("Could not write the description into {}: {}", book.file().getFileName(), exception.getMessage());
        }
    }

    // ---------------------------------------------------------------- loading

    private synchronized Map<String, Book> refresh() {
        List<Path> files = jsonFiles();
        StringBuilder current = new StringBuilder();
        for (Path file : files) {
            try {
                current.append(file.getFileName()).append(':').append(Files.getLastModifiedTime(file).toMillis())
                        .append(':').append(Files.size(file)).append(';');
            } catch (IOException ignored) { }
        }
        if (current.toString().equals(signature)) return books;

        Map<String, Book> loaded = new LinkedHashMap<>();
        for (Path file : files) {
            String name = file.getFileName().toString();
            String id = name.substring(0, name.length() - ".json".length());
            try {
                loaded.put(id, parse(id, file));
            } catch (Exception exception) {
                log.warn("Skipping library file {}: {}", name, exception.getMessage());
            }
        }
        signature = current.toString();
        books = loaded;
        log.info("Library loaded: {} book(s) from {} file(s)", loaded.size(), files.size());
        return books;
    }

    private List<Path> jsonFiles() {
        if (!Files.isDirectory(directory)) return List.of();
        try (Stream<Path> stream = Files.list(directory)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().toLowerCase().endsWith(".json"))
                    .sorted().toList();
        } catch (IOException exception) {
            log.warn("Could not read the library folder: {}", exception.getMessage());
            return List.of();
        }
    }

    private Book parse(String id, Path file) throws IOException {
        BookFile book = objectMapper.readValue(Files.readString(file), BookFile.class);
        if (book == null || blank(book.title())) throw new IllegalArgumentException("missing \"title\"");
        if (book.sections() == null || book.sections().isEmpty()) throw new IllegalArgumentException("no sections");

        Set<Integer> ids = new HashSet<>();
        for (BookSection section : book.sections()) {
            if (section == null || section.id() == null) throw new IllegalArgumentException("a section has no id");
            if (!ids.add(section.id())) throw new IllegalArgumentException("duplicate section id " + section.id());
            if (blank(section.text())) throw new IllegalArgumentException("section " + section.id() + " has no text");
        }

        List<Section> sections = new ArrayList<>();
        Integer startId = null;
        for (BookSection section : book.sections()) {
            String type = section.type() == null ? "NODE" : section.type().toUpperCase();
            if (!Set.of("BEGIN", "NODE", "END").contains(type)) {
                throw new IllegalArgumentException("section " + section.id() + " has unknown type " + section.type());
            }
            if ("BEGIN".equals(type)) {
                if (startId != null) throw new IllegalArgumentException("more than one BEGIN section");
                startId = section.id();
            }
            List<Choice> options = new ArrayList<>();
            if (!"END".equals(type)) {
                if (section.options() == null || section.options().isEmpty()) {
                    throw new IllegalArgumentException("section " + section.id() + " has no options and is not an END");
                }
                for (BookOption option : section.options()) {
                    if (option == null || blank(option.description())) {
                        throw new IllegalArgumentException("section " + section.id() + " has an option without description");
                    }
                    if (option.gotoId() == null || !ids.contains(option.gotoId())) {
                        throw new IllegalArgumentException("section " + section.id() + " links to missing section " + option.gotoId());
                    }
                    options.add(new Choice(option.description(),
                            option.consequence() == null ? null : option.consequence().text(),
                            healthChange(section.id(), option.consequence()), option.gotoId()));
                }
            }
            // An END section is a win unless the file says outcome "ENDING"; dying happens when health reaches 0.
            String outcome = "END".equals(type)
                    ? ("ENDING".equalsIgnoreCase(section.outcome()) ? "ENDING" : "VICTORY") : "NONE";
            sections.add(new Section(section.id(), section.text(), type, outcome, "END".equals(type) ? List.of() : options));
        }
        if (startId == null) throw new IllegalArgumentException("no BEGIN section");

        Adventure adventure = new Adventure(book.title(), "Library", sections);
        return new Book(id, book.title(), blank(book.author()) ? null : book.author(),
                blank(book.description()) ? null : book.description(), blank(book.genre()) ? null : book.genre(),
                adventure, startId, BookDifficulty.rate(sections, startId), file);
    }

    private static int healthChange(int sectionId, BookConsequence consequence) {
        if (consequence == null || consequence.type() == null) return 0;
        int value;
        try {
            value = Math.abs(Integer.parseInt(consequence.value().trim()));
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("section " + sectionId + " has a consequence with a non-numeric value");
        }
        return switch (consequence.type().toUpperCase()) {
            case "LOSE_HEALTH" -> -value;
            case "GAIN_HEALTH" -> value;
            default -> throw new IllegalArgumentException("section " + sectionId + " has unknown consequence type " + consequence.type());
        };
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
}