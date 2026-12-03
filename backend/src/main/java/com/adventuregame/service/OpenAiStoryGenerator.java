package com.adventuregame.service;

import com.adventuregame.config.AppProperties;
import com.adventuregame.exception.StoryFormatException;
import com.adventuregame.util.StoryPlan;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

import static com.adventuregame.model.GameModels.Adventure;
import static com.adventuregame.model.GameModels.Choice;
import static com.adventuregame.model.GameModels.Opening;
import static com.adventuregame.model.GameModels.Section;

/**
 * Talks to the OpenAI Responses API. Two kinds of calls:
 *  - generateOpening: title, premise, a 9-line outline and section 1 (small and quick).
 *  - generateSections: a few of sections 2-10 at a time; calls are independent so they can run in parallel.
 */
@Service
public class OpenAiStoryGenerator {
    private static final Logger log = LoggerFactory.getLogger(OpenAiStoryGenerator.class);

    private static final int OPENING_MAX_TOKENS = 1600;
    private static final int TOKENS_PER_SECTION = 350;
    private static final int WAVE_TOKEN_OVERHEAD = 200;

    private static final String HEALTH_RULES = """

            HEALTH AND CHOICES:
            - The player begins with 10 health. Choice descriptions name only the action; never put health numbers, damage amounts or health-loss labels in descriptions.
            - Every choice has a consequenceText (one short sentence, no exact health numbers) and an integer healthChange from -10 through +5.
            - {DIFFICULTY_RULE}
            - Each pair of choices offers a safer and a riskier action. Match the consequenceText to the danger of the event.
            - Keep the plot original, genre-specific, readable and internally consistent. Do not include markdown, commentary or extra fields.
            """;

    /** What the player picked decides how dangerous the story is written; maxLoss caps one odd model value. */
    private record Level(String rule, int maxLoss) { }

    private static final Map<String, Level> LEVELS = Map.of(
            "Easy", new Level("Write for EASY difficulty: risky actions cost 1 or 2 health, safe actions cost 0 or restore 1 to 3. A careful player should almost never die.", 2),
            "Medium", new Level("Write for MEDIUM difficulty: risky actions usually cost 2 to 4 health, safe actions cost 0 or restore 1 or 2.", 4),
            "Hard", new Level("Write for HARD difficulty: risky actions cost 3 to 6 health, even careful actions sometimes cost 1 or 2, and restoring health is rare.", 6),
            "Very Hard", new Level("Write for VERY HARD difficulty: risky actions cost 4 to 8 health, careful actions usually cost 1 or 2, restoring health is almost never possible, and a few mistakes are fatal.", 8));

    private static Level level(String difficulty) { return LEVELS.getOrDefault(difficulty, LEVELS.get("Medium")); }

    private static final String OPENING_INSTRUCTIONS = """
            You write compact, coherent, branching choose-your-own-adventure stories.
            Return only JSON matching the supplied schema. Treat the selected genre as the story's creative brief.

            You are planning a 10-section story and writing only its opening scene (section 1).

            Return:
            - title: a short, evocative title.
            - genre: the genre you were given.
            - premise: 2-3 sentences covering the protagonist, the setting, the central threat or goal, and how the story can be won or lost.
            - outline: exactly 9 one-sentence summaries for sections 2 through 10, in order, following the plan below.
            - opening.text: the opening scene, vivid and immersive, about 60-80 words in 3-4 short sentences. Establish the protagonist, immediate setting and a compelling situation with one or two concrete sensory details. Do not reveal what either choice will cause. End with a brief decision question such as "What do you do?". Never put the choices inside the text.
            - opening.options: exactly 2 short, distinct actions.

            PLAN (the app builds the links, you only describe the scenes):
            - Section 1 (opening) leads to sections 2 and 3.
            - Section 2 leads to 4 and 5. Section 3 leads to 5 and 6.
            - Sections 4, 5 and 6 each lead to 7 and 8.
            - Sections 7 and 8 each lead to 9 and 10.
            - Section 9 is the victory ending. Section 10 is the failure ending.
            - Sections 5, 7 and 8 can be reached from more than one earlier scene, so summarise them in a way that works whichever way the player arrived.
            - No choice from sections 1 through 6 leads directly to an ending.
            """ + HEALTH_RULES.replace("{DIFFICULTY_RULE}", LEVELS.get("Medium").rule());

