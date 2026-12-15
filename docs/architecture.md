# How Policy Desk answers a question

![System architecture](architecture.svg)

## Retrieval and guardrails

**Retrieval.** With AI_PROVIDER=gemini, the first load sends the seven fictional documents as 33 separate passages to [Gemini Embedding 2](https://ai.google.dev/gemini-api/docs/embeddings). PostgreSQL stores 768-dimensional vectors in policy_chunks. A revision includes the corpus, embedding model and dimension. Unchanged revisions reuse stored vectors. Changed revisions reindex the corpus. Local mode uses a separate TF-IDF revision. The lexical qualifier check can stop unsupported requests before any external call. Gemini search uses exact pgvector cosine similarity with a 0.20 semantic floor and blends 45% semantic and 55% lexical scores. This conservative gate can miss synonyms.

**Grounding.** If no qualifying passage fits, the server returns "I could not find that information in the available knowledge base." The system prompt treats history and excerpts as untrusted and permits a verbatim passage or refusal. Only an exact match to qualifying evidence receives a filename. The server rejects arbitrary generated text. The check limits fabrication but cannot guarantee relevance for every ambiguous question.

**Memory.** Redis stores up to 40 exchanges per conversation for two hours of inactivity. Optimized mode retains at most five recent exchanges. It extracts up to four distinct verified facts from earlier turns with their policy names, keeping the original quantities and exceptions. It excludes unsupported answers and older user text. This extractive summary needs no additional model call. Its 180-token allocation shares the 1,200-token history allowance with recent exchanges.

**Caps.** Both modes enforce five passages, 900 context tokens, 1,200 history tokens, 4,000 input tokens and 500 output tokens. Exact matches and passages with Jaccard overlap of 80% or more are deduplicated. Baseline considers 30 candidates and up to 40 historical turns within those caps. Optimized considers eight candidates and filters low scores before prompt construction. Components use local tokenizer estimates. Gemini countTokens checks the complete generation request before generation, rejecting a prompt that still exceeds the limit. The provider reports actual generation input and total including thinking.

**Rate and spend.** Bucket4j has capacity ten with a one-minute refill. A Redis rolling window also limits each IP to ten accepted attempts in any 60 seconds across processes. A per-IP Redis lock serializes updates. Redis stores rate timestamps for one minute and UTC day counters for two days. Conversations and usage share the same namespace across application instances. Use a separate namespace for independent deployments. Clients sharing an IP share limits. The test namespace is isolated. A failed Redis dependency prevents normal request handling.

The ledger charges a query embedding estimate before dispatch, even on a failed embedding attempt. It reserves the measured generation input plus the output ceiling before generation and reconciles actual usage afterward. Interrupted reservations are treated as unconfirmed spend. Exceeding 10,000 daily tokens or USD 0.10 blocks generation and increments budgetBlocked. The usage endpoint includes embeddingTokens as a subset of input. One-time corpus indexing is a deployment cost, excluded from per-user totals. [Google pricing](https://ai.google.dev/gemini-api/docs/pricing) provides nominal rates. Discounts and free tiers may affect actual charges.

**Input and credentials.** Blank or over-4,000-character messages fail validation. Never put keys into source control. The Gemini key comes from the environment and travels in an HTTP header. Provider errors omit raw responses. The local database services use loopback and password files outside the repository. Redis persists conversational content on disk, so use a private machine and protect its data folder.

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
