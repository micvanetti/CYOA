package com.adventuregame;

import com.adventuregame.config.AppProperties;
import com.adventuregame.db.GameStore;
import com.adventuregame.model.GameModels.Snapshot;
import com.adventuregame.service.GameService;
import com.adventuregame.service.OpenAiStoryGenerator;
import com.adventuregame.service.OpeningPool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The whole backend with a real Postgres (Docker is needed). Only OpenAI is replaced by a fake generator,
 * and the library folder holds one tiny test book. Requests go through MockMvc.
 */
@Testcontainers
@SpringBootTest(properties = {
        "app.library.directory=src/test/resources/test-library",
        "app.game.opening-pool-size=0",
        "app.rate-limit.enabled=false"})
@AutoConfigureMockMvc
class AdventureApiIT {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired OpeningPool openingPool;
    @Autowired AppProperties props;
    @Autowired GameStore store;
    @MockitoBean OpenAiStoryGenerator generator;

    @BeforeEach
    void fakeTheModel() {
        when(generator.generateOpening(anyString())).thenReturn(TestData.opening());
        when(generator.generateSections(any(), anyList(), anyString()))
                .thenAnswer(invocation -> TestData.generated(invocation.getArgument(1)));
    }

    // ---------------------------------------------------------------- helpers

    private JsonNode send(MockHttpServletRequestBuilder request, String body, int expectedStatus) throws Exception {
        if (body != null) request = request.contentType(MediaType.APPLICATION_JSON).content(body);
        String response = mvc.perform(request).andExpect(status().is(expectedStatus)).andReturn().getResponse().getContentAsString();
        return response.isBlank() ? null : json.readTree(response);
    }

    private JsonNode startBook() throws Exception { return send(post("/api/library/test-book/games"), null, 200); }

    private JsonNode startAiGame() throws Exception { return send(post("/api/games"), "{\"genre\":\"Horror\"}", 200); }

    private JsonNode choose(String id, int index, int expectedStatus) throws Exception {
        return send(post("/api/games/" + id + "/choices"), "{\"choiceIndex\":" + index + "}", expectedStatus);
    }

    private JsonNode difficulty(String id, String level, int expectedStatus) throws Exception {
        return send(post("/api/games/" + id + "/difficulty"), "{\"difficulty\":\"" + level + "\"}", expectedStatus);
    }

    private JsonNode awaitReady(String id) throws Exception {
        long deadline = System.currentTimeMillis() + 8000;
        while (true) {
            JsonNode state = send(get("/api/games/" + id), null, 200);
            if (state.path("storyReady").asBoolean()) return state;
            if (System.currentTimeMillis() > deadline) throw new AssertionError("The story was not ready in time: " + state);
            Thread.sleep(50);
        }
    }

    /** An AI game that is ready to play, started at the given level. */
    private String readyGame(String level) throws Exception {
        String id = startAiGame().path("gameId").asString();
        difficulty(id, level, 200);
        awaitReady(id);
        return id;
    }

    // ---------------------------------------------------------------- health and admin

    @Test
    void healthIsUpWhileTheDatabaseIsReachable() throws Exception {
        JsonNode health = send(get("/actuator/health"), null, 200);

        assertThat(health.path("status").asString()).isEqualTo("UP");
    }

    // ---------------------------------------------------------------- the library

    @Test
    void theLibraryListsTheTestBookWithItsRating() throws Exception {
        JsonNode books = send(get("/api/library"), null, 200);

        assertThat(books).hasSize(1);
        JsonNode book = books.get(0);
        assertThat(book.path("id").asString()).isEqualTo("test-book");
        assertThat(book.path("title").asString()).isEqualTo("The Tiny Test Book");
        assertThat(book.path("genre").asString()).isEqualTo("Adventure");
        assertThat(book.path("description").asString()).contains("integration tests");
        assertThat(book.path("difficulty").asString()).isEqualTo("Medium");
        assertThat(book.path("sections").asInt()).isEqualTo(5);
    }

    @Test
    void aLibraryBookCanBePlayedToVictory() throws Exception {
        JsonNode game = startBook();
        String id = game.path("gameId").asString();
        assertThat(game.path("library").asBoolean()).isTrue();
        assertThat(game.path("storyReady").asBoolean()).isTrue();
        assertThat(game.path("health").asInt()).isEqualTo(10);

        choose(id, 0, 200);                                   // the bridge
        JsonNode end = choose(id, 0, 200);                    // cross carefully

        assertThat(end.path("currentSectionId").asInt()).isEqualTo(4);
        assertThat(end.path("finished").asBoolean()).isTrue();
        assertThat(end.path("victory").asBoolean()).isTrue();
        choose(id, 0, 409);                                   // the game is over
    }

