import { LevelTwoReview, runLevelTwoReview } from './analysisHistory';
import { loadStockAnalysisViews, StockAnalysisView } from './stockAnalysisViews';

export type TradeAction = 'BUY' | 'SELL';

/** A stock handed to the automation workspace, usually from the Stock Search intraday list. */
export type AutomationCandidate = {
  symbol: string;
  levelOneRunId?: string;
  category: string;
  rank: number;
  searchId?: string;
  levelOne?: StockAnalysisView;
};

/** Trade setup handed off from the saved Level 1 recommendation. */
export type TradeRecommendation = {
  symbol: string;
  tradingDate: string;
  category: string;
  rank: number;
  levelOneRunId?: string;
  confidence: number | null;
  action: StockAnalysisView['action'];
  entry: number | null;
  stopLoss: number | null;
  target1: number | null;
  target2: number | null;
  reasoning: string;
  levelOneReasoning?: string;
};

export type RiskSettings = { capital: number; riskPercent: number };

export type TradePlan = {
  valid: boolean;
  suggestedQuantity: number;
  quantity: number;
  plannedLoss: number;
  expectedProfit: number;
  capitalRequired: number;
  rewardToRisk: number | undefined;
};

/** Review state of one stock inside an automation run. */
export type AutomationRunItem = {
  recommendation: TradeRecommendation;
  levelTwo?: LevelTwoReview;
  levelTwoFiaReasoning?: string;
  levelTwoBacktestResult?: string;
  selected: boolean;
  quantityOverride: number | null;
  fiaRequested: boolean;
  fiaReasoning: string;
  fiaSaved: boolean;
  finalReasoning: string;
  finalSaved: boolean;
  backtestStatus?: string;
  backtestResult?: string;
};

/** One automation run: the stocks sent from Stock Search on a given day and how far each got through review. */
export type AutomationRun = {
  id: string;
  tradingDate: string;
  createdAt: string;
  updatedAt: string;
  source: 'INTRADAY_LIST';
  settings: RiskSettings;
  items: AutomationRunItem[];
};

export interface AutomationDataSource {
  /** Human readable label shown on the page so nobody mistakes local data for live data. */
  readonly label: string;
  readonly live: boolean;
  /** Loads existing Level 1 recommendations without starting an AI review. */
  loadRecommendations(request: { tradingDate: string; candidates: AutomationCandidate[] }): Promise<TradeRecommendation[]>;
  reviewLevelTwo(request: { levelOneRunId: string; fiaReasoning: string; backtestResult?: string }): Promise<LevelTwoReview>;
  /** Past automation runs, newest first. */
  listRuns(): Promise<AutomationRun[]>;
  /** Create or update a run (called whenever its review state changes). */
  saveRun(run: AutomationRun): Promise<void>;
}

export function newRunItem(recommendation: TradeRecommendation): AutomationRunItem {
  return { recommendation, selected: true, quantityOverride: null, fiaRequested: false, fiaReasoning: '', fiaSaved: false, finalReasoning: '', finalSaved: false };
}

type TradeLevels = Pick<TradeRecommendation, 'action' | 'entry' | 'stopLoss' | 'target1' | 'target2'>;
type ValidTrade = { action: TradeAction; entry: number; stopLoss: number; target1: number; target2: number };

export const automationRowId = (trade: TradeRecommendation) => trade.levelOneRunId ?? trade.symbol;

export function findAutomationRun(runs: AutomationRun[], tradingDate: string, candidates: AutomationCandidate[]) {
  const selection = new Set(candidates.map(candidate => candidate.levelOneRunId ?? candidate.symbol));
  return runs.find(run => run.tradingDate === tradingDate && run.items.length === candidates.length
    && run.items.every(row => selection.has(automationRowId(row.recommendation))));
}

export function finalLevelTwoReview(row: AutomationRunItem) {
  return row.fiaSaved && row.fiaReasoning.trim() && row.levelTwoFiaReasoning === row.fiaReasoning.trim()
    ? row.levelTwo : undefined;
}

export function isValidTradeSequence(trade: TradeLevels): trade is ValidTrade {
  const { action, entry, stopLoss, target1, target2 } = trade;
  if (entry === null || stopLoss === null || target1 === null || target2 === null
      || ![entry, stopLoss, target1, target2].every(Number.isFinite) || entry <= 0) return false;
  if (action === 'BUY') return stopLoss < entry && entry < target1 && target1 <= target2;
  return action === 'SELL' && stopLoss > entry && entry > target1 && target1 >= target2;
}