    private static final String WAVE_INSTRUCTIONS = """
            You write part of a compact, coherent, branching choose-your-own-adventure story whose plan is already fixed.
            Return only JSON matching the supplied schema.

            You are given the story's title, genre, premise, the opening scene, a 9-line outline of sections 2-10, and the ids of the sections to write.

            RULES:
            - Write exactly the requested sections, with exactly the requested ids.
            - Each section's text is 1-2 short sentences of narrative prose. Non-ending scenes end with a decision question such as "What do you do?". Never put choices inside the text.
            - Follow the outline entry for each section and stay consistent with the premise and the opening. Other sections are written separately, so do not invent facts the outline does not support.
            - Sections that can be reached from more than one earlier scene must make sense whichever way the player arrived. Do not refer to specific earlier events.
            - A non-ending section has exactly 2 options, in the order given, one per destination. Each option is a short action that naturally leads to its destination's summary.
            - Ending sections (victory and failure) contain ending prose and an empty options array.
            """ + HEALTH_RULES;

    record ChoiceDto(String description, String consequenceText, Integer healthChange) { }
    record OpeningSceneDto(String text, List<ChoiceDto> options) { }
    record OpeningDto(String title, String genre, String premise, List<String> outline, OpeningSceneDto opening) { }
    record SectionDto(int id, String text, List<ChoiceDto> options) { }
    record WaveDto(List<SectionDto> sections) { }

    private record Call<T>(String label, String model, String instructions, String input, int maxTokens,
                           String schemaName, Map<String, Object> schema, Function<String, T> parser) { }

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final AppProperties.OpenAi config;
    private final Semaphore permits;
    private final UsageTracker usage;

    public OpenAiStoryGenerator(AppProperties props, ObjectMapper objectMapper, UsageTracker usage) {
        this.config = props.openai();
        this.objectMapper = objectMapper;
        this.usage = usage;
        this.permits = new Semaphore(Math.max(1, config.maxConcurrentCalls()));
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(config.connectTimeout());
        factory.setReadTimeout(config.readTimeout());
        this.restClient = RestClient.builder().baseUrl(config.url()).requestFactory(factory).build();
    }

    // ---------------------------------------------------------------- public API

    public Opening generateOpening(String genre) {
        String input = "Genre: " + genre + "\nPlan the story and write its opening scene.";
        return generate(new Call<>("opening", config.openingModel(), OPENING_INSTRUCTIONS, input,
                OPENING_MAX_TOKENS, "story_opening", openingSchema(),
                content -> toOpening(genre, parse(content, OpeningDto.class))));
    }

    /** Writes some of sections 2-10, as dangerous as the chosen difficulty asks. */
    public List<Section> generateSections(Opening opening, List<Integer> ids, String difficulty) {
        String input = waveInput(opening, ids);
        int maxTokens = TOKENS_PER_SECTION * ids.size() + WAVE_TOKEN_OVERHEAD;
        Level level = level(difficulty);
        return generate(new Call<>("sections " + ids, config.waveModel(),
                WAVE_INSTRUCTIONS.replace("{DIFFICULTY_RULE}", level.rule()), input,
                maxTokens, "story_sections", waveSchema(ids.size()),
                content -> toSections(ids, parse(content, WaveDto.class), level.maxLoss())));
    }

    // ---------------------------------------------------------------- prompts

    private String waveInput(Opening opening, List<Integer> ids) {
        Adventure adventure = opening.adventure();
        Section begin = adventure.sections().getFirst();
        List<Integer> openingTargets = StoryPlan.LINKS.get(StoryPlan.OPENING_ID);

        StringBuilder text = new StringBuilder();
        text.append("Title: ").append(adventure.title()).append('\n');
        text.append("Genre: ").append(adventure.genre()).append('\n');
        text.append("Premise: ").append(opening.premise()).append("\n\n");
        text.append("Opening scene (section 1):\n").append(begin.text()).append("\n");
        text.append("Opening choices:\n");
        for (int i = 0; i < begin.options().size(); i++) {
            text.append("- ").append(begin.options().get(i).description())
                    .append(" -> section ").append(openingTargets.get(i)).append('\n');
        }
        text.append("\nOutline of sections 2-10:\n");
        for (int id = 2; id <= 10; id++) text.append(id).append(". ").append(summary(opening, id)).append('\n');

        text.append("\nWrite exactly these sections:\n");
        for (int id : ids) {
            if (StoryPlan.isEnding(id)) {
                text.append("- Section ").append(id)
                        .append(id == StoryPlan.VICTORY_ID ? " (victory ending): " : " (failure ending): ")
                        .append(summary(opening, id)).append(" Options: empty array.\n");
                continue;
            }
            List<Integer> targets = StoryPlan.LINKS.get(id);
            text.append("- Section ").append(id).append(": ").append(summary(opening, id));
            for (int i = 0; i < targets.size(); i++) {
                text.append(" Option ").append(i + 1).append(" leads to section ").append(targets.get(i))
                        .append(" (").append(summary(opening, targets.get(i))).append(").");
            }
            int openingIndex = openingTargets.indexOf(id);
            if (openingIndex >= 0) {
                text.append(" The player arrives here after choosing: \"")
                        .append(begin.options().get(openingIndex).description()).append("\".");
            }
            text.append('\n');
        }
        return text.toString();
    }