    // ---------------------------------------------------------------- generated stories

    @Test
    void theRestOfTheStoryIsWrittenAtTheChosenDifficultyAndThenPlayedToVictory() throws Exception {
        JsonNode game = startAiGame();
        String id = game.path("gameId").asString();
        assertThat(game.path("difficulty").isNull()).isTrue();
        assertThat(game.path("storyGenerating").asBoolean()).isFalse();
        choose(id, 0, 409);                                   // no difficulty yet

        JsonNode chosen = difficulty(id, "Hard", 200);
        assertThat(chosen.path("difficulty").asString()).isEqualTo("Hard");
        difficulty(id, "Easy", 409);                          // only once

        JsonNode ready = awaitReady(id);
        assertThat(ready.path("adventure").path("sections")).hasSize(10);
        assertThat(ready.path("storyError").isNull()).isTrue();
        verify(generator, timeout(3000).times(3)).generateSections(any(), anyList(), eq("Hard"));

        choose(id, 0, 200);                                   // 1 -> 2
        choose(id, 0, 200);                                   // 2 -> 4
        choose(id, 0, 200);                                   // 4 -> 7
        JsonNode end = choose(id, 0, 200);                    // 7 -> 9, the victory
        assertThat(end.path("currentSectionId").asInt()).isEqualTo(9);
        assertThat(end.path("victory").asBoolean()).isTrue();
    }

    @Test
    void badRequestsAreRejected() throws Exception {
        send(post("/api/games"), "{\"genre\":\"Western\"}", 400);
        send(get("/api/games/unknown"), null, 404);
        String id = startAiGame().path("gameId").asString();
        difficulty(id, "Impossible", 400);
        choose(id, 99, 409);                                  // the difficulty check comes first
    }

    @Test
    void aClosedGameIsGoneEvenFromTheDatabase() throws Exception {
        String id = startAiGame().path("gameId").asString();

        send(delete("/api/games/" + id), null, 200);

        send(get("/api/games/" + id), null, 404);
        assertThat(store.loadGame(id, Duration.ofMinutes(5))).isNull();
    }

    // ---------------------------------------------------------------- resume codes

    @Test
    void aResumeCodeContinuesTheGameAsANewGame() throws Exception {
        String id = readyGame("Hard");
        choose(id, 0, 200);                                   // now at section 2

        String code = send(post("/api/games/" + id + "/resume-code"), null, 200).path("code").asString();
        assertThat(code).matches("[0-9A-HJKMNP-TV-Z]{8}");

        String typed = code.substring(0, 4).toLowerCase() + " - " + code.substring(4).toLowerCase();
        JsonNode resumed = send(post("/api/games/resume"), "{\"code\":\"" + typed + "\"}", 200);
        String newId = resumed.path("gameId").asString();
        assertThat(newId).isNotEqualTo(id);
        assertThat(resumed.path("currentSectionId").asInt()).isEqualTo(2);
        assertThat(resumed.path("difficulty").asString()).isEqualTo("Hard");
        assertThat(resumed.path("storyReady").asBoolean()).isTrue();

        assertThat(choose(newId, 0, 200).path("currentSectionId").asInt()).isEqualTo(4);   // the new game moves on
        assertThat(send(get("/api/games/" + id), null, 200).path("currentSectionId").asInt()).isEqualTo(2);   // the old one does not
        send(post("/api/games/resume"), "{\"code\":\"" + code + "\"}", 200);                // the code works again
    }

    @Test
    void aCodeCannotBeCreatedBeforeTheStoryIsReady() throws Exception {
        String id = startAiGame().path("gameId").asString();

        send(post("/api/games/" + id + "/resume-code"), null, 409);
    }

    // ---------------------------------------------------------------- restart

    @Test
    void aGameSurvivesARestartOfTheBackend() throws Exception {
        String id = readyGame("Medium");
        choose(id, 0, 200);                                   // at section 2
        awaitAutosave(id, 2);

        // a new service stands in for the restarted process: it has no games in memory, only the database
        GameService restarted = new GameService(openingPool, generator, props, store);

        var state = restarted.get(id);
        assertThat(state.currentSectionId()).isEqualTo(2);
        assertThat(state.difficulty()).isEqualTo("Medium");
        assertThat(state.storyReady()).isTrue();
        assertThat(restarted.choose(id, 0).currentSectionId()).isEqualTo(4);
    }

    private void awaitAutosave(String id, int sectionId) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (true) {
            Snapshot saved = store.loadGame(id, Duration.ofMinutes(5));
            if (saved != null && saved.currentSectionId() == sectionId && saved.storyReady()) return;
            if (System.currentTimeMillis() > deadline) throw new AssertionError("The game was not autosaved: " + saved);
            Thread.sleep(50);
        }
    }
}
