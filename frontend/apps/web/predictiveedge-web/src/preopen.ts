import { authenticatedFetch } from './auth';

export type SetupAssessment = {
  venue: string;
  symbol: string;
  action: 'BUY_CANDIDATE' | 'SELL_CANDIDATE' | 'WAIT' | 'NO_TRADE' | 'INSUFFICIENT_EVIDENCE';
  setupType: string;
  confirmationRule: string;
  gapPercent: number;
  ema20?: number;
  ema50?: number;
  rsi14?: number;
  atr14?: number;
  spreadBps: number;
  auctionTurnover?: number;
  auctionVolumeRatio?: number;
  referenceEntry?: number;
  indicativeStop?: number;
  indicativeTargetOne?: number;
  indicativeTargetTwo?: number;
  analysisCutoff: string;
  reasons: string[];
  evidenceReferences: string[];
};

export type HistoricalSetupAnalysis = {
  providerInstrumentId: string;
  historicalBars: number;
  assessment: SetupAssessment;
};

export type OllamaCandidate = {
  symbol: string;
  stance: 'LONG_WATCH' | 'SHORT_WATCH' | 'CONDITIONAL_BUY' | 'CONDITIONAL_SELL' | 'WAIT' | 'NO_TRADE' | 'INSUFFICIENT_EVIDENCE' | 'UNAVAILABLE';
  thesis: string;
  confirmation: string;
  risk: string;
};

export type OllamaAnalysis = {
  model: string;
  generatedAt: string;
  invoked: boolean;
  marketTone: 'BULLISH' | 'BEARISH' | 'MIXED' | 'NO_SETUP' | 'UNASSESSED';
  overview: string;
  candidates: OllamaCandidate[];
  cautions: string[];
};

export type StageOneGoldenCopy = {
  schemaVersion: 'stage-one-golden-copy-v1';
  category: string;
  frozenAt: string;
  sourceFingerprint: string;
  intelligenceEvidenceJson: string;
  stageOneAnalysis: OllamaAnalysis;
  stageTwoStatus: 'PLANNED_PHASE_2';
};

export type PreOpenAnalysisResponse = {
  authority: 'PRELIMINARY_NOT_FINAL';
  parsedRows: number;
  savedRows: number;
  rejectedRows: { rowNumber: number; symbol: string; reason: string }[];
  searchId: string;
  candidates?: { symbol: string; previousClose: number; auctionPrice: number; auctionVolume: number }[];
};

/** The time a finished pre-open file is recorded as observed, after the 09:08 IST auction close. */
const PRE_OPEN_FINAL_TIME_IST = 'T09:08:30+05:30';

export async function analyzePreOpenCsv(input: {
  accessToken: string;
  brokerAccountId: string;
  tradingDate: string;
  file: File;
  includeAllCandidates?: boolean;
}) {
  const form = new FormData();
  form.set('brokerAccountId', input.brokerAccountId);
  form.set('tradingDate', input.tradingDate);
  form.set('observedAt', `${input.tradingDate}${PRE_OPEN_FINAL_TIME_IST}`);
  form.set('file', input.file);
  if (input.includeAllCandidates) form.set('includeAllCandidates', 'true');
  const response = await authenticatedFetch('/api/chart-intelligence/v1/pre-open-csv-analyses', {
    method: 'POST',
    headers: { Authorization: `Bearer ${input.accessToken}` },
    body: form,
  });
  if (!response.ok) {
    const payload = await response.json().catch(() => ({})) as { message?: string; fieldErrors?: { message?: string }[] };
    if (response.status === 504) {
      throw new Error('Pre-open analysis timed out while waiting for the AI model. Please try again.');
    }
    throw new Error(payload.fieldErrors?.find((value) => value.message)?.message
      ?? payload.message ?? `Pre-open analysis could not be completed (HTTP ${response.status}).`);
  }
  return response.json() as Promise<PreOpenAnalysisResponse>;
}
