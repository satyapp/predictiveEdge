import { authenticatedFetch } from './auth';

import { MarketScreenAnalysisResponse } from './marketScreens';
import { PreOpenAnalysisResponse } from './preopen';
import type { PreOpenLevelOneRun, PreOpenLevelTwoRun, ScalpPlan } from './preOpenScalp';
import type { LegacyLevelOneFiaReview, LevelOneFiaReview } from './LevelOneFiaReviewCard';

export type AnalysisHistorySummary = {
  runId: string;
  category: string;
  resultKind: 'PRE_OPEN_FULL' | 'PRE_OPEN_DETERMINISTIC' | 'MARKET_SCREEN' | 'MARKET_SCREEN_FULL'
    | 'CONSOLIDATED_LEVEL_ONE' | 'LEVEL_TWO' | 'LEVEL_ONE_FIA' | 'PRE_OPEN_SCALP_LEVEL_ONE' | 'PRE_OPEN_SCALP_LEVEL_TWO';
  fileName: string;
  sourceSha256: string;
  tradingDate: string;
  candidateCount: number;
  stageOneModel: string;
  createdAt: string;
};

export type AnalysisHistoryDetail = AnalysisHistorySummary & {
  result: PreOpenAnalysisResponse | MarketScreenAnalysisResponse | SavedLevelTwoReview | LevelOneFiaReview | LegacyLevelOneFiaReview
    | PreOpenLevelOneRun | SavedPreOpenLevelTwo;
};

export type LevelTwoReview = {
  modelId: string;
  generatedAt: string;
  recommendation: string;
  confidencePercent: number;
  rationale: string;
  enhancements: string[];
  risks: string[];
};

/** Older versions saved the plans of all selected stocks in one report. */
export type SavedPreOpenLevelTwo = { levelOneRunId: string;
  run: PreOpenLevelTwoRun | (Omit<PreOpenLevelTwoRun, 'plan'> & { plans: ScalpPlan[] }) };
type SavedLevelTwoReview = { levelOneRunId: string; symbols: string[]; review: LevelTwoReview; fiaReasoning?: string; backtestResult?: string };

export type CompletedLevelTwo = { category: string; symbol: string; result: SavedLevelTwoReview };

async function failure(response: Response) {
  const payload = await response.json().catch(() => ({})) as { message?: string; fieldErrors?: { message?: string }[] };
  return new Error(payload.fieldErrors?.find(field => field.message)?.message
    ?? payload.message ?? `Analysis history request failed (HTTP ${response.status}).`);
}

export async function loadAnalysisHistory(accessToken: string, offset = 0, date = '', category = '') {
  const query = new URLSearchParams({ limit: '50', offset: String(offset) });
  if (date) query.set('date', date);
  if (category.trim()) query.set('category', category.trim());
  const response = await authenticatedFetch(`/api/chart-intelligence/v1/analysis-history?${query}`, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<AnalysisHistorySummary[]>;
}

export async function runLevelTwoReview(accessToken: string, runId: string, fiaReasoning: string, backtestResult?: string) {
  const response = await authenticatedFetch(`/api/chart-intelligence/v1/analysis-history/${encodeURIComponent(runId)}/advanced`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${accessToken}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({ manuallyRequested: true, fiaReasoning, backtestResult }),
  });
  if (response.status === 404) throw new Error('Level 2 review is unavailable. Check the server’s Level 2 provider configuration and the saved Level 1 run.');
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<LevelTwoReview>;
}

export async function loadAnalysisHistoryDetail(accessToken: string, runId: string) {
  const response = await authenticatedFetch(`/api/chart-intelligence/v1/analysis-history/${encodeURIComponent(runId)}`, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<AnalysisHistoryDetail>;
}

export async function loadLatestLevelTwo(accessToken: string, date: string) {
  const response = await authenticatedFetch(`/api/chart-intelligence/v1/analysis-history/level-two?${new URLSearchParams({ date })}`, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  if (!response.ok) throw await failure(response);
  return response.json() as Promise<CompletedLevelTwo[]>;
}