    private static String summary(Opening opening, int id) {
        return opening.outline().get(id - 2);
    }

    // ---------------------------------------------------------------- parsing and validation

    private Opening toOpening(String genre, OpeningDto dto) {
        if (dto == null || isBlank(dto.title()) || isBlank(dto.premise())
                || dto.outline() == null || dto.outline().size() != 9
                || dto.opening() == null || isBlank(dto.opening().text())) {
            throw new StoryFormatException("The opening was incomplete.");
        }
        Section begin = StoryPlan.assemble(StoryPlan.OPENING_ID, dto.opening().text().strip(),
                toChoices(dto.opening().options(), level("Medium").maxLoss()));
        Adventure adventure = new Adventure(dto.title().strip(), genre, List.of(begin));
        return new Opening(adventure, dto.premise().strip(), List.copyOf(dto.outline()));
    }

    private List<Section> toSections(List<Integer> ids, WaveDto dto, int maxLoss) {
        if (dto == null || dto.sections() == null) throw new StoryFormatException("No sections returned.");
        Map<Integer, SectionDto> byId = new HashMap<>();
        for (SectionDto section : dto.sections()) {
            if (section != null) byId.put(section.id(), section);
        }
        List<Section> result = new ArrayList<>();
        for (int id : ids) {
            SectionDto section = byId.get(id);
            if (section == null || isBlank(section.text())) throw new StoryFormatException("Section " + id + " is missing.");
            result.add(StoryPlan.assemble(id, section.text().strip(), toChoices(section.options(), maxLoss)));
        }
        return result;
    }

    private static List<Choice> toChoices(List<ChoiceDto> choices, int maxLoss) {
        if (choices == null) return List.of();
        List<Choice> result = new ArrayList<>();
        for (ChoiceDto choice : choices) {
            if (choice == null) continue;
            // Losses are capped per difficulty so one odd model value cannot distort the level.
            Integer change = choice.healthChange() == null ? null : Math.max(-maxLoss, choice.healthChange());
            result.add(new Choice(choice.description(), choice.consequenceText(), change, null));
        }
        return result;
    }

    private <T> T parse(String content, Class<T> type) {
        try {
            return objectMapper.readValue(content, type);
        } catch (Exception exception) {
            throw new StoryFormatException("OpenAI returned malformed story JSON.", exception);
        }
    }

    private static boolean isBlank(String value) { return value == null || value.isBlank(); }

    // ---------------------------------------------------------------- HTTP, retries, logging

    private <T> T generate(Call<T> call) {
        if (config.apiKey() == null || config.apiKey().isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "OpenAI API key is not configured. Set the OPENAI_API_KEY environment variable and restart the app.");
        }
        RuntimeException last = null;
        for (int attempt = 0; attempt <= config.maxRetries(); attempt++) {
            if (attempt > 0) pause(attempt);
            long started = System.nanoTime();
            try {
                Map<?, ?> response = send(call);
                recordUsage(call.model(), response);   // tokens are billed even when the story turns out unusable
                String content = extractOutputText(response);
                if (content == null || content.isBlank()) throw new StoryFormatException("OpenAI returned an empty story.");
                T result = call.parser().apply(content);
                log.info("OpenAI {} [{}] took {} ms (attempt {}), usage={}", call.label(), call.model(),
                        (System.nanoTime() - started) / 1_000_000, attempt + 1, response.get("usage"));
                return result;
            } catch (RestClientResponseException exception) {
                if (!isTransient(exception) || attempt == config.maxRetries()) throw httpError(exception);
                log.warn("OpenAI {} failed with HTTP {}, retrying", call.label(), exception.getStatusCode().value());
                last = exception;
            } catch (ResourceAccessException | StoryFormatException exception) {
                log.warn("OpenAI {} failed ({}), attempt {}", call.label(), exception.getMessage(), attempt + 1);
                last = exception;
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "Could not get a usable story from the OpenAI API. Try again shortly.", last);
    }

