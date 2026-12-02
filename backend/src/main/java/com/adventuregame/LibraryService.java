package com.adventuregame;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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

import static com.adventuregame.GameModels.*;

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
                              int sections, boolean pending) { }

    private record Book(String id, String title, String author, String fileDescription, String fileGenre,
                        Adventure adventure, int startId, String fileSignature) { }

    /** Cached Ollama answer for one book file version. */
    record Meta(String fileSignature, String description, String genre, boolean failed, long retryAt) { }

    record CacheFile(Map<String, Meta> books) { }

    private static final long RETRY_AFTER_MS = 60_000;

    private final ObjectMapper objectMapper;
    private final OllamaBookDescriber describer;
    private final Path directory;
    private final Path cacheFile;
    private final ConcurrentMap<String, Meta> metas = new ConcurrentHashMap<>();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final ExecutorService describing = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("library-describer").factory());
    private String signature = null;
    private Map<String, Book> books = Map.of();

    public LibraryService(AppProperties props, ObjectMapper objectMapper, OllamaBookDescriber describer) {
        this.objectMapper = objectMapper;
        this.describer = describer;
        this.directory = Path.of(props.library().directory()).toAbsolutePath();
        this.cacheFile = directory.resolve(".cache").resolve("metadata.json");
        try {
            Files.createDirectories(directory);
        } catch (IOException exception) {
            log.warn("Could not create the library folder {}: {}", directory, exception.getMessage());
        }
        loadCache();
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
        Meta meta = metas.get(book.id());
        boolean current = meta != null && meta.fileSignature().equals(book.fileSignature());
        boolean ok = current && !meta.failed();
        String description = book.fileDescription() != null ? book.fileDescription() : ok ? meta.description() : null;
        String genre = book.fileGenre() != null ? book.fileGenre() : ok ? meta.genre() : null;
        boolean needed = description == null || genre == null;
        boolean waiting = describer.enabled() && needed && !(current && meta.failed() && System.currentTimeMillis() < meta.retryAt());
        if (genre == null && !waiting) genre = "Library";
        return new BookSummary(book.id(), book.title(), book.author(), description, genre, book.adventure().sections().size(), waiting);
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
            OllamaBookDescriber.Described described = describer.describe(book.title(), book.author(), book.adventure());
            metas.put(book.id(), new Meta(book.fileSignature(), described.description(),
                    described.genre() == null ? "Library" : described.genre(), false, 0));
            log.info("Catalogued library book {}: {}", book.id(), described.genre());
        } catch (Exception exception) {
            log.warn("Could not catalogue library book {} with Ollama ({}). Is Ollama running and the model pulled?",
                    book.id(), exception.getMessage());
            metas.put(book.id(), new Meta(book.fileSignature(), null, null, true, System.currentTimeMillis() + RETRY_AFTER_MS));
        } finally {
            inFlight.remove(book.id());
            saveCache();
        }
    }

    private void loadCache() {
        if (!Files.isRegularFile(cacheFile)) return;
        try {
            CacheFile saved = objectMapper.readValue(Files.readString(cacheFile), CacheFile.class);
            if (saved == null || saved.books() == null) return;
            saved.books().forEach((id, meta) -> { if (!meta.failed()) metas.put(id, meta); });
        } catch (Exception exception) {
            log.warn("Ignoring unreadable library cache {}: {}", cacheFile, exception.getMessage());
        }
    }

    private synchronized void saveCache() {
        try {
            Files.createDirectories(cacheFile.getParent());
            Map<String, Meta> good = new LinkedHashMap<>();
            metas.forEach((id, meta) -> { if (!meta.failed()) good.put(id, meta); });
            Files.writeString(cacheFile, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(new CacheFile(good)));
        } catch (Exception exception) {
            log.warn("Could not save the library cache: {}", exception.getMessage());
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
                loaded.put(id, parse(id, file, fileSignature(file)));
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

    private static String fileSignature(Path file) throws IOException {
        return Files.getLastModifiedTime(file).toMillis() + ":" + Files.size(file);
    }

    private Book parse(String id, Path file, String fileSignature) throws IOException {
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
                adventure, startId, fileSignature);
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