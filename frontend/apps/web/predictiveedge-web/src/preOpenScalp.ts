import { authenticatedFetch } from './auth';

const ENDPOINT = '/api/chart-intelligence/v1/pre-open-scalps';

export type ScalpDirection = 'LONG' | 'SHORT' | 'NO_TRADE';

export type PreOpenStock = {
  rank: number;
  mover: {
    symbol: string;
    side: 'GAINER' | 'LOSER';
    previousClose: number;
    preOpenPrice: number;
    percentChange: number;
    auctionVolume: number | null;
  };
  bias: ScalpDirection;
  score: number;
  analysis: string;
};

export type PreOpenLevelOneRun = {
  tradingDate: string;
  pricedAt: string;
  phase: 'INDICATIVE' | 'FINAL' | 'WINDOW_OPEN' | 'REVIEW_ONLY';
  model: string;
  universeStocks: number;
  pricedStocks: number;
  stocks: PreOpenStock[];
  warnings: string[];
};

export type ScalpPlan = {
  levelOneRank: number;
  symbol: string;
  side: 'GAINER' | 'LOSER';
  decision: ScalpDirection;
  entry: number | null;
  stopLoss: number | null;
  target: number | null;
  riskReward: number | null;
  conviction: 'LOW' | 'MEDIUM' | 'HIGH';
  trigger: string;
  rationale: string;
  risk: string;
  previousSession: string;
  previousSessionCandles: number;
  /** Both are missing in plans saved by older versions. The conflict is set only when Level 2 disagrees with Level 1. */
  levelOneBias?: ScalpDirection | null;
  levelOneConflict?: string | null;
};

export type PreOpenLevelTwoRun = {
  tradingDate: string;
  generatedAt: string;
  model: string;
  windowStart: string;
  windowEnd: string;
  plan: ScalpPlan;
};

/** A Level 2 result with the Level 1 run it was planned from. */
export type PreOpenLevelTwoResult = { levelOneRunId: string; run: PreOpenLevelTwoRun };

export const runPreOpenLevelOne = (accessToken: string) =>
  post<{ runId: string; run: PreOpenLevelOneRun }>(accessToken, '');

export const runPreOpenLevelTwo = (accessToken: string, runId: string, brokerAccountId: string, symbol: string) =>
  post<PreOpenLevelTwoResult>(
    accessToken, `/${encodeURIComponent(runId)}/level-two`, { brokerAccountId, symbol });

/**
 * Analyses the stocks one after another and reports each result as soon as it is ready. A failed stock does not stop
 * the ones behind it. Stocks that are still waiting are skipped once {@link isActive} returns false.
 */
export async function runOneByOne<T>(symbols: string[], analyze: (symbol: string) => Promise<T>,
  onResult: (symbol: string, result: PromiseSettledResult<T>) => void, isActive: () => boolean) {
  for (const symbol of symbols) {
    if (!isActive()) return;
    const [result] = await Promise.allSettled([analyze(symbol)]);
    if (isActive()) onResult(symbol, result);
  }
}

/** Today's newest Level 1 run and newest Level 2 plans, or null when the scan has not run today. */
export async function loadLatestPreOpenScan(accessToken: string) {
  const response = await authenticatedFetch(`${ENDPOINT}/latest`, { headers: { Authorization: `Bearer ${accessToken}` } });
  if (response.status === 204) return null;
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<{ runId: string; run: PreOpenLevelOneRun; plans: PreOpenLevelTwoResult[] }>;
}

/** Adds a result. It replaces the stock's previous plan and every plan made from another Level 1 run. */
export const withResult = (results: PreOpenLevelTwoResult[], next: PreOpenLevelTwoResult) => [...results.filter((value) =>
  value.levelOneRunId === next.levelOneRunId && value.run.plan.symbol !== next.run.plan.symbol), next];

async function post<T>(accessToken: string, path: string, body?: object) {
  const response = await authenticatedFetch(`${ENDPOINT}${path}`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${accessToken}`, 'Content-Type': 'application/json' },
    body: body && JSON.stringify(body),
  });
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<T>;
}

async function failure(response: Response) {
  const payload = await response.json().catch(() => ({})) as { message?: string };
  return new Error(payload.message ?? `The pre-open scan failed (HTTP ${response.status}).`);
}
