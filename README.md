# Genre Adventure Game

A standalone Angular and Spring Boot game. Choose one of eight genres, then one of four difficulty levels; the backend asks the OpenAI API to write a branching story. The difficulty screen appears straight away while the opening page is prepared, and the rest of the story is written in the background while you read. Health starts at 10; reaching zero ends the game.

Live games are kept in server memory and autosaved to Postgres; they are removed after 30 idle minutes (`app.game.session-ttl`) and reloading the page keeps your game. "Save progress" gives an 8-character resume code and "Insert resume code" continues that game on any device.

## Library

Ready-made books are `.json` files in `backend/library/`. The folder is re-read automatically, so adding a file needs no restart. There is no upload page: whoever can write to the folder is the admin. Library books have no difficulty choice and play exactly as written.

A book looks like `backend/library/crystal-caverns.json`: a `title`, an optional `author`, `description` and `genre`, and `sections` with an `id`, `text`, `type` (`BEGIN`, `NODE` or `END`) and `options`. Each option has a `description`, a `gotoId` and an optional `consequence` (`LOSE_HEALTH` or `GAIN_HEALTH`, a `value` and a `text`). An `END` section is a win unless it has `"outcome": "ENDING"`. Invalid files are skipped and the reason is written to the backend log.

A book's `genre` and `description` come from its file. A book without a `genre` is listed under "Library", and one without a `description` shows none.

## Set up the OpenAI API key

Create an API key in your OpenAI API account and put it in a `.env` file in the project root (next to `run-app.ps1`):

```powershell
OPENAI_API_KEY=your-api-key
```

The launcher loads the key into the backend process environment. The app uses the `gpt-6-luna` model by default. Keep `.env` private and do not commit or share it.

## Database, autosave and resume codes

Live games are autosaved to Postgres, so a restarted backend reloads a game when its page next asks for it.
`docker compose up -d db` starts a local Postgres (`run-app.ps1` does this for you). Override with
`DB_URL`, `DB_USER` and `DB_PASSWORD`. Tables are created at start (`schema.sql`).

"Save progress" in a game gives a random 8-character code (only its hash is stored). Enter it via "Insert resume code"
to continue on any device, no account needed. A code expires 90 days after it was last used
(`app.game.saved-game-ttl`). Run a single backend instance: sessions and live updates are kept in memory.

## Run both parts

From the project directory, run:

```powershell
.\run-app.ps1
```

The script opens separate PowerShell windows for Spring Boot and Angular and opens http://localhost:4201. The backend uses port 8081. You can also start them separately:

```powershell
cd .\backend
mvn spring-boot:run
```

```powershell
cd .\frontend
npm install
npm start
```

The OpenAI API needs internet access and an API account with access to the selected model. If the key is missing or rejected, or the account has reached its request limit, the app displays an error message.

## Rate limit, cost report, health check and Docker

- **Rate limit.** Starting a generated story, choosing its difficulty and retrying generation are the requests that call OpenAI. Each client address gets `app.rate-limit.per-client` of them per `window` (default 20 per hour; a game uses 2), and everyone together gets `global` (default 300). Over the limit the API answers `429` with a `Retry-After` header. Behind a load balancer set `FORWARD_HEADERS_STRATEGY=framework`, otherwise every player looks like the balancer.
- **Cost report.** Every OpenAI response's token counts are added to the `api_usage` table (per day and model). Put `ADMIN_TOKEN=your-token` in the project-root `.env` file (next to `OPENAI_API_KEY`; `run-app.ps1` and `docker compose` both read it), put the prices from your OpenAI pricing page under `app.usage.prices` in `application.yml`, then open `http://localhost:8081/admin.html` (on the backend's own port, not the Angular one), enter the token and pick a period. The page calls `GET /api/admin/usage?days=30` with the header `X-Admin-Token`, which you can also call yourself. Without a token the endpoint answers 404; without a price the report shows tokens only.
- **Health.** `GET /actuator/health` is `UP` only while the database answers (`/actuator/health/liveness` and `/readiness` also exist). Nothing else from actuator is exposed.
- **Docker.** `docker build -t adventure-backend backend`, or `docker compose --profile app up --build` to run the database and the backend together (set `OPENAI_API_KEY` first).
- **Tests.** `mvn test` runs the unit tests, `mvn verify` also runs the `*IT` tests (Docker Desktop must be running).
