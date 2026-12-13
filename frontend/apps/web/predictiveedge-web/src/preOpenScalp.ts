import { authenticatedFetch } from './auth';

const ENDPOINT = '/api/chart-intelligence/v1/pre-open-scalps';

export type ScalpDirection = 'LONG' | 'SHORT' | 'NO_TRADE';

/** A PredictiveEdge screening priority for a band revision, not an NSE rating. Neither value is a direction. */
export type BandPriority = 'HIGH' | 'MEDIUM' | 'LOW' | 'RISK_ALERT' | 'HIGH_RISK_ALERT';

export type PriceBandChange = {
  symbol: string;
  series: string;
  securityName: string;
  fromPercent: number;
  toPercent: number;
  changeType: 'RELAXATION' | 'RESTRICTION';
  changePercentagePoints: number;
  priority: BandPriority;
  /** Only the EQ series is traded intraday. */
  intradaySeries: boolean;
};

export type PriceBandReport = { effectiveDate: string; changes: PriceBandChange[]; uploadedAt: string };

export type CircuitLimits = { bandPercent: number; lower: number; upper: number };

/** A trade that runs into the circuit in its own direction, with too little room for profit. */
export type CircuitRisk = { side: 'UPPER' | 'LOWER'; limit: number; room: number; roomPercent: number; warning: string };

export type PreOpenStock = {
  rank: number;
  mover: {
    symbol: string;
    side: 'GAINER' | 'LOSER';
    previousClose: number;
    preOpenPrice: number;
    percentChange: number;
    auctionVolume: number | null;
    /** Missing in runs saved by older versions, and null when the band did not change. */
    priceBand?: PriceBandChange | null;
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
  /** Set only when today's band is known. The plan's prices were checked against it. */
  circuitLimits?: CircuitLimits | null;
  /** Set when the trade runs into a circuit. Missing in plans saved by older versions. */
  circuitRisk?: CircuitRisk | null;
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

const BAND_ENDPOINT = '/api/chart-intelligence/v1/nse-price-band-changes';

/** The NSE price band report saved for the date its bands take effect, or null. */
export async function loadPriceBandReport(accessToken: string, effectiveDate: string) {
  const response = await authenticatedFetch(`${BAND_ENDPOINT}?${new URLSearchParams({ effectiveDate })}`,
    { headers: { Authorization: `Bearer ${accessToken}` } });
  if (response.status === 204) return null;
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<PriceBandReport>;
}

export async function uploadPriceBandReport(accessToken: string, effectiveDate: string, file: File) {
  const body = new FormData();
  body.set('effectiveDate', effectiveDate);
  body.set('file', file);
  const response = await authenticatedFetch(BAND_ENDPOINT,
    { method: 'POST', headers: { Authorization: `Bearer ${accessToken}` }, body });
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<PriceBandReport>;
}

/** NSE names the report eq_band_changes_DDMMYYYY.csv after the date its bands take effect. */
export function bandReportDate(fileName: string) {
  const match = /(\d{2})(\d{2})(\d{4})\.csv$/i.exec(fileName);
  return match ? `${match[3]}-${match[2]}-${match[1]}` : null;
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
