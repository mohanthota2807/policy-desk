# Deployment and configuration

## Full stack on Windows

The PowerShell launchers expect the following services to be provisioned separately. Keep their data and credentials outside the repository.

| Service | Connection | Required setup |
| --- | --- | --- |
| PostgreSQL with pgvector | 127.0.0.1:55432 | Create database `policy_desk`, enable the `vector` extension and grant role `policy_app` permission to create tables in its schema. Store its password in `%LOCALAPPDATA%\PolicyDeskPG\app.pass`. |
| Redis | 127.0.0.1:56379 | Configure loopback access and authentication. Store the matching password in `%LOCALAPPDATA%\PolicyDeskRedis\app.pass`. |

The launcher expects PostgreSQL binaries in `PolicyDeskPG/pgsql/bin`, a cluster in `PolicyDeskPG/data`, and the Redis executable and `desk.conf` in `PolicyDeskRedis`, all under `%LOCALAPPDATA%`. It starts these services if needed. The tested versions were PostgreSQL 17.7, pgvector 0.8.6 and Redis 8.12.2.

```powershell
.\mvnw.cmd package
.\scripts\Start-PolicyDesk.ps1 -Port 8082
```

Open [Policy Desk](http://127.0.0.1:8082/). For a paid Gemini session run `.\scripts\Start-PolicyDesk.ps1 -Gemini -Port 8083` in another terminal. The masked prompt sets GEMINI_API_KEY for the child process. The UI is identical. Local extraction uses zero prices by default. The cost panel shows the current client's daily ledger, excluding the isolated benchmark. Ask a supported question in Gemini mode to see a generation cost estimate. Without profiles the portable fallback uses local TF-IDF, process memory and a JSON usage ledger. Use both pgvector and redis profiles for the full deployment.

### Gemini configuration

Set `AI_PROVIDER=gemini`, provide `GEMINI_API_KEY` through your environment or secret manager, and set `AI_INPUT_PRICE` and `AI_OUTPUT_PRICE` to the selected model's rates per 1,000 tokens in `AI_CURRENCY`. Both prices must be positive in Gemini mode. `AI_MODEL` defaults to `gemini-3.1-flash-lite`, with `O200K_BASE` used only for preflight estimates. Gemini usageMetadata supplies actual input and total usage. Output includes thinking tokens. Start a new process after changing settings. Gemini mode sends the current question, included history, and retrieved excerpts to the API.

| Environment variable | Default | Effect |
| --- | --- | --- |
| `RAG_MODE` | `optimized` | Choose `optimized` or `baseline` for the application |
| `AI_MAX_INPUT_TOKENS` | 4,000 | Estimated prompt input cap, including instructions, framing, context, and history |
| `AI_MAX_OUTPUT_TOKENS` | 500 | Output ceiling. Gemini uses this limit including thinking. Local extraction also caps output at the longest passage plus eight tokens |
| `AI_TOP_K` / `AI_MAX_CONTEXT_CHUNKS` | 8 / 5 | Candidates retrieved and excerpts kept in optimized mode |
| `AI_MAX_CONTEXT_TOKENS` / `AI_MINIMUM_SCORE` | 900 / 0.20 | Optimized excerpt budget and minimum evidence score |
| `AI_HISTORY_TURNS` / `AI_MAX_HISTORY_TOKENS` | 5 / 1,200 | Optimized history window and history token ceiling |
| `AI_DAILY_TOKENS` / `AI_DAILY_COST` | 10,000 / 0.10 | Daily token and estimated cost ceilings per client IP |
| `AI_INPUT_PRICE` / `AI_OUTPUT_PRICE` / `AI_CURRENCY` | 0 / 0 / USD | Configured rates and currency. Local mode uses zero rates by default |
| `AI_REQUESTS_PER_MINUTE` | 10 | Chat attempts per client IP in a rolling 60-second window |
| GEMINI_EMBEDDING_PRICE | 0.00020 | USD per 1,000 estimated query embedding tokens |

## Live benchmark

Run `.\scripts\Run-LiveBenchmark.ps1` with both services running. It prompts privately for the key, enables pgvector and redis, and runs exactly 20 questions per mode with raised experimental quotas. It can incur charges for indexing, query embeddings and generation. It spaces questions by 13 seconds and retries HTTP 429 once. The script logs question numbers and counts to gemini-semantic-progress.log. A completed replay updates the section below with its pass/fail status. Generation has a 100-second timeout. Transient network and selected server failures are retried at most twice, after 5 and 15 seconds. Retries can incur additional charges. Unconfirmed reservations appear separately. Inspect target/optimization-live.md for the completed comparison if quality assertions fail. An older report can remain on disk after an interrupted run.
