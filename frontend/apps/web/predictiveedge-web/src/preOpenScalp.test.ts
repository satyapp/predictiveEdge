import { afterEach, describe, expect, it, vi } from 'vitest';
import { bandFileKind, bandReportDate, loadLatestPreOpenScan, PreOpenLevelTwoResult, runInParallel, runOneByOne, runPreOpenLevelOne, runPreOpenLevelTwo, withResult } from './preOpenScalp';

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
    vi.stubGlobal('fetch', vi.fn(async () => new Response('{"message":"Pre-open prices start at 9:00 AM IST."}', { status: 400 })));
    await expect(runPreOpenLevelOne('token')).rejects.toThrow('Pre-open prices start at 9:00 AM IST.');
  });
});
