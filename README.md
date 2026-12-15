# Policy Desk

Policy Desk is a Java 17 and Spring Boot 3 chatbot for the seven fictional company policies supplied with the assignment. Ask follow-up questions, see the source filenames for each answer, and track token usage and estimated cost. The local provider runs without credentials or API calls. Set the provider to OpenAI to use an LLM for evidence selection.

## Run it

Install a JDK 17+ and Maven 3.6.3+, then run from the project root.

```sh
mvn verify
java -jar target/policy-chat-1.0.0.jar
```

Open [Policy Desk](http://127.0.0.1:8080/). Use `mvn spring-boot:run` to start directly from the source tree. Set `SERVER_PORT` if port 8080 is in use. If Maven cannot find Java on Windows, set `JAVA_HOME` to the JDK directory. Maven needs network access for the initial dependency download.

### OpenAI configuration

Set `AI_PROVIDER=openai`, provide `OPENAI_API_KEY` through your environment or secret manager, and set `AI_INPUT_PRICE` and `AI_OUTPUT_PRICE` to the selected model's rates per 1,000 tokens in `AI_CURRENCY`. Both prices must be positive in OpenAI mode. `AI_MODEL` defaults to `gpt-4o-mini`, with the `O200K_BASE` tokenizer. Set `AI_ENCODING` to the corresponding jtokkit encoding if you switch to a model that uses a different tokenizer. Start a new process after changing settings. OpenAI mode sends the current question, included history, and retrieved excerpts to the API.

| Environment variable | Default | Effect |
| --- | --- | --- |
| `RAG_MODE` | `optimized` | Choose `optimized` or `baseline` for the application |
| `AI_MAX_INPUT_TOKENS` | 4,000 | Estimated prompt input cap, including instructions, framing, context, and history |
| `AI_MAX_OUTPUT_TOKENS` | 500 | Provider output ceiling. Optimized mode also caps evidence selection at 32 |
| `AI_TOP_K` / `AI_MAX_CONTEXT_CHUNKS` | 8 / 5 | Candidates retrieved and excerpts kept in optimized mode |
| `AI_MAX_CONTEXT_TOKENS` / `AI_MINIMUM_SCORE` | 900 / 0.20 | Optimized excerpt budget and minimum evidence score |
| `AI_HISTORY_TURNS` / `AI_MAX_HISTORY_TOKENS` | 5 / 1,200 | Optimized history window and history token ceiling |
| `AI_DAILY_TOKENS` / `AI_DAILY_COST` | 10,000 / 0.10 | Daily token and estimated cost ceilings per client IP |
| `AI_INPUT_PRICE` / `AI_OUTPUT_PRICE` / `AI_CURRENCY` | 0 / 0 / USD | Configured rates and currency. Local mode uses zero rates by default |
| `AI_REQUESTS_PER_MINUTE` | 10 | Chat attempts per client IP in a rolling 60-second window |

See [application.yml](src/main/resources/application.yml) for the complete example. Baseline mode sends up to 30 ranked excerpts and 40 recent turns, with the global input and output caps still enforced.

## Architecture and design decisions

```mermaid
flowchart TD
    Files[Seven policy text files] --> Sections[Split into policy sections]
    Sections --> Index[Sparse TF-IDF vectors in memory]
    UI[Web UI or REST client] --> API[Chat API and input validation]
    API --> Rate[Rolling per-IP rate limit]
    Rate --> Search[Cosine retrieval with limited follow-up source context]
    Index --> Search
    Search --> Prompt[Evidence filtering and prompt token caps]
    History[Recent conversation turns] --> Prompt
    Prompt --> Budget[Reserve input and maximum output usage]
    Budget --> Model[Local selector or OpenAI evidence selection]
    Model --> Ledger[Settle reservation and record actual or estimated usage]
    Model --> Reply[Validate IDs and return excerpts with filenames]
    Reply --> History
    Reply --> UI
```

- **Retrieval.** The application builds normalized sparse TF-IDF embeddings at startup. It weights section headings and normalizes common policy terms, then ranks chunks by cosine similarity. Each section is small enough to preserve a policy rule and its qualifiers. The assignment README and validation questions live in test resources and are excluded from retrieval.
- **Grounding.** The application replies with the actual text of approved excerpts. Local mode selects the highest-scoring qualifying excerpt. In OpenAI mode the model can select up to three qualifying excerpt IDs, or decline. The server checks every returned ID against the evidence in the prompt. When no excerpt qualifies, the request skips the model. This keeps answers brief and traceable. The local selector can still miss paraphrases or choose a related section when a question is ambiguous.
- **Memory.** The UI can view the last 40 exchanges. Optimized prompts include a contiguous window of recent turns within a token budget. The application drops older turns from the prompt. Conversations expire after two hours of inactivity, and clearing a conversation takes effect server-side.
- **Accounting.** The application uses jtokkit plus a conservative chat-framing allowance to enforce the preflight input limit. Context and history counts describe prompt components and are included in input tokens. OpenAI mode settles usage using provider input and output counts. Local mode reports estimated input plus the token count of the selected ID. Cost is `(inputTokens × inputPrice + outputTokens × outputPrice) / 1,000`. An atomic in-flight reservation includes the output cap, and settlement releases unused capacity. A failed OpenAI request with unknown usage keeps its reservation in the daily budget until reset. Provider tokenization and billing rules can differ from the estimate.
- **Runtime.** Policies and vectors are read-only after startup. Conversations, rate counters, and the UTC daily budget are in memory and reset on restart. The service binds to loopback by default, with budgets and ownership scoped to the direct client IP. Clients sharing an IP share a quota. For a shared deployment, use authenticated identities and shared persistent state before exposing it behind a proxy or running multiple instances.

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

## Tests and comparison

`mvn verify` runs retrieval, controller, conversation, token-limit, rate-limit, and cost-budget tests and packages the app. It also replays the 20 supplied questions and six additional turns through both modes. The measured results are in [BENCHMARK.md](BENCHMARK.md).

Run the benchmark by itself with `mvn "-Dtest=OptimizationBenchmarkTest" test`. It writes `target/optimization-comparison.md`. The default benchmark uses the deterministic local selector and illustrative rates. To opt into a billed comparison, finish the OpenAI environment setup above and add `"-Dbenchmark.provider=openai"` to the Maven command. The benchmark uses higher test quotas so the same conversation can run in both modes.