/** Per-trade size constrained by both capital and risk budget. */
export function suggestedQuantity(trade: TradeLevels, settings: RiskSettings): number {
  if (!isValidTradeSequence(trade)) return 0;
  const capital = Math.max(0, settings.capital || 0);
  const stopDistance = Math.abs(trade.entry - trade.stopLoss);
  return Math.max(0, Math.min(Math.floor(riskBudget(settings) / stopDistance), Math.floor(capital / trade.entry)));
}

export function tradePlan(trade: TradeRecommendation, settings: RiskSettings, quantityOverride: number | null = null): TradePlan {
  if (!isValidTradeSequence(trade)) return {
    valid: false, suggestedQuantity: 0, quantity: 0, plannedLoss: 0, expectedProfit: 0,
    capitalRequired: 0, rewardToRisk: undefined,
  };
  const suggested = suggestedQuantity(trade, settings);
  const quantity = quantityOverride ?? suggested;
  const stopDistance = Math.abs(trade.entry - trade.stopLoss);
  const reward = Math.abs(trade.target1 - trade.entry);
  return { valid: true, suggestedQuantity: suggested, quantity, plannedLoss: quantity * stopDistance,
    expectedProfit: quantity * reward, capitalRequired: quantity * trade.entry, rewardToRisk: reward / stopDistance };
}

export function riskBudget(settings: RiskSettings): number {
  return Math.max(0, settings.capital || 0) * Math.max(0, settings.riskPercent || 0) / 100;
}

export function validRiskSettings(settings: RiskSettings): boolean {
  return settings.capital > 0 && settings.riskPercent > 0 && settings.riskPercent <= 100;
}

function levelOneRecommendation(candidate: AutomationCandidate, tradingDate: string, view?: StockAnalysisView): TradeRecommendation {
  return {
    symbol: candidate.symbol, category: candidate.category, rank: candidate.rank, tradingDate,
    levelOneRunId: candidate.levelOneRunId, confidence: null, action: view?.action ?? 'UNAVAILABLE',
    entry: view?.entryPrice ?? null, stopLoss: view?.stopLoss ?? null,
    target1: view?.target1 ?? null, target2: view?.target2 ?? null,
    reasoning: view?.summary ?? 'Saved Level 1 recommendation is unavailable.',
    levelOneReasoning: view?.summary,
  };
}

export function createLocalAutomationDataSource(userId: string, accessToken?: string): AutomationDataSource {
  const key = `predictiveedge.automation.runs.${userId}`;
  const read = (): AutomationRun[] => {
    try { const value = localStorage.getItem(key); return value ? JSON.parse(value) as AutomationRun[] : []; }
    catch { return []; }
  };
  return {
    label: 'Automation runs are saved in this browser. Level 2 runs on request.',
    live: false,
    async loadRecommendations({ tradingDate, candidates }) {
      return Promise.all(candidates.map(async candidate => {
        let view = candidate.levelOne;
        if (accessToken && candidate.searchId) {
          // GET reads the exact stored recommendation. It does not generate a view or call a model.
          const saved = await loadStockAnalysisViews(accessToken, candidate.searchId, candidate.symbol)
            .catch(() => []);
          view = saved.find(item => item.horizon === 'INTRADAY') ?? view;
        }
        return levelOneRecommendation(candidate, tradingDate, view);
      }));
    },
    async reviewLevelTwo({ levelOneRunId, fiaReasoning, backtestResult }) {
      if (!accessToken) throw new Error('Sign in to request Level 2 analysis.');
      if (!fiaReasoning.trim()) throw new Error('Save the FIA review before running Level 2.');
      return runLevelTwoReview(accessToken, levelOneRunId, fiaReasoning, backtestResult);
    },
    async listRuns() {
      return read().sort((left, right) => right.createdAt.localeCompare(left.createdAt));
    },
    async saveRun(run) {
      const runs = [run, ...read().filter((item) => item.id !== run.id)].slice(0, 100);
      localStorage.setItem(key, JSON.stringify(runs));
    },
  };
}

/** Single swap point for the backend implementation. */
export function createAutomationDataSource(userId: string, accessToken: string): AutomationDataSource {
  return createLocalAutomationDataSource(userId, accessToken);
}
