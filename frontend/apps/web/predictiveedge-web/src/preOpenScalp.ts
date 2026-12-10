import { authenticatedFetch } from './auth';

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
};

export type PreOpenLevelTwoRun = {
  tradingDate: string;
  generatedAt: string;
  model: string;
  windowStart: string;
  windowEnd: string;
  plan: ScalpPlan;
};

export const runPreOpenLevelOne = (accessToken: string) =>
  post<{ runId: string; run: PreOpenLevelOneRun }>(accessToken, '');

export const runPreOpenLevelTwo = (accessToken: string, runId: string, brokerAccountId: string, symbol: string) =>
  post<{ levelOneRunId: string; run: PreOpenLevelTwoRun }>(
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

async function post<T>(accessToken: string, path: string, body?: object) {
  const response = await authenticatedFetch(`/api/chart-intelligence/v1/pre-open-scalps${path}`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${accessToken}`, 'Content-Type': 'application/json' },
    body: body && JSON.stringify(body),
  });
  if (!response.ok) {
    const payload = await response.json().catch(() => ({})) as { message?: string };
    throw new Error(payload.message ?? `The pre-open scan failed (HTTP ${response.status}).`);
  }
  return response.json() as Promise<T>;
}
