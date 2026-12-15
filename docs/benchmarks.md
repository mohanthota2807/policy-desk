# Policy Desk benchmarks

## Verified local benchmark with Redis and pgvector

Run `.\mvnw.cmd "-Dspring.profiles.active=pgvector,redis" verify` with both services running. The tests include validation, API behavior, grounding, rate and budget limits, memory, usage, provider response parsing and both replays. These figures use local TF-IDF extraction and illustrative rates of USD 0.20 input and 0.80 output per 1,000 tokens. They are not Gemini charges.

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

### Extended 26 turns

| Metric | Baseline | Optimized |
| --- | ---: | ---: |
| Generation attempts | 23 | 23 |
| Failed generation attempts | 0 | 0 |
| Unconfirmed tokens reserved | 0 | 0 |
| Unconfirmed cost reserved | 0.00000 | 0.00000 |
| Query embedding tokens (total estimate) | 0 | 0 |
| Average input tokens | 566.85 | 315.77 |
| Average context tokens | 132.08 | 29.12 |
| Average history tokens | 313.77 | 165.65 |
| Average output tokens | 15.85 | 15.85 |
| Average total tokens | 582.69 | 331.62 |
| Estimated cost per request (USD) | 0.12604615 | 0.07583077 |
| Passed answer and citation checks | 26/26 | 26/26 |
| Correct unsupported refusals | 3/3 | 3/3 |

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
