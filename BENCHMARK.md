# Policy Desk benchmarks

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
