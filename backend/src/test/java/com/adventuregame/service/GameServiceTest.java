package com.adventuregame.service;

import com.adventuregame.TestData;
import com.adventuregame.db.GameStore;
import com.adventuregame.util.ResumeCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;

import static com.adventuregame.model.GameModels.GameState;
import static com.adventuregame.model.GameModels.Snapshot;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GameServiceTest {
    @Mock OpeningPool openings;
    @Mock OpenAiStoryGenerator generator;
    @Mock GameStore store;
    private GameService service;

    @BeforeEach
    void setUp() {
        service = new GameService(openings, generator, TestData.props("library"), store);
    }

    @AfterEach
    void tearDown() { service.shutdown(); }

    private static void assertStatus(Runnable action, HttpStatus status) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
                exception -> assertThat(exception.getStatusCode().value()).isEqualTo(status.value()));
    }

    private GameState startAiGame() {
        when(openings.take("Horror")).thenReturn(TestData.opening());
        return service.start("Horror");
    }

    private GameState awaitReady(String id) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        GameState state = service.get(id);
        while (!state.storyReady() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
            state = service.get(id);
        }
        return state;
    }

    // ---------------------------------------------------------------- starting an AI game

    @Test
    void choosingADifficultyWritesTheRestOfTheStoryAtThatLevel() throws Exception {
        when(generator.generateSections(any(), anyList(), eq("Hard"))).thenAnswer(invocation -> {
            Thread.sleep(150);                      // the model takes a moment, so the first reply still says "generating"
            return TestData.generated(invocation.getArgument(1));
        });
        GameState started = startAiGame();

        GameState state = service.chooseDifficulty(started.gameId(), "Hard");

        assertThat(state.difficulty()).isEqualTo("Hard");
        assertThat(state.storyGenerating()).isTrue();
        GameState ready = awaitReady(started.gameId());
        assertThat(ready.storyReady()).isTrue();
        assertThat(ready.storyGenerating()).isFalse();
        assertThat(ready.storyError()).isNull();
        assertThat(ready.adventure().sections()).hasSize(10);
        verify(generator).generateSections(any(), eq(List.of(2, 3)), eq("Hard"));
        verify(generator).generateSections(any(), eq(List.of(4, 5, 6)), eq("Hard"));
        verify(generator).generateSections(any(), eq(List.of(7, 8, 9, 10)), eq("Hard"));
    }

    @Test
    void aFailedWaveLeavesAnErrorAndRetryGeneratesOnlyWhatIsMissing() throws Exception {
        when(generator.generateSections(any(), eq(List.of(7, 8, 9, 10)), eq("Medium")))
                .thenThrow(new IllegalStateException("model failed")).thenReturn(TestData.generated(List.of(7, 8, 9, 10)));
        when(generator.generateSections(any(), eq(List.of(2, 3)), eq("Medium"))).thenReturn(TestData.generated(List.of(2, 3)));
        when(generator.generateSections(any(), eq(List.of(4, 5, 6)), eq("Medium"))).thenReturn(TestData.generated(List.of(4, 5, 6)));
        GameState started = startAiGame();
        service.chooseDifficulty(started.gameId(), "Medium");

        GameState failed = service.get(started.gameId());
        long deadline = System.currentTimeMillis() + 5000;
        while (failed.storyGenerating() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
            failed = service.get(started.gameId());
        }
        assertThat(failed.storyReady()).isFalse();
        assertThat(failed.storyError()).isNotBlank();

        service.retryGeneration(started.gameId());
        assertThat(awaitReady(started.gameId()).storyReady()).isTrue();
        verify(generator, times(1)).generateSections(any(), eq(List.of(2, 3)), anyString());   // not written again
    }

    // ---------------------------------------------------------------- playing

    @Test
    void healingNeverGoesAboveTenHealth() {
        GameState game = service.startBook(TestData.deadlyBook(), 1);

        GameState state = service.choose(game.gameId(), 0);      // heal +5

        assertThat(state.health()).isEqualTo(10);
        assertThat(state.currentSectionId()).isEqualTo(2);
        assertThat(state.finished()).isFalse();
    }

    @Test
    void losingAllHealthEndsTheGame() {
        GameState game = service.startBook(TestData.deadlyBook(), 1);

        GameState state = service.choose(game.gameId(), 1);      // leap -10

        assertThat(state.dead()).isTrue();
        assertThat(state.finished()).isTrue();
        assertThat(state.victory()).isFalse();
        assertThat(state.health()).isZero();
        assertThat(state.lastHealthChange()).isEqualTo(-10);
        assertThat(state.lastConsequence()).isEqualTo("Ouch.");
    }

    @Test
    void healthLossIsAppliedToTheNextSection() {
        GameState game = service.startBook(TestData.tinyBook(), 1);

        GameState state = service.choose(game.gameId(), 1);      // swim: -3

        assertThat(state.health()).isEqualTo(7);
        assertThat(state.currentSectionId()).isEqualTo(3);
        assertThat(state.lastHealthChange()).isEqualTo(-3);
    }

    // ---------------------------------------------------------------- autosave and recovery

    @Test
    void everyChangeIsAutosaved() {
        GameState game = service.startBook(TestData.tinyBook(), 1);
        service.choose(game.gameId(), 0);

        ArgumentCaptor<Snapshot> saved = ArgumentCaptor.forClass(Snapshot.class);
        verify(store, timeout(2000).atLeast(2)).saveGame(saved.capture());
        assertThat(saved.getAllValues()).extracting(Snapshot::currentSectionId).contains(1, 2);
    }

    @Test
    void aGameThatIsNotInMemoryIsReloadedFromItsAutosave() {
        when(store.loadGame(eq("abc"), any(Duration.class))).thenReturn(TestData.snapshot("abc", 5, 7));

        GameState state = service.get("abc");

        assertThat(state.gameId()).isEqualTo("abc");
        assertThat(state.health()).isEqualTo(7);
        assertThat(state.currentSectionId()).isEqualTo(2);
        assertThat(state.revision()).isEqualTo(6);                 // newer than anything the old process sent
        service.get("abc");
        verify(store, times(1)).loadGame(eq("abc"), any(Duration.class));   // now it lives in memory again
    }

    // ---------------------------------------------------------------- resume codes

    @Test
    void aResumeCodeStoresTheGameBehindAHashOfTheCode() {
        GameState game = service.startBook(TestData.tinyBook(), 1);
        service.choose(game.gameId(), 1);

        String code = service.createResumeCode(game.gameId());

        assertThat(code).matches("[0-9A-HJKMNP-TV-Z]{8}");
        ArgumentCaptor<Snapshot> stored = ArgumentCaptor.forClass(Snapshot.class);
        verify(store).putSave(eq(ResumeCode.hash(code)), eq(game.gameId()), stored.capture());
        assertThat(stored.getValue().health()).isEqualTo(7);
        assertThat(stored.getValue().currentSectionId()).isEqualTo(3);
    }

    @Test
    void aCodeThatIsAlreadyTakenIsReplacedByAnotherOne() {
        GameState game = service.startBook(TestData.tinyBook(), 1);
        doThrow(new DuplicateKeyException("taken")).doNothing().when(store).putSave(anyString(), anyString(), any());

        String code = service.createResumeCode(game.gameId());

        ArgumentCaptor<String> hashes = ArgumentCaptor.forClass(String.class);
        verify(store, times(2)).putSave(hashes.capture(), eq(game.gameId()), any());
        assertThat(hashes.getAllValues().getLast()).isEqualTo(ResumeCode.hash(code));
        assertThat(hashes.getAllValues().getFirst()).isNotEqualTo(hashes.getAllValues().getLast());
    }

    @Test
    void resumingStartsANewGameFromTheStoredPosition() {
        when(store.findSave(eq(ResumeCode.hash("K7Q2M9XD")), any(Duration.class))).thenReturn(TestData.snapshot("old-id", 4, 6));

        GameState state = service.resume("k7q2-m9xd");

        assertThat(state.gameId()).isNotEqualTo("old-id");
        assertThat(state.health()).isEqualTo(6);
        assertThat(state.currentSectionId()).isEqualTo(2);
        assertThat(service.get(state.gameId()).health()).isEqualTo(6);
    }

}
