-- Version 1 of the database. Flyway runs each V<number>__*.sql file once, in order, and remembers it.
-- Never edit a migration that has been released: add V2__what_changed.sql instead.
-- Every statement here is safe to repeat, because a database created before Flyway already has these tables.

CREATE TABLE IF NOT EXISTS games (
    id         text PRIMARY KEY,
    state      jsonb       NOT NULL,
    revision   integer     NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS saves (
    code_hash    text PRIMARY KEY,
    game_id      text        NOT NULL,
    data         jsonb       NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    last_used_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS saves_game_id ON saves (game_id);

-- OpenAI usage per day and model; the cost is worked out from the token counts when the report is read.
CREATE TABLE IF NOT EXISTS api_usage (
    day           date   NOT NULL,
    model         text   NOT NULL,
    calls         bigint NOT NULL DEFAULT 0,
    input_tokens  bigint NOT NULL DEFAULT 0,
    output_tokens bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (day, model)
);
