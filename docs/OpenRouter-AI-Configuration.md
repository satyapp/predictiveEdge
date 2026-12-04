# OpenRouter AI configuration

PredictiveEdge supports independent providers and models for the two analysis levels.

- Level 1 performs the existing market-screen interpretation and produces the immutable golden copy.
- Level 2 is optional and reviews a stored Level-1 golden copy. It receives no broker or market-data connector.

Configure the application with:

```text
PE_AI_LEVEL1_PROVIDER=openrouter
PE_AI_LEVEL2_PROVIDER=openrouter
OPENROUTER_API_KEY=sk-or-v1-...
PE_OPENROUTER_LEVEL1_MODEL=anthropic/claude-haiku-5.5
PE_OPENROUTER_LEVEL2_MODEL=openai/gpt-6.2-sol
```

Level 1 remains available with Ollama by setting `PE_AI_LEVEL1_PROVIDER=ollama`. There is no automatic provider
fallback: an OpenRouter failure fails the analysis instead of silently sending the evidence to another configured
provider.

### Level 1 system prompt override

Set `PE_AI_LEVEL1_SYSTEM_PROMPT` at application startup to replace the bundled Level 1 system prompt for
OpenRouter or Ollama. For a multiline value, use a single-quoted block in the local Compose `.env` file or a
PowerShell here-string before starting the backend directly:

```powershell
$env:PE_AI_LEVEL1_SYSTEM_PROMPT = @'
You are the Level 1 advisory analyst for PredictiveEdge NSE equities.
Use only supplied evidence and return JSON conforming to the response schema.
'@
```

Use the full bundled prompt as the starting point for POC edits. Unset the override or leave it blank to restore
the bundled text. The backend continues to apply the versioned schemas and risk checks. Saved runs include
a prompt fingerprint so POC results can be matched to the exact prompt used.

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
compatibility; the returned `model` identifies the model actually used. A Level-2 review is triggered with:

```text
POST /api/chart-intelligence/v1/analysis-history/{runId}/advanced
```

The run is loaded through the authenticated user's history, preventing a user from reviewing another user's golden
copy. Level 1 uses JSON object mode with the schema in the prompt for Claude Haiku 5.5. Other models start with
strict JSON Schema output, with a same-model JSON object retry if OpenRouter rejects the strict schema or
cannot route its parameters. The backend validates all Level 1 responses against the full schema.
`HTTP-Referer` and `X-Title` are sent only when their optional
configuration values are present.
