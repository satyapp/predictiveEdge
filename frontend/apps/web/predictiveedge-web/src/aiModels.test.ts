import { afterEach, describe, expect, it, vi } from 'vitest';
import { levelOneModelLabel, loadAiModelSettings, saveAiModelSettings } from './aiModels';

vi.mock('./auth', () => ({ authenticatedFetch: (path: string, init: RequestInit) => fetch(path, init) }));

describe('AI model settings', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('saves the chosen Level 1 model', async () => {
    const request = vi.fn(async () => new Response('{"preOpenLevelOne":"HAIKU"}'));
    vi.stubGlobal('fetch', request);
    await expect(saveAiModelSettings('token', { preOpenLevelOne: 'HAIKU' })).resolves.toEqual({ preOpenLevelOne: 'HAIKU' });
    expect(request).toHaveBeenCalledWith('/api/chart-intelligence/v1/ai-model-settings',
      expect.objectContaining({ method: 'PUT', body: '{"preOpenLevelOne":"HAIKU"}' }));
  });

  it('shows the reason sent by the server', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('{"message":"Not allowed"}', { status: 400 })));
    await expect(loadAiModelSettings('token')).rejects.toThrow('Not allowed');
  });

  it('names the model of a saved Level 1 run', () => {
    expect(levelOneModelLabel('openrouter:anthropic/claude-haiku-5.5')).toBe('Haiku 5.5');
    expect(levelOneModelLabel('ollama:qwen3:8b')).toBe('Ollama');
  });
});
