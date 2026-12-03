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

The existing `/ollama` Level-1 routes and `ollama` JSON field remain temporarily unchanged for frontend backward
compatibility; the returned `model` identifies the model actually used. A Level-2 review is triggered with:

```text
POST /api/chart-intelligence/v1/analysis-history/{runId}/advanced
```

The run is loaded through the authenticated user's history, preventing a user from reviewing another user's golden
copy. OpenRouter calls use strict JSON Schema output. `HTTP-Referer` and `X-Title` are sent only when their optional
configuration values are present.
