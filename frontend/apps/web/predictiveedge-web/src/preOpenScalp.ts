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

/** What is saved from NSE's complete price band list (EQ series) for one date. */
export type PriceBandListSummary = { effectiveDate: string; bandedStocks: number; noBandStocks: number; uploadedAt: string };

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
    /** Today's band in percent. Missing in older runs, and null when the stock has no fixed band or it is unknown. */
    bandPercent?: number | null;
  };
  bias: ScalpDirection;
  score: number;
  analysis: string;
};

export type ScreenerBroker = 'FYERS' | 'ZERODHA';

/** How many stocks Level 1 compares: half the largest gainers, half the largest losers. */
export const UNIVERSES = [50, 100] as const;
export type Universe = typeof UNIVERSES[number];

/** Level 2 plans every Level 1 stock; the Scalping plans card shows this many by default. */
export const TOP_PLANS = 10;

export type PreOpenLevelOneRequest = { broker: ScreenerBroker; brokerAccountId: string; universe: Universe; tradingDate: string };

export type PreOpenLevelOneRun = {
  tradingDate: string;
  pricedAt: string;
  phase: 'INDICATIVE' | 'FINAL' | 'WINDOW_OPEN' | 'REVIEW_ONLY';
  model: string;
  universeStocks: number;
  pricedStocks: number;
  stocks: PreOpenStock[];
  warnings: string[];
  /** Missing or null in runs saved by older versions. */
  broker?: ScreenerBroker | null;
  universe?: number;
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
  /** Earlier sessions of five-minute candles Level 2 had. Missing or 0 in plans saved by older versions. */
  sessions?: number;
  /** 1 or 3 when Level 2 also had today's completed candles; null when the market had not opened. */
  todayIntervalMinutes?: number | null;
  todayCandles?: number;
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

export const runPreOpenLevelOne = (accessToken: string, request: PreOpenLevelOneRequest) =>
  post<{ runId: string; run: PreOpenLevelOneRun }>(accessToken, '', request);

export const runPreOpenLevelTwo = (accessToken: string, runId: string, brokerAccountId: string, symbol: string) =>
  post<PreOpenLevelTwoResult>(
    accessToken, `/${encodeURIComponent(runId)}/level-two`, { brokerAccountId, symbol });

/**
 * How many Level 2 stocks are analysed at the same time. Each stock is still its own request, so the model never
 * mixes two stocks. Six is the most a browser sends at once to one site over HTTP/1.1, which is how the web app is
 * served; more would only wait in the browser. Each request spends seconds in Haiku and makes only a few FYERS calls,
 * so six stay inside FYERS's history limit of 10 requests a second.
 */
export const LEVEL_TWO_PARALLEL_REQUESTS = 6;

/**
 * Analyses up to {@link parallel} stocks at a time, starting them in the given order, and reports each result as soon
 * as it is ready, so results can arrive out of order. A failed stock does not stop the others. Stocks that have not
 * started are skipped once {@link isActive} returns false.
 */
export async function runInParallel<T>(symbols: string[], parallel: number, analyze: (symbol: string) => Promise<T>,
  onResult: (symbol: string, result: PromiseSettledResult<T>) => void, isActive: () => boolean) {
  let next = 0;
  async function worker() {
    while (next < symbols.length && isActive()) {
      const symbol = symbols[next++];
      const [result] = await Promise.allSettled([analyze(symbol)]);
      if (isActive()) onResult(symbol, result);
    }
  }
  await Promise.all(Array.from({ length: Math.max(1, Math.min(parallel, symbols.length)) }, worker));
}

/** Analyses the stocks one after another. */
export const runOneByOne = <T>(symbols: string[], analyze: (symbol: string) => Promise<T>,
  onResult: (symbol: string, result: PromiseSettledResult<T>) => void, isActive: () => boolean) =>
  runInParallel(symbols, 1, analyze, onResult, isActive);

/** The newest Level 1 run and Level 2 plans of a date (today by default), or null when the screener has not run for it. */
export async function loadLatestPreOpenScan(accessToken: string, date?: string) {
  const query = date ? `?${new URLSearchParams({ date })}` : '';
  const response = await authenticatedFetch(`${ENDPOINT}/latest${query}`, { headers: { Authorization: `Bearer ${accessToken}` } });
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

const BAND_LIST_ENDPOINT = '/api/chart-intelligence/v1/nse-price-band-lists';

/** The complete price band list saved for a date, or null. */
export async function loadPriceBandList(accessToken: string, effectiveDate: string) {
  const response = await authenticatedFetch(`${BAND_LIST_ENDPOINT}?${new URLSearchParams({ effectiveDate })}`,
    { headers: { Authorization: `Bearer ${accessToken}` } });
  if (response.status === 204) return null;
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<PriceBandListSummary>;
}

export async function uploadPriceBandList(accessToken: string, effectiveDate: string, file: File) {
  const body = new FormData();
  body.set('effectiveDate', effectiveDate);
  body.set('file', file);
  const response = await authenticatedFetch(BAND_LIST_ENDPOINT,
    { method: 'POST', headers: { Authorization: `Bearer ${accessToken}` }, body });
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<PriceBandListSummary>;
}

/**
 * Tells NSE's two band files apart by their header: the complete list (sec_list) has a Band column, the change report
 * (eq_band_changes) has From and To columns.
 */
export function bandFileKind(headerLine: string): 'LIST' | 'CHANGES' | null {
  const columns = headerLine.replace(/^\uFEFF/, '').split(',').map((value) => value.trim().replace(/"/g, '').toUpperCase());
  if (columns.includes('BAND')) return 'LIST';
  return columns.includes('FROM') && columns.includes('TO') ? 'CHANGES' : null;
}

/**
 * The date a band file applies to, from its name. NSE names eq_band_changes_DDMMYYYY.csv after that date, but
 * sec_list_DDMMYYYY.csv after the day it was published: it already holds the next trading day's bands. The next
 * weekday is used for the list, so a market holiday needs the date corrected and the file uploaded again.
 */
export function bandReportDate(fileName: string, kind: 'LIST' | 'CHANGES' = 'CHANGES') {
  const match = /(\d{2})(\d{2})(\d{4})\.csv$/i.exec(fileName);
  if (!match) return null;
  const date = new Date(Date.UTC(Number(match[3]), Number(match[2]) - 1, Number(match[1])));
  if (kind === 'LIST') do date.setUTCDate(date.getUTCDate() + 1); while (date.getUTCDay() === 0 || date.getUTCDay() === 6);
  return date.toISOString().slice(0, 10);
}

/**
 * Uploads the NSE band file the user chose: the Security List (sec_list) or the Price Band Change report
 * (eq_band_changes). The header must match that choice. The date in NSE's file name wins over {@link fallbackDate},
 * because the bands apply to that day and not to the day of upload. Returns a sentence that says what was saved.
 */
export async function uploadNseBandFile(accessToken: string, file: File, fallbackDate: string, kind: 'LIST' | 'CHANGES') {
  const found = bandFileKind((await file.text()).split(/\r?\n/, 1)[0] ?? '');
  if (found !== kind) throw new Error(kind === 'LIST'
    ? `${file.name} is not NSE’s Security List. Choose the sec_list CSV, or change the File type to Price Band Change.`
    : `${file.name} is not NSE’s Price Band Change report. Choose the eq_band_changes CSV, or change the File type to Security List.`);
  const effectiveDate = bandReportDate(file.name, kind) ?? fallbackDate;
  if (kind === 'LIST') {
    const list = await uploadPriceBandList(accessToken, effectiveDate, file);
    return { effectiveDate: list.effectiveDate, message: `Saved the Security List for ${list.effectiveDate}: `
      + `${list.bandedStocks.toLocaleString('en-IN')} EQ stocks with a band, ${list.noBandStocks.toLocaleString('en-IN')} with no fixed band.` };
  }
  const report = await uploadPriceBandReport(accessToken, effectiveDate, file);
  const intraday = report.changes.filter((change) => change.intradaySeries).length;
  return { effectiveDate: report.effectiveDate, message: `Saved ${report.changes.length} price band changes for `
    + `${report.effectiveDate}, ${intraday} of them EQ stocks.` };
}

/** One line on what is saved for a date from one NSE band file. */
export async function describeNseBands(accessToken: string, effectiveDate: string, kind: 'LIST' | 'CHANGES') {
  if (kind === 'LIST') {
    const list = await loadPriceBandList(accessToken, effectiveDate);
    return list ? `Security List for ${effectiveDate}: ${list.bandedStocks.toLocaleString('en-IN')} EQ stocks with a band, `
      + `${list.noBandStocks.toLocaleString('en-IN')} with no fixed band` : `No Security List saved for ${effectiveDate}.`;
  }
  const report = await loadPriceBandReport(accessToken, effectiveDate);
  return report ? `Price Band Change for ${effectiveDate}: ${report.changes.length} band changes`
    : `No Price Band Change report saved for ${effectiveDate}.`;
}

/** Adds a result. It replaces the stock's previous plan and every plan made from another Level 1 run. */
const CONVICTION_ORDER = { HIGH: 0, MEDIUM: 1, LOW: 2 };

/** Plans with a trade come first, then by conviction, then by Level 1 rank. */
export const rankPlans = (plans: ScalpPlan[]) => [...plans].sort((left, right) =>
  Number(left.decision === 'NO_TRADE') - Number(right.decision === 'NO_TRADE')
  || CONVICTION_ORDER[left.conviction] - CONVICTION_ORDER[right.conviction]
  || left.levelOneRank - right.levelOneRank);

/** What Level 2 planned from, for the line under each plan. */
export function planEvidence(plan: ScalpPlan) {
  const sessions = plan.sessions ? `${plan.sessions} sessions of 5-minute candles to ${plan.previousSession}`
    : `${plan.previousSessionCandles} candles of ${plan.previousSession}`;
  if (!plan.todayIntervalMinutes) return `the pre-open file and ${sessions}`;
  return `the pre-open file, ${sessions}, the live quote and ${plan.todayCandles ?? 0} completed ${plan.todayIntervalMinutes}-minute candles of today`;
}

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