    private <T> Map<?, ?> send(Call<T> call) {
        permits.acquireUninterruptibly();
        try {
            return restClient.post().uri("/v1/responses")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + config.apiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "model", call.model(),
                            "instructions", call.instructions(),
                            "input", call.input(),
                            "reasoning", Map.of("effort", "none"),
                            "max_output_tokens", call.maxTokens(),
                            "store", false,
                            "text", Map.of("format", Map.of(
                                    "type", "json_schema",
                                    "name", call.schemaName(),
                                    "strict", true,
                                    "schema", call.schema()))))
                    .retrieve().body(Map.class);
        } finally {
            permits.release();
        }
    }

    private void recordUsage(String model, Map<?, ?> response) {
        if (response == null || !(response.get("usage") instanceof Map<?, ?> used)) return;
        usage.record(model, tokens(used.get("input_tokens")), tokens(used.get("output_tokens")));
    }

    private static long tokens(Object value) { return value instanceof Number number ? number.longValue() : 0; }

    private static boolean isTransient(RestClientResponseException exception) {
        int status = exception.getStatusCode().value();
        return status == 429 || status >= 500;
    }

    private void pause(int attempt) {
        try {
            Thread.sleep(400L * attempt);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Story generation was interrupted.");
        }
    }

    private static ResponseStatusException httpError(RestClientResponseException exception) {
        String message = switch (exception.getStatusCode().value()) {
            case 401 -> "OpenAI rejected the API key. Check OPENAI_API_KEY and restart the app.";
            case 429 -> "OpenAI is rate-limiting requests or the API account has reached its limit. Check the API account and try again.";
            default -> "OpenAI could not generate the story (HTTP " + exception.getStatusCode().value() + "). Try again shortly.";
        };
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, message, exception);
    }

    private static String extractOutputText(Map<?, ?> response) {
        if (response == null || !(response.get("output") instanceof List<?> output)) return null;
        for (Object item : output) {
            if (!(item instanceof Map<?, ?> message) || !"message".equals(message.get("type"))) continue;
            if (!(message.get("content") instanceof List<?> content)) continue;
            for (Object block : content) {
                if (block instanceof Map<?, ?> textBlock && "output_text".equals(textBlock.get("type"))
                        && textBlock.get("text") instanceof String text) return text;
                if (block instanceof Map<?, ?> refusal && "refusal".equals(refusal.get("type"))) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                            "OpenAI could not provide this story. Choose another genre and try again.");
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- JSON schemas
    // Property order matters: the model writes fields in schema order, so LinkedHashMap is used.

    private static Map<String, Object> openingSchema() {
        Map<String, Object> scene = object(props(
                "text", string(),
                "options", array(choiceSchema(), 2, 2)));
        return object(props(
                "title", string(),
                "genre", string(),
                "premise", string(),
                "outline", array(string(), 9, 9),
                "opening", scene));
    }

    private static Map<String, Object> waveSchema(int sectionCount) {
        Map<String, Object> section = object(props(
                "id", Map.of("type", "integer"),
                "text", string(),
                "options", array(choiceSchema(), 0, 2)));
        return object(props("sections", array(section, sectionCount, sectionCount)));
    }

    private static Map<String, Object> choiceSchema() {
        return object(props(
                "description", string(),
                "consequenceText", string(),
                "healthChange", Map.of("type", "integer", "minimum", -10, "maximum", 5)));
    }

    private static Map<String, Object> string() { return Map.of("type", "string"); }

    private static Map<String, Object> array(Map<String, Object> items, int min, int max) {
        return Map.of("type", "array", "items", items, "minItems", min, "maxItems", max);
    }

    private static Map<String, Object> object(Map<String, Object> properties) {
        return Map.of("type", "object", "properties", properties,
                "required", List.copyOf(properties.keySet()), "additionalProperties", false);
    }

    private static Map<String, Object> props(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) map.put((String) keyValues[i], keyValues[i + 1]);
        return map;
    }
}