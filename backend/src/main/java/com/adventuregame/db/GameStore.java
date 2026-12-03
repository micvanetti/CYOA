package com.adventuregame.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static com.adventuregame.model.GameModels.Snapshot;

/**
 * Postgres storage, in two tables (see db/migration):
 *  - games: an autosave of every live game, so a restarted backend can carry on where it left off.
 *  - saves: games the player stored behind a resume code. Only a hash of the code is kept.
 * Plain SQL through JdbcClient. Autosave never throws: a database problem must not stop the game.
 */
@Component
public class GameStore {
    private static final Logger log = LoggerFactory.getLogger(GameStore.class);

    private final JdbcClient db;
    private final ObjectMapper json;

    public GameStore(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    // ---------------------------------------------------------------- autosave of live games

    /** The revision check keeps a slow, older write from replacing a newer one. */
    public void saveGame(Snapshot snapshot) {
        try {
            db.sql("""
                    INSERT INTO games (id, state, revision, updated_at)
                    VALUES (:id, CAST(:state AS jsonb), :revision, now())
                    ON CONFLICT (id) DO UPDATE
                    SET state = EXCLUDED.state, revision = EXCLUDED.revision, updated_at = now()
                    WHERE games.revision <= EXCLUDED.revision""")
                    .param("id", snapshot.id()).param("state", json.writeValueAsString(snapshot))
                    .param("revision", snapshot.revision()).update();
        } catch (Exception exception) {
            log.warn("Could not autosave game {}: {}", snapshot.id(), exception.getMessage());
        }
    }

    /** The saved game, or null when there is none or it has been idle longer than maxIdle. */
    public Snapshot loadGame(String id, Duration maxIdle) {
        try {
            return db.sql("SELECT CAST(state AS text) FROM games WHERE id = :id AND updated_at > :cutoff")
                    .param("id", id).param("cutoff", cutoff(maxIdle)).query(String.class).optional()
                    .map(text -> json.readValue(text, Snapshot.class)).orElse(null);
        } catch (Exception exception) {
            log.warn("Could not load game {}: {}", id, exception.getMessage());
            return null;
        }
    }

    public void deleteGame(String id) {
        try {
            db.sql("DELETE FROM games WHERE id = :id").param("id", id).update();
        } catch (Exception exception) {
            log.warn("Could not delete game {}: {}", id, exception.getMessage());
        }
    }

    // ---------------------------------------------------------------- resume codes (these may throw)

    /** A game has at most one resume code: asking again replaces the earlier one. */
    public void putSave(String codeHash, String gameId, Snapshot snapshot) {
        db.sql("DELETE FROM saves WHERE game_id = :game").param("game", gameId).update();
        db.sql("INSERT INTO saves (code_hash, game_id, data) VALUES (:hash, :game, CAST(:data AS jsonb))")
                .param("hash", codeHash).param("game", gameId).param("data", json.writeValueAsString(snapshot)).update();
    }

    public long countSaves() {
        return db.sql("SELECT count(*) FROM saves").query(Long.class).single();
    }

    /** Looks a save up and marks it as used, which restarts its expiry time. */
    public Snapshot findSave(String codeHash, Duration maxIdle) {
        return db.sql("""
                        UPDATE saves SET last_used_at = now()
                        WHERE code_hash = :hash AND last_used_at > :cutoff
                        RETURNING CAST(data AS text)""")
                .param("hash", codeHash).param("cutoff", cutoff(maxIdle)).query(String.class).optional()
                .map(text -> json.readValue(text, Snapshot.class)).orElse(null);
    }

    // ---------------------------------------------------------------- housekeeping

    public void purge(Duration gameIdle, Duration saveIdle) {
        try {
            db.sql("DELETE FROM games WHERE updated_at < :cutoff").param("cutoff", cutoff(gameIdle)).update();
            db.sql("DELETE FROM saves WHERE last_used_at < :cutoff").param("cutoff", cutoff(saveIdle)).update();
        } catch (Exception exception) {
            log.warn("Could not clean up old games: {}", exception.getMessage());
        }
    }

    private static OffsetDateTime cutoff(Duration age) {
        return OffsetDateTime.now(ZoneOffset.UTC).minus(age);
    }
}
