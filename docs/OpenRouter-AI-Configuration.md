# OpenRouter AI configuration

PredictiveEdge supports independent providers and models for the two analysis levels.

- Level 1 uses three-minute candles for requests through 11:30 AM IST inclusive, then five-minute candles. A historical file run uses its analysis cutoff to choose the interval. The golden copy records which interval was used.
- Level 2 is optional and reviews a stored Level-1 golden copy. It receives no broker or market-data connector.

Configure the application with:

```text
PE_AI_LEVEL1_PROVIDER=openrouter
PE_AI_LEVEL2_PROVIDER=openrouter
OPENROUTER_API_KEY=sk-or-v1-...
PE_OPENROUTER_LEVEL1_MODEL=anthropic/claude-haiku-5.5
PE_OPENROUTER_LEVEL2_MODEL=openai/gpt-6.2-sol
PE_OPENROUTER_PRE_OPEN_LEVEL2_MODEL=anthropic/claude-haiku-5.5
```

Level 1 remains available with Ollama by setting `PE_AI_LEVEL1_PROVIDER=ollama`. There is no automatic provider
fallback: an OpenRouter failure fails the analysis instead of silently sending the evidence to another configured
provider.

### Pre-open scan on the Intraday Engine page

**Get the Pre-open Qualified Stocks** does not use the two provider settings above:

- Level 1 always uses the `PE_OLLAMA_*` model and endpoint. It picks 20 stocks from the largest Nifty 500 pre-open
  gainers and losers.
- Level 2 always uses OpenRouter with `PE_OPENROUTER_PRE_OPEN_LEVEL2_MODEL`, and it needs `OPENROUTER_API_KEY`. It runs
  only when the user selects stocks in the Level 1 ranking and starts it. The selected stocks go one at a time,
  with one paid request per stock. Each request plans a 9:15 to 9:45 AM IST scalp from that stock's previous-session
  five-minute candles, today's pre-open data and earlier daily summaries. Haiku must conclude with one LONG or SHORT
  plan. It can disagree with Level 1, and then the plan shows the conflict and Haiku's reason. Doubt shows as low conviction. The page shows no trade only when the returned prices are inconsistent.

The scan needs a connected FYERS account, and prices are final from 9:08 AM IST. The page restores the day's latest
Level 1 run and latest Level 2 plans. Plans from an earlier scan stay until Level 2 runs on the new ranking. Every run stays in Analysis History.

### Level 1 system prompt override

The [Level 1 resources](../backend/predictiveedge-parent/chart-intelligence-infrastructure/src/main/resources/prompts/level1/) directory contains the active prompt, request schema, response schema,
and command defaults. Compose mounts the v1.4 prompt read-only and loads it at startup for either provider.
For a directly launched backend, set the prompt file path before startup:

```powershell
$env:PE_AI_LEVEL1_SYSTEM_PROMPT_FILE = (Resolve-Path 'backend/predictiveedge-parent/chart-intelligence-infrastructure/src/main/resources/prompts/level1/level1-system-prompt-v1.4.txt').Path
```

The file takes precedence over `PE_AI_LEVEL1_SYSTEM_PROMPT`. To use an inline override in Compose,
set `PE_AI_LEVEL1_SYSTEM_PROMPT_FILE=` and supply `PE_AI_LEVEL1_SYSTEM_PROMPT`.
File names follow `level1-system-prompt-v<major>.<minor>.txt`. The file version is recorded as
`promptVersion`. Inline overrides use `promptVersion: custom`. The request and response schemas
specify the JSON contract version, currently `4.0.0`, and the backend checks that they agree at startup.
The compact response contains a recommendation per candidate, plus shared warnings.
The recommendation's `strategyMatches` array contains one boolean per enabled strategy, in the request's order.
Saved runs keep their original schema versions.
Saved runs include a fingerprint of the configured prompt text.

Level 1 budgets output separately from input context. The OpenRouter output default is 4,096 tokens.
The backend leaves room for batch-wide fields and estimates per-candidate output from the number of enabled
strategies. At 8,192 tokens with three strategies, it sends at most two candidates per request.

### Level 1 strategy override

Set `PE_AI_LEVEL1_ENABLED_STRATEGIES` to a JSON array in the local `.env` file:

```dotenv
PE_AI_LEVEL1_ENABLED_STRATEGIES='[{"strategyId":"OPENING_RANGE_BREAKOUT","priority":1,"instructions":"Use the supplied opening range and require volume confirmation."}]'
```

This replaces the list for both providers at startup. Include every strategy you want enabled. Use a unique
uppercase strategy ID, a positive priority, and instructions that use the available evidence. Lower numbers
indicate higher priority. A blank value restores the bundled strategy list. The request and response for each
run use the configured IDs, and the saved request records the instructions used for that run.

The existing `/ollama` Level-1 routes and `ollama` JSON field remain temporarily unchanged for frontend backward
compatibility; the returned `model` identifies the model actually used. Opening Automation loads saved Level 1
recommendations. The **Run Level 2** button on a stock's row explicitly requests a review:

```text
POST /api/chart-intelligence/v1/analysis-history/{runId}/advanced
Content-Type: application/json

{"manuallyRequested":true,"fiaReasoning":"Saved FIA review for this stock"}
```

Automation enables the button once a non-blank FIA review is saved. Saving FIA does not send a model request.
If a backtest result was saved for the stock, the request includes it as `backtestResult`. The completed Level 2
response becomes the Final Review. The source run is loaded through the authenticated user's history.

Level 1 uses JSON object mode with the schema in the prompt for Claude Haiku 5.5. Other models start with
strict JSON Schema output, with a same-model JSON object retry if OpenRouter rejects the strict schema or
cannot route its parameters. The backend validates all Level 1 responses against the full schema.
`HTTP-Referer` and `X-Title` are sent only when their optional
configuration values are present.
