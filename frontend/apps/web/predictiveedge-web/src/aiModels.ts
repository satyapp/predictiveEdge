import { authenticatedFetch } from './auth';

const ENDPOINT = '/api/chart-intelligence/v1/ai-model-settings';

/** The model that runs Level 1 of the Intraday Screener. */
export type LevelOneModel = 'OLLAMA' | 'HAIKU';

export type AiModelSettings = { preOpenLevelOne: LevelOneModel };

export const LEVEL_ONE_MODEL_LABEL: Record<LevelOneModel, string> = { OLLAMA: 'Ollama', HAIKU: 'Haiku 5.5' };

/** The label of the model a saved Level 1 run used, from its model id such as "openrouter:anthropic/claude-haiku-5.5". */
export const levelOneModelLabel = (model: string | undefined) =>
  model?.startsWith('openrouter:') ? LEVEL_ONE_MODEL_LABEL.HAIKU : LEVEL_ONE_MODEL_LABEL.OLLAMA;

export async function loadAiModelSettings(accessToken: string) {
  const response = await authenticatedFetch(ENDPOINT, { headers: { Authorization: `Bearer ${accessToken}` } });
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<AiModelSettings>;
}

export async function saveAiModelSettings(accessToken: string, settings: AiModelSettings) {
  const response = await authenticatedFetch(ENDPOINT, {
    method: 'PUT',
    headers: { Authorization: `Bearer ${accessToken}`, 'Content-Type': 'application/json' },
    body: JSON.stringify(settings),
  });
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<AiModelSettings>;
}

async function failure(response: Response) {
  const payload = await response.json().catch(() => ({})) as { message?: string };
  return new Error(payload.message ?? `The AI model settings could not be saved (HTTP ${response.status}).`);
}
