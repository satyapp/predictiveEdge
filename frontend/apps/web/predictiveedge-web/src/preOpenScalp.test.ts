import { afterEach, describe, expect, it, vi } from 'vitest';
import { orderPlans, runPreOpenLevelOne, runPreOpenLevelTwo, ScalpPlan } from './preOpenScalp';

vi.mock('./auth', () => ({ authenticatedFetch: (path: string, init: RequestInit) => fetch(path, init) }));

const plan = (levelOneRank: number, decision: ScalpPlan['decision']) => ({ levelOneRank, decision }) as ScalpPlan;

describe('pre-open scan', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('lists trades before no-trade decisions and keeps the Level 1 order', () => {
    const plans = [plan(1, 'NO_TRADE'), plan(2, 'SHORT'), plan(3, 'NO_TRADE'), plan(4, 'LONG')];
    expect(orderPlans(plans).map((value) => value.levelOneRank)).toEqual([2, 4, 1, 3]);
  });

  it('asks for Level 2 on the saved Level 1 run', async () => {
    const request = vi.fn(async () => new Response('{}'));
    vi.stubGlobal('fetch', request);
    await runPreOpenLevelTwo('token', 'run-1', 'account-1');
    expect(request).toHaveBeenCalledWith('/api/chart-intelligence/v1/pre-open-scalps/run-1/level-two',
      expect.objectContaining({ method: 'POST', body: '{"brokerAccountId":"account-1"}' }));
  });

  it('shows the reason sent by the server', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('{"message":"Pre-open prices start at 9:00 AM IST."}', { status: 400 })));
    await expect(runPreOpenLevelOne('token')).rejects.toThrow('Pre-open prices start at 9:00 AM IST.');
  });
});
