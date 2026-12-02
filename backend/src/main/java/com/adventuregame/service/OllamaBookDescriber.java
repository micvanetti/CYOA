package com.adventuregame.service;

import com.adventuregame.config.AppProperties;

import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.adventuregame.model.GameModels.Adventure;
import static com.adventuregame.model.GameModels.Section;

/**
 * Asks a local Ollama model (gemma3:1b by default) for a short description and a genre for a library book.
 * The reply is forced into a {description, genre} JSON shape through Ollama's structured-output "format" schema;
 * the genre itself is up to the model.
 */
@Service
public class OllamaBookDescriber {
    /** description is never blank; genre is free text chosen by the model, tidied up, or null if it gave none. */
    public record Described(String description, String genre) { }

    private static final int MAX_CHARS = 2800;
    private static final int OTHER_SCENE_CHARS = 280;

    private static final String INSTRUCTIONS = """
            You catalogue interactive adventure books for a library.
            Given a book's title and some of its scenes, reply with JSON containing:
            - "description": one or two sentences, at most 35 words, in the present tense, that tell a reader what the
              book is about. Write it in your own words: never copy or quote sentences from the scenes.
              No spoilers, no mention of "sections", "choices" or "the player".
            - "genre": the genre of the book as a short label of one to three words (for example "Fantasy",
              "Cozy Mystery", "Space Opera", "Gothic Horror"). Choose whatever genre fits the book best.
            """;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final AppProperties.Ollama config;

    public OllamaBookDescriber(AppProperties props, ObjectMapper objectMapper) {
        this.config = props.ollama();
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(java.time.Duration.ofSeconds(5));
        factory.setReadTimeout(config.timeout());
        this.restClient = RestClient.builder().baseUrl(config.url()).requestFactory(factory).build();
    }

    public boolean enabled() { return config.enabled(); }

    public Described describe(String title, String author, Adventure adventure) throws Exception {
        // A small model sometimes pastes the opening scene as the description; ask once more, then give up.
        Described described = ask(title, author, adventure, false);
        if (copiesStory(described.description(), adventure)) described = ask(title, author, adventure, true);
        if (copiesStory(described.description(), adventure)) throw new IllegalStateException("The description copied the story text");
        return described;
    }

    /** True when the description repeats five or more words in a row from one of the book's scenes. */
    static boolean copiesStory(String description, Adventure adventure) {
        if (description == null) return false;
        List<String> words = words(description);
        if (words.size() < 5) return false;
        List<String> story = new ArrayList<>();
        for (Section section : adventure.sections()) story.add(" " + String.join(" ", words(section.text())) + " ");
        for (int i = 0; i + 5 <= words.size(); i++) {
            String run = " " + String.join(" ", words.subList(i, i + 5)) + " ";
            for (String scene : story) if (scene.contains(run)) return true;
        }
        return false;
    }

    private static List<String> words(String text) {
        String cleaned = text == null ? "" : text.toLowerCase().replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
        return cleaned.isEmpty() ? List.of() : List.of(cleaned.split(" "));
    }

    private Described ask(String title, String author, Adventure adventure, boolean strict) throws Exception {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("description", Map.of("type", "string"));
        properties.put("genre", Map.of("type", "string"));
        schema.put("properties", properties);
        schema.put("required", List.of("description", "genre"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", config.model());
        body.put("stream", false);
        body.put("format", schema);
        body.put("options", Map.of("temperature", 0.2, "num_ctx", 4096, "num_predict", 220));
        body.put("messages", List.of(
                Map.of("role", "system", "content", strict
                        ? INSTRUCTIONS + "\nYour previous answer repeated the book's own text. Summarise it with different words."
                        : INSTRUCTIONS),
                Map.of("role", "user", "content", prompt(title, author, adventure))));

        String response = restClient.post().uri("/api/chat")
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().body(String.class);
        JsonNode content = objectMapper.readTree(response).path("message").path("content");
        if (content.isMissingNode() || content.asString().isBlank()) throw new IllegalStateException("Ollama returned no content");

        JsonNode result = objectMapper.readTree(content.asString());
        String description = result.path("description").asString("").trim();
        if (description.isEmpty()) throw new IllegalStateException("Ollama returned an empty description");
        return new Described(description, tidyGenre(result.path("genre").asString("")));
    }

    /** "gothic   horror." becomes "Gothic Horror", so the same genre always appears with the same spelling. */
    static String tidyGenre(String raw) {
        String cleaned = raw.replaceAll("[^\\p{L}\\p{N}&' -]", " ").trim().replaceAll("\\s+", " ");
        if (cleaned.isEmpty()) return null;
        if (cleaned.length() > 30) cleaned = cleaned.substring(0, 30).trim();
        StringBuilder result = new StringBuilder();
        for (String word : cleaned.split(" ")) {
            if (!result.isEmpty()) result.append(' ');
            result.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1).toLowerCase());
        }
        return result.toString();
    }

    private static String prompt(String title, String author, Adventure adventure) {
        StringBuilder text = new StringBuilder();
        text.append("Title: ").append(title).append('\n');
        if (author != null) text.append("Author: ").append(author).append('\n');

        List<Section> sections = new ArrayList<>(adventure.sections());
        sections.sort((a, b) -> Boolean.compare("BEGIN".equals(b.type()), "BEGIN".equals(a.type())));   // opening first
        boolean first = true;
        for (Section section : sections) {
            if (text.length() >= MAX_CHARS) break;
            String body = section.text().strip();
            if (!first && body.length() > OTHER_SCENE_CHARS) body = body.substring(0, OTHER_SCENE_CHARS) + "…";
            text.append(first ? "\nOpening scene: " : "\nScene: ").append(body).append('\n');
            first = false;
        }
        return text.toString();
    }
}