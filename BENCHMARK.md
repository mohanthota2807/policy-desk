# Baseline vs. optimized

Both modes replayed the same 26 turns in a fresh conversation. The replay includes the 20 supplied validation questions and six additional turns, including follow-ups. A supported answer passed when it included the expected policy text and source filename. An unsupported answer passed when the chatbot returned its standard refusal with an empty source list.

| Metric per chat request | Baseline | Optimized |
| --- | ---: | ---: |
| Average input tokens | 1,166.69 | 284.58 |
| Average retrieved-context tokens | 735.46 | 53.50 |
| Average conversation-history tokens | 313.77 | 113.62 |
| Average output tokens | 0.88 | 0.88 |
| Average total tokens | 1,167.58 | 285.46 |
| Estimated cost (USD) | 0.23404615 | 0.05762308 |
| Answer and citation checks passed | 26/26 | 26/26 |
| Correct unsupported refusals | 3/3 | 3/3 |

Averages include all 26 chat requests. Each mode made 23 calls to the local evidence selector. The benchmark used illustrative rates of USD 0.20 per 1,000 input tokens and USD 0.80 per 1,000 output tokens.

The optimized pipeline used **75.55% fewer total tokens** and reduced estimated cost by **75.38%**. The largest reduction came from sending fewer policy excerpts. The shorter memory window also lowered input use. Average output stayed the same because the local selector returned a single excerpt ID on each successful call. Both modes passed every check in this corpus. The smaller context and history windows can omit useful evidence in longer or more ambiguous conversations, so the same quality result should be checked on broader queries before changing the defaults.

These figures come from prompt estimates and deterministic local selection. Actual model quality, token usage, and charges in OpenAI mode depend on the configured model and rates. See [README.md](README.md) for the commands to reproduce the replay or run it against OpenAI.
