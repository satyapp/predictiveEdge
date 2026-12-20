import { afterEach, describe, expect, it, vi } from 'vitest';
import { bandFileKind, bandReportDate, loadLatestPreOpenScan, planEvidence, PreOpenLevelTwoResult, rankPlans, runInParallel, runOneByOne, runPreOpenLevelOne, runPreOpenLevelTwo, ScalpPlan, withResult } from './preOpenScalp';

vi.mock('./auth', () => ({ authenticatedFetch: (path: string, init: RequestInit) => fetch(path, init) }));

describe('pre-open scan', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('reads the effective date from NSE’s band file names', () => {
    expect(bandReportDate('eq_band_changes_14122026.csv')).toBe('2026-12-14');
    // The list published on Friday 11 December holds Monday's bands.
    expect(bandReportDate('sec_list_11122026.csv', 'LIST')).toBe('2026-12-14');
    expect(bandReportDate('sec_list_09122026.csv', 'LIST')).toBe('2026-12-10');
    expect(bandReportDate('bands.csv')).toBeNull();
  });

  it('tells the two NSE band files apart by their header', () => {
    expect(bandFileKind('Symbol,Series,Security Name,Band,Remarks')).toBe('LIST');
    expect(bandFileKind('Sr. No,Symbol,Series,Security Name,From,To')).toBe('CHANGES');
    expect(bandFileKind('Symbol,Intraday Leverage')).toBeNull();
  });

  it('analyses the next stock only after the previous one finishes, even when it fails', async () => {
    const events: string[] = [];
    await runOneByOne(['INFY', 'TCS', 'SBIN'], async (symbol) => {
      events.push(`start ${symbol}`);
      await Promise.resolve();
      if (symbol === 'TCS') throw new Error('failed');
    }, (symbol, result) => events.push(`${result.status} ${symbol}`), () => true);
    expect(events).toEqual(['start INFY', 'fulfilled INFY', 'start TCS', 'rejected TCS', 'start SBIN', 'fulfilled SBIN']);
  });

  it('runs at most the given number of stocks at once and reports each as soon as it finishes', async () => {
    let running = 0;
    let busiest = 0;
    const finished: string[] = [];
    const delays: Record<string, number> = { INFY: 100, TCS: 5, SBIN: 5, HDFC: 5, ITC: 5 };
    await runInParallel(Object.keys(delays), 2, async (symbol) => {
      running += 1; busiest = Math.max(busiest, running);
      await new Promise((resolve) => setTimeout(resolve, delays[symbol]));
      running -= 1;
      if (symbol === 'SBIN') throw new Error('failed');
    }, (symbol, result) => finished.push(`${result.status} ${symbol}`), () => true);
    expect(busiest).toBe(2);
    // INFY is slow, so the stocks behind it finish first instead of waiting for it.
    expect(finished).toEqual(['fulfilled TCS', 'rejected SBIN', 'fulfilled HDFC', 'fulfilled ITC', 'fulfilled INFY']);
  });

  it('does not start the waiting stocks after the page is closed', async () => {
    let open = true;
    const started: string[] = [];
    const onResult = vi.fn();
    await runOneByOne(['INFY', 'TCS'], async (symbol) => { started.push(symbol); open = false; }, onResult, () => open);
    expect(started).toEqual(['INFY']);
    expect(onResult).not.toHaveBeenCalled();
  });

  it('asks for Level 2 on one stock of the saved Level 1 run', async () => {
    const request = vi.fn(async () => new Response('{}'));
    vi.stubGlobal('fetch', request);
    await runPreOpenLevelTwo('token', 'run-1', 'account-1', 'INFY');
    expect(request).toHaveBeenCalledWith('/api/chart-intelligence/v1/pre-open-scalps/run-1/level-two',
      expect.objectContaining({ method: 'POST', body: '{"brokerAccountId":"account-1","symbol":"INFY"}' }));
  });

  it('replaces the plans of an earlier scan with the first plan of the new one', () => {
    const result = (levelOneRunId: string, symbol: string) =>
      ({ levelOneRunId, run: { plan: { symbol } } }) as PreOpenLevelTwoResult;
    const first = withResult([result('old', 'TCS'), result('old', 'WIPRO')], result('new', 'INFY'));
    expect(first).toEqual([result('new', 'INFY')]);
    expect(withResult(withResult(first, result('new', 'TCS')), result('new', 'INFY')))
      .toEqual([result('new', 'TCS'), result('new', 'INFY')]);
  });

  it('returns nothing to restore when the scan has not run today', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(null, { status: 204 })));
    await expect(loadLatestPreOpenScan('token')).resolves.toBeNull();
  });

  it('shows the reason sent by the server', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('{"message":"Upload the pre-open file first."}', { status: 400 })));
    await expect(runPreOpenLevelOne('token', { broker: 'FYERS', brokerAccountId: 'a', universe: 50, tradingDate: '2026-12-18' }))
      .rejects.toThrow('Upload the pre-open file first.');
  });

  it('sends the broker, universe and date with Level 1', async () => {
    const request = vi.fn(async () => new Response('{}'));
    vi.stubGlobal('fetch', request);
    await runPreOpenLevelOne('token', { broker: 'FYERS', brokerAccountId: 'account-1', universe: 100, tradingDate: '2026-12-18' });
    expect(request).toHaveBeenCalledWith('/api/chart-intelligence/v1/pre-open-scalps', expect.objectContaining({
      method: 'POST', body: '{"broker":"FYERS","brokerAccountId":"account-1","universe":100,"tradingDate":"2026-12-18"}' }));
  });

  it('restores the scan of the chosen date', async () => {
    const request = vi.fn(async () => new Response(null, { status: 204 }));
    vi.stubGlobal('fetch', request);
    await loadLatestPreOpenScan('token', '2026-12-18');
    expect(request).toHaveBeenCalledWith('/api/chart-intelligence/v1/pre-open-scalps/latest?date=2026-12-18', expect.anything());
  });

  it('ranks plans with a trade first, then by conviction, then by Level 1 rank', () => {
    const plan = (symbol: string, decision: ScalpPlan['decision'], conviction: ScalpPlan['conviction'], levelOneRank: number) =>
      ({ symbol, decision, conviction, levelOneRank }) as ScalpPlan;
    expect(rankPlans([plan('A', 'NO_TRADE', 'HIGH', 1), plan('B', 'LONG', 'LOW', 2), plan('C', 'SHORT', 'HIGH', 5),
      plan('D', 'LONG', 'HIGH', 3), plan('E', 'LONG', 'MEDIUM', 4)]).map((value) => value.symbol))
      .toEqual(['D', 'C', 'E', 'B', 'A']);
  });

  it('says whether a plan used today\u2019s candles', () => {
    const base = { previousSession: '2026-12-17', previousSessionCandles: 75, sessions: 3 } as ScalpPlan;
    expect(planEvidence({ ...base, todayIntervalMinutes: null })).toBe('the pre-open file and 3 sessions of 5-minute candles to 2026-12-17');
    expect(planEvidence({ ...base, todayIntervalMinutes: 3, todayCandles: 4 }))
      .toBe('the pre-open file, 3 sessions of 5-minute candles to 2026-12-17, the live quote and 4 completed 3-minute candles of today');
  });
});
