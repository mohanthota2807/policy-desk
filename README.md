# Policy Desk

Ask a question about seven fictional company policies and get the exact policy passage, its filename and a token breakdown. Policy Desk uses Java 17 and Spring Boot 3. You can run it offline or connect Gemini, PostgreSQL and Redis.

[Quick start](#quick-start)  |  [Deployment](docs/setup.md)  |  [API and guardrails](docs/architecture.md)  |  [Benchmarks](docs/benchmarks.md)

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

## Evaluation

In the 20-question Gemini replay, both modes passed every answer and citation check. The optimized mode reduced total tokens by **34.91%** and estimated cost by **30.21%**. The three unsupported questions were refused without generation.

[Run the live comparison](docs/setup.md#live-benchmark) or [review offline and historical results](docs/benchmarks.md).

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
