import { authenticatedFetch, requiresIdentity } from './auth';

export type AnalysisHorizon = 'INTRADAY' | 'SHORT_TERM_POSITIONAL' | 'LONG_TERM_POSITIONAL';
type AnalysisFailure = {
  stage: 'EVIDENCE' | 'REQUEST' | 'AI_PROVIDER' | 'RESPONSE_PROCESSING' | 'APPLICATION'; code: string; detail: string;
};
export type AnalysisDiagnostics = {
  aiResponse: 'NOT_REQUESTED' | 'REQUEST_FAILED' | 'RECEIVED' | 'VALIDATED' | 'UNKNOWN';
  failure?: AnalysisFailure | null;
  elapsedMillis: Record<string, number>;
  aiRequests?: number;
  previousFailures?: AnalysisFailure[];
};
export type FreshStockViews = Partial<Record<AnalysisHorizon, StockAnalysisView>>;

export type StockAnalysisView = {
  horizon: AnalysisHorizon;
  status: 'COMPLETE' | 'PARTIAL' | 'EVIDENCE_ONLY';
  action: 'BUY' | 'SELL' | 'CONDITIONAL_BUY' | 'CONDITIONAL_SELL' | 'WAIT' | 'NO_TRADE' | 'INSUFFICIENT_DATA' | 'UNAVAILABLE';
  summary: string;
  confirmation: string;
  risk: string;
  model?: string | null;
  generatedAt: string;
  score?: number | null;
  entryPrice?: number | null;
  entryRange?: { minimum: number; maximum: number } | null;
  stopLoss?: number | null;
  target1?: number | null;
  target2?: number | null;
  evidence: string[];
  warnings: string[];
  strategyAssessments?: string[];
  diagnostics?: AnalysisDiagnostics | null;
  screenerAction?: string | null;
};

export const horizonLabels: Record<AnalysisHorizon, string> = {
  INTRADAY: 'Intraday',
  SHORT_TERM_POSITIONAL: 'Short-term positional',
  LONG_TERM_POSITIONAL: 'Long-term positional',
};

const root = '/api/chart-intelligence/v1/stock-analysis-views';

async function request<T>(accessToken: string, path: string, method = 'GET', signal?: AbortSignal): Promise<T> {
  const response = await authenticatedFetch(root + path, { method, signal, headers: { Authorization: `Bearer ${accessToken}` } });
  if (!response.ok) {
    if (requiresIdentity(response)) throw new Error('Your PredictiveEdge session has expired. Sign out and sign in again.');
    const payload = await response.json().catch(() => ({})) as { message?: string };
    throw new Error(payload.message ?? `Analysis view is unavailable (HTTP ${response.status}).`);
  }
  return response.json() as Promise<T>;
}

export function suggestedAnalysisHorizon(accessToken: string) {
  return request<AnalysisHorizon>(accessToken, '/suggested-horizon');
}

export function loadStockAnalysisViews(accessToken: string, searchId: string, symbol: string, signal?: AbortSignal) {
  return request<StockAnalysisView[]>(accessToken, `/${searchId}/${encodeURIComponent(symbol)}`, 'GET', signal);
}

export function generateStockAnalysisView(accessToken: string, searchId: string, symbol: string,
    horizon: Exclude<AnalysisHorizon, 'INTRADAY'>, signal: AbortSignal) {
  return request<StockAnalysisView>(accessToken, `/${searchId}/${encodeURIComponent(symbol)}/${horizon}`, 'POST', signal);
}
