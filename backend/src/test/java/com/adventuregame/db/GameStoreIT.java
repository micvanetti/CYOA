package com.adventuregame.db;

import com.adventuregame.TestData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

import static com.adventuregame.model.GameModels.Snapshot;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** GameStore against a real Postgres (Docker is needed). It uses the same schema.sql as the app. */
@Testcontainers
class GameStoreIT {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17");

    static JdbcClient db;
    GameStore store;

    @BeforeAll
    static void createSchema() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        db = JdbcClient.create(dataSource);
    }

    @BeforeEach
    void emptyTables() {
        db.sql("TRUNCATE games, saves").update();
        store = new GameStore(db, JsonMapper.builder().build());
    }

    private void age(String table, String column, String where, String interval) {
        db.sql("UPDATE " + table + " SET " + column + " = now() - interval '" + interval + "' WHERE " + where).update();
    }

    // ---------------------------------------------------------------- autosave

    @Test
    void aSavedGameComesBackExactly() {
        Snapshot snapshot = TestData.snapshot("g1", 3, 8);

        store.saveGame(snapshot);

        assertThat(store.loadGame("g1", Duration.ofMinutes(30))).isEqualTo(snapshot);
    }

    @Test
    void aSlowOlderSaveCannotOverwriteANewerOne() {
        store.saveGame(TestData.snapshot("g1", 5, 4));
        store.saveGame(TestData.snapshot("g1", 3, 9));       // arrives late

        Snapshot loaded = store.loadGame("g1", Duration.ofMinutes(30));
        assertThat(loaded.revision()).isEqualTo(5);
        assertThat(loaded.health()).isEqualTo(4);
    }

    @Test
    void aGameThatWasIdleForTooLongIsNotLoaded() {
        store.saveGame(TestData.snapshot("g1", 1, 8));
        age("games", "updated_at", "id = 'g1'", "2 hours");

        assertThat(store.loadGame("g1", Duration.ofMinutes(30))).isNull();
        assertThat(store.loadGame("g1", Duration.ofHours(3))).isNotNull();
    }

    // ---------------------------------------------------------------- resume codes

    @Test
    void aGameStoredBehindACodeCanBeFound() {
        Snapshot snapshot = TestData.snapshot("g1", 2, 6);

        store.putSave("hash-1", "g1", snapshot);

        assertThat(store.findSave("hash-1", Duration.ofDays(90))).isEqualTo(snapshot);
        assertThat(store.findSave("other-hash", Duration.ofDays(90))).isNull();
    }

    @Test
    void aNewCodeForTheSameGameReplacesTheOldCode() {
        store.putSave("old-hash", "g1", TestData.snapshot("g1", 2, 6));
        store.putSave("new-hash", "g1", TestData.snapshot("g1", 3, 5));

        assertThat(store.findSave("old-hash", Duration.ofDays(90))).isNull();
        assertThat(store.findSave("new-hash", Duration.ofDays(90)).health()).isEqualTo(5);
    }

    @Test
    void aCodeThatWasNotUsedForTooLongHasExpired() {
        store.putSave("hash-1", "g1", TestData.snapshot("g1", 1, 6));
        age("saves", "last_used_at", "code_hash = 'hash-1'", "100 days");

        assertThat(store.findSave("hash-1", Duration.ofDays(90))).isNull();
    }

    // ---------------------------------------------------------------- housekeeping

}
