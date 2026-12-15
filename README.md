# Policy Desk

Policy Desk is a Java 17 and Spring Boot 3 chatbot for the seven fictional company policies supplied with the assignment. Ask follow-up questions, see the source filenames for each answer, and track token usage and estimated cost. The local provider runs without credentials or API calls. Set the provider to Gemini to use an LLM to produce a verbatim policy answer.

**Live evaluation** ? Both modes passed 20/20 answer and citation checks. Optimized retrieval reduced total tokens by **34.91%** and estimated cost by **30.21%** in the [Gemini replay](#live-gemini-and-pgvector-results).

## Architecture

![Policy Desk architecture showing startup indexing, hybrid retrieval, Redis guardrails and verified Gemini answers](docs/architecture.svg)

[Open the full-size architecture diagram](docs/architecture.svg)

The diagram follows a Gemini request in optimized mode. The local provider uses TF-IDF and extracts the best qualifying passage directly. Both paths use the same request limits, evidence checks and usage reporting.

## Quick start

With JDK 17 or newer on your PATH, run the following from the repository root. The Maven wrapper downloads dependencies on first use.

```sh
sh mvnw verify
java -jar target/policy-chat-1.0.0.jar
```

On Windows use `.\mvnw.cmd verify` for the build. Open [localhost:8080](http://127.0.0.1:8080/). The default profile works without a key, Redis or PostgreSQL. Press Enter to send or Shift+Enter for a new line.

## Full stack on Windows

The PowerShell launchers expect the following services to be provisioned separately. Keep their data and credentials outside the repository.

| Service | Connection | Required setup |
| --- | --- | --- |
| PostgreSQL with pgvector | 127.0.0.1:55432 | Create database `policy_desk`, enable the `vector` extension and grant role `policy_app` permission to create tables in its schema. Store its password in `%LOCALAPPDATA%\PolicyDeskPG\app.pass`. |
| Redis | 127.0.0.1:56379 | Configure loopback access and authentication. Store the matching password in `%LOCALAPPDATA%\PolicyDeskRedis\app.pass`. |

The launcher expects PostgreSQL binaries in `PolicyDeskPG/pgsql/bin`, a cluster in `PolicyDeskPG/data`, and the Redis executable and `desk.conf` in `PolicyDeskRedis`, all under `%LOCALAPPDATA%`. It starts these services if needed. The tested versions were PostgreSQL 17.7, pgvector 0.8.6 and Redis 8.12.2.

```powershell
.\mvnw.cmd package
.\Start-PolicyDesk.ps1 -Port 8082
```

Open [Policy Desk](http://127.0.0.1:8082/). For a paid Gemini session run `.\Start-PolicyDesk.ps1 -Gemini -Port 8083` in another terminal. The masked prompt sets GEMINI_API_KEY for the child process. The UI is identical. Local extraction uses zero prices by default. The cost panel shows the current client's daily ledger, excluding the isolated benchmark. Ask a supported question in Gemini mode to see a generation cost estimate. Without profiles the portable fallback uses local TF-IDF, process memory and a JSON usage ledger. Use both pgvector and redis profiles for the full deployment.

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

## Retrieval and guardrails

**Retrieval.** With AI_PROVIDER=gemini, the first load sends the seven fictional documents as 33 separate passages to [Gemini Embedding 2](https://ai.google.dev/gemini-api/docs/embeddings). PostgreSQL stores 768-dimensional vectors in policy_chunks. A revision includes the corpus, embedding model and dimension. Unchanged revisions reuse stored vectors. Changed revisions reindex the corpus. Local mode uses a separate TF-IDF revision. The lexical qualifier check can stop unsupported requests before any external call. Gemini search uses exact pgvector cosine similarity with a 0.20 semantic floor and blends 45% semantic and 55% lexical scores. This conservative gate can miss synonyms.

**Grounding.** If no qualifying passage fits, the server returns "I could not find that information in the available knowledge base." The system prompt treats history and excerpts as untrusted and permits a verbatim passage or refusal. Only an exact match to qualifying evidence receives a filename. The server rejects arbitrary generated text. The check limits fabrication but cannot guarantee relevance for every ambiguous question.

**Memory.** Redis stores up to 40 exchanges per conversation for two hours of inactivity. Optimized mode retains at most five recent exchanges. It extracts up to four distinct verified facts from earlier turns with their policy names, keeping the original quantities and exceptions. It excludes unsupported answers and older user text. This extractive summary needs no additional model call. Its 180-token allocation shares the 1,200-token history allowance with recent exchanges.

**Caps.** Both modes enforce five passages, 900 context tokens, 1,200 history tokens, 4,000 input tokens and 500 output tokens. Exact matches and passages with Jaccard overlap of 80% or more are deduplicated. Baseline considers 30 candidates and up to 40 historical turns within those caps. Optimized considers eight candidates and filters low scores before prompt construction. Components use local tokenizer estimates. Gemini countTokens checks the complete generation request before generation, rejecting a prompt that still exceeds the limit. The provider reports actual generation input and total including thinking.

**Rate and spend.** Bucket4j has capacity ten with a one-minute refill. A Redis rolling window also limits each IP to ten accepted attempts in any 60 seconds across processes. A per-IP Redis lock serializes updates. Redis stores rate timestamps for one minute and UTC day counters for two days. Conversations and usage share the same namespace across application instances. Use a separate namespace for independent deployments. Clients sharing an IP share limits. The test namespace is isolated. A failed Redis dependency prevents normal request handling.

The ledger charges a query embedding estimate before dispatch, even on a failed embedding attempt. It reserves the measured generation input plus the output ceiling before generation and reconciles actual usage afterward. Interrupted reservations are treated as unconfirmed spend. Exceeding 10,000 daily tokens or USD 0.10 blocks generation and increments budgetBlocked. The usage endpoint includes embeddingTokens as a subset of input. One-time corpus indexing is a deployment cost, excluded from per-user totals. [Google pricing](https://ai.google.dev/gemini-api/docs/pricing) provides nominal rates. Discounts and free tiers may affect actual charges.

**Input and credentials.** Blank or over-4,000-character messages fail validation. Never put keys into source control. The Gemini key comes from the environment and travels in an HTTP header. Provider errors omit raw responses. The local database services use loopback and password files outside the repository. Redis persists conversational content on disk, so use a private machine and protect its data folder.

## Live benchmark

Run `.\Run-LiveBenchmark.ps1` with both services running. It prompts privately for the key, enables pgvector and redis, and runs exactly 20 questions per mode with raised experimental quotas. It can incur charges for indexing, query embeddings and generation. It spaces questions by 13 seconds and retries HTTP 429 once. The script logs question numbers and counts to gemini-semantic-progress.log. A completed replay updates the section below with its pass/fail status. Generation has a 100-second timeout. Transient network and selected server failures are retried at most twice, after 5 and 15 seconds. Retries can incur additional charges. Unconfirmed reservations appear separately. Inspect target/optimization-live.md for the completed comparison if quality assertions fail. An older report can remain on disk after an interrupted run.

<!-- live-start -->
## Live Gemini and pgvector results

Model gemini-3.1-flash-lite, 2026-12-16. Gemini generation counts include thinking. Input and estimated cost include estimated query embedding tokens. One-time indexing and unconfirmed reservations are excluded. Both modes passed all assertions.

Provider mode: GEMINI. Both modes replay the same 20 turns in a fresh conversation.
Prices (USD per 1,000 tokens): 0.00025 input and 0.00150 output.
Averages include all chat requests, including refusals that skip the model.

| Metric | Baseline | Optimized |
| --- | ---: | ---: |
| Generation attempts | 17 | 17 |
| Failed generation attempts | 0 | 0 |
| Unconfirmed tokens reserved | 0 | 0 |
| Unconfirmed cost reserved | 0E-8 | 0E-8 |
| Query embedding tokens (total estimate) | 276 | 276 |
| Average input tokens | 475.50 | 303.95 |
| Average context tokens | 126.45 | 27.10 |
| Average history tokens | 208.25 | 148.85 |
| Average output tokens | 15.85 | 15.85 |
| Average total tokens | 491.35 | 319.80 |
| Estimated cost per request (USD) | 0.00014196 | 0.00009907 |
| Passed answer and citation checks | 20/20 | 20/20 |
| Correct unsupported refusals | 3/3 | 3/3 |

Baseline mismatches: []

Optimized mismatches: []
<!-- live-end -->

## Historical run before Redis and Gemini embeddings

### Gemini generation with TF-IDF retrieval

Both modes completed all 20 questions. The build failed the baseline quality assertion. Baseline incorrectly refused Q6 (domestic hotel limit) and Q8 (travel expense deadline). Optimized passed all 20 checks. Both refused Q18?Q20 without calling Gemini.

| Full replay | Baseline | Optimized |
| --- | ---: | ---: |
| Provider input tokens | 22008 | 5004 |
| Provider output tokens | 324 | 317 |
| Total tokens | 22332 | 5321 |
| Estimated USD | 0.00598800 | 0.00172650 |

Optimization saved 76.17% of tokens and 71.17% of estimated cost. Input and output are Gemini usage counts. Context and history are local estimates within input. Costs use configured rates and may differ from actual billing. This is one replay.

Prices (USD per 1,000 tokens): 0.00025 input and 0.00150 output.
Averages include all chat requests, including refusals that skip the model.

| Metric | Baseline | Optimized |
| --- | ---: | ---: |
| Model calls | 17 | 17 |
| Average input tokens | 1100.40 | 250.20 |
| Average context tokens | 705.50 | 27.10 |
| Average history tokens | 201.60 | 113.35 |
| Average output tokens | 16.20 | 15.85 |
| Average total tokens | 1116.60 | 266.05 |
| Estimated cost per request (USD) | 0.00029940 | 0.00008633 |
| Passed answer and citation checks | 18/20 | 20/20 |
| Correct unsupported refusals | 3/3 | 3/3 |

## REST examples

Create a conversation by posting an empty JSON object to `/api/conversations`, or omit `conversationId` from the first chat request and use the returned ID for follow-ups.

```http
POST /api/chat
Content-Type: application/json

{
  "message": "How many annual leave days do I get?"
}
```

The response contains `conversationId`, `answer`, `sources`, and `usage`. Each usage object includes `inputTokens`, `contextTokens`, `historyTokens`, `outputTokens`, `totalTokens`, `estimatedCost`, `currency`, and `estimatedTokens`.

| Endpoint | Result |
| --- | --- |
| `POST /api/conversations` | Creates an empty conversation and returns HTTP 201 |
| `GET /api/conversations/{id}` | Returns the conversation and its recent turns |
| `DELETE /api/conversations/{id}` | Clears the conversation and returns HTTP 204 |
| `GET /api/usage` | Reports today's UTC totals, including model calls, blocked and failed requests, and in-flight or unconfirmed reservations |

Errors include a machine-readable `code` and a short `message`. Invalid input returns HTTP 400. An unknown or inaccessible conversation returns 404. Rate and budget denials both return 429 with distinct codes, `rate_limit` and `daily_budget`. Rate denials include a `Retry-After` header.

## Verified local benchmark with Redis and pgvector

Run `.\mvnw.cmd "-Dspring.profiles.active=pgvector,redis" verify` with both services running. The 23 tests include validation, API behavior, grounding, rate and budget limits, memory, usage, provider response parsing and both replays. These figures use local TF-IDF extraction and illustrative rates of USD 0.20 input and 0.80 output per 1,000 tokens. They are not Gemini charges.

### Original 20 questions

| Metric | Baseline | Optimized |
| --- | ---: | ---: |
| Generation attempts | 17 | 17 |
| Failed generation attempts | 0 | 0 |
| Unconfirmed tokens reserved | 0 | 0 |
| Unconfirmed cost reserved | 0.00000 | 0.00000 |
| Query embedding tokens (total estimate) | 0 | 0 |
| Average input tokens | 451.35 | 292.60 |
| Average context tokens | 126.45 | 27.10 |
| Average history tokens | 208.25 | 148.85 |
| Average output tokens | 15.00 | 15.00 |
| Average total tokens | 466.35 | 307.60 |
| Estimated cost per request (USD) | 0.10227000 | 0.07052000 |
| Passed answer and citation checks | 20/20 | 20/20 |
| Correct unsupported refusals | 3/3 | 3/3 |

Average total tokens fell by 34.04% and simulated cost fell by 31.05%. Smaller prompts reduced retrieval and history overhead. Extractive memory can lose older details and stricter filtering may reject unfamiliar phrasing.

[Extended 26-turn results](BENCHMARK.md)
