import { describe, expect, it, vi } from 'vitest';
import { AutomationRun, createLocalAutomationDataSource, dailyAutomationRun, finalLevelTwoReview, findAutomationRun,
  isValidTradeSequence, newRunItem, suggestedQuantity, tradePlan, TradeRecommendation } from './automation';

const buy: TradeRecommendation = { symbol: 'ICICIBANK', tradingDate: '2026-11-23', category: 'VWAP Breakout', rank: 1, confidence: 86, action: 'BUY', entry: 1616, stopLoss: 1607, target1: 1630, target2: 1640, reasoning: '' };
const sell: TradeRecommendation = { ...buy, symbol: 'RELIANCE', action: 'SELL', entry: 1460, stopLoss: 1472, target1: 1442, target2: 1430 };

describe('automation trade plan', () => {
  it('validates the stop and target order for each direction', () => {
    expect(isValidTradeSequence(buy)).toBe(true);
    expect(isValidTradeSequence(sell)).toBe(true);
    expect(isValidTradeSequence({ ...buy, stopLoss: 1620 })).toBe(false);
    expect(isValidTradeSequence({ ...sell, target1: 1470 })).toBe(false);
  });

  it('sizes by the smaller of risk budget and available capital', () => {
    // risk budget 1000 / stop 9 = 111, capital 100000 / 1616 = 61
    expect(suggestedQuantity(buy, { capital: 100000, riskPercent: 1 })).toBe(61);
    // risk budget 100 / stop 9 = 11
    expect(suggestedQuantity(buy, { capital: 100000, riskPercent: 0.1 })).toBe(11);
    expect(suggestedQuantity({ ...buy, stopLoss: 1700 }, { capital: 100000, riskPercent: 1 })).toBe(0);
  });

  it('computes profit, risk and reward to risk with a quantity override', () => {
    const plan = tradePlan(sell, { capital: 100000, riskPercent: 1 }, 10);
    expect(plan.quantity).toBe(10);
    expect(plan.plannedLoss).toBe(120);
    expect(plan.expectedProfit).toBe(180);
    expect(plan.rewardToRisk).toBeCloseTo(1.5);
  });

  it('loads saved Level 1 recommendations without calling Level 2', async () => {
    const calls = vi.fn(async () => Response.json([{
      horizon: 'INTRADAY', status: 'COMPLETE', action: 'SELL', summary: 'Saved Level 1 setup.',
      confirmation: 'Check the five-minute close before 14:45 IST.', risk: 'Cancel after a close above resistance.',
      entryPrice: 801, stopLoss: 807, target1: 790, target2: 780,
    }]));
    vi.stubGlobal('fetch', calls);
    try {
      const result = await createLocalAutomationDataSource('test-user', 'token').loadRecommendations({
        tradingDate: '2026-11-23', candidates: [
          { symbol: 'SBIN', category: 'Top Losers', rank: 1, searchId: 'search', levelOneRunId: 'run' },
          { symbol: 'TCS', category: 'Top Gainers', rank: 2 },
        ],
      });
      expect(calls).toHaveBeenCalledExactlyOnceWith(
        '/api/chart-intelligence/v1/stock-analysis-views/search/SBIN', expect.objectContaining({ method: 'GET' }));
      expect(result[0]).toMatchObject({ action: 'SELL', entry: 801, stopLoss: 807, target1: 790,
        target2: 780, reasoning: 'Saved Level 1 setup.', levelOneRunId: 'run',
        levelOneReasoning: 'Saved Level 1 setup.\n\nCheck the five-minute close before 14:45 IST.\n\nCancel after a close above resistance.' });
      expect(result[1]).toMatchObject({ action: 'UNAVAILABLE', entry: null, stopLoss: null, target1: null });
      expect(suggestedQuantity(result[1], { capital: 100000, riskPercent: 1 })).toBe(0);
    } finally { vi.unstubAllGlobals(); }
  });

  it('keeps conditional prices visible without sizing a pending entry', async () => {
    const [recommendation] = await createLocalAutomationDataSource('test-user').loadRecommendations({
      tradingDate: buy.tradingDate,
      candidates: [{ symbol: buy.symbol, category: buy.category, rank: 1, levelOne: {
        horizon: 'INTRADAY', status: 'COMPLETE', action: 'CONDITIONAL_BUY', summary: 'Retest pending.',
        entryPrice: 100, entryRange: { minimum: 99, maximum: 101 }, stopLoss: 90, target1: 125, target2: 130,
        confirmation: 'A completed five-minute bar holds the retest before 15:30 IST.',
        risk: 'A close below support cancels the plan.', generatedAt: buy.tradingDate, evidence: [], warnings: [],
      } }],
    });

    expect(recommendation).toMatchObject({
      action: 'CONDITIONAL_BUY', entry: 100, stopLoss: 90, target1: 125, target2: 130,
    });
    expect(recommendation.levelOneReasoning).toContain('Entry range ₹99–₹101');
    expect(recommendation.levelOneReasoning).toContain('A completed five-minute bar holds the retest before 15:30 IST.');
    expect(tradePlan(recommendation, { capital: 100000, riskPercent: 1 })).toMatchObject({ valid: false, quantity: 0 });
  });

  it('requires saved FIA input and sends the backtest only when supplied', async () => {
    const calls = vi.fn(async () => Response.json({ recommendation: 'WAIT' }));
    vi.stubGlobal('fetch', calls);
    try {
      const source = createLocalAutomationDataSource('test-user', 'token');
      await expect(source.reviewLevelTwo({ levelOneRunId: 'first', fiaReasoning: ' ' })).rejects.toThrow('Save the FIA review');
      expect(calls).not.toHaveBeenCalled();
      await source.reviewLevelTwo({ levelOneRunId: 'first', fiaReasoning: 'FIA noted weak volume.' });
      await source.reviewLevelTwo({ levelOneRunId: 'second', fiaReasoning: 'FIA noted weak volume.', backtestResult: '40 trades.' });
      expect(calls).toHaveBeenNthCalledWith(1, '/api/chart-intelligence/v1/analysis-history/first/advanced',
        expect.objectContaining({ method: 'POST', body: JSON.stringify({ manuallyRequested: true, fiaReasoning: 'FIA noted weak volume.' }) }));
      expect(calls).toHaveBeenNthCalledWith(2, '/api/chart-intelligence/v1/analysis-history/second/advanced',
        expect.objectContaining({ method: 'POST',
          body: JSON.stringify({ manuallyRequested: true, fiaReasoning: 'FIA noted weak volume.', backtestResult: '40 trades.' }) }));
    } finally { vi.unstubAllGlobals(); }
  });

  it('restores the latest completed review and the latest saved FIA independently across the trading day', async () => {
    const storage = new Map<string, string>();
    vi.stubGlobal('localStorage', { getItem: (key: string) => storage.get(key), setItem: (key: string, value: string) => storage.set(key, value) });
    try {
      const source = createLocalAutomationDataSource('test-user');
      const recommendation = { ...buy, levelOneRunId: 'saved-level-one' };
      const levelTwo = { modelId: 'model', generatedAt: '2026-11-23T09:00:00Z', confidencePercent: 80,
        recommendation: 'WAIT', rationale: 'Confirmation is pending.', enhancements: [], risks: [] };
      const row = { ...newRunItem(recommendation), fiaSaved: true, fiaReasoning: 'Weak volume.',
        levelTwo, levelTwoFiaReasoning: 'Weak volume.', backtestResult: '40 trades.' };
      const run: AutomationRun = { id: 'run', tradingDate: buy.tradingDate, createdAt: levelTwo.generatedAt,
        updatedAt: levelTwo.generatedAt, source: 'INTRADAY_LIST', settings: { capital: 100000, riskPercent: 1 }, items: [row] };
      await source.saveRun(run);
      const restored = findAutomationRun(await source.listRuns(), buy.tradingDate, [recommendation]);
      expect(restored?.items).toEqual([row]);
      expect(finalLevelTwoReview(restored!.items[0])).toEqual(levelTwo);
      const newerFia = { ...row, levelTwo: undefined, fiaReasoning: 'New FIA review.' };
      const unrelated = { ...newRunItem(sell) };
      const newerRun = { ...run, id: 'newer', updatedAt: '2026-11-23T11:00:00Z', items: [newerFia, unrelated] };
      const oldDay = { ...run, tradingDate: '2026-11-22', items: [{ ...row, recommendation: { ...recommendation, symbol: 'OLD' } }] };
      const remote = { ...row, fiaReasoning: 'FIA used on the server.', fiaSavedAt: undefined,
        levelTwoFiaReasoning: 'FIA used on the server.',
        levelTwo: { ...levelTwo, generatedAt: '2026-11-23T10:00:00Z', recommendation: 'NO TRADE' } };
      const daily = dailyAutomationRun(buy.tradingDate, [newerRun, restored!, oldDay], [remote]);
      expect(daily?.items.map(item => item.recommendation.symbol)).toEqual([buy.symbol, sell.symbol]);
      expect(daily?.items[0].fiaReasoning).toBe('New FIA review.');
      expect(daily?.items[0].levelTwoFiaReasoning).toBe('FIA used on the server.');
      expect(finalLevelTwoReview(daily!.items[0])?.recommendation).toBe('NO TRADE');
      expect(dailyAutomationRun(buy.tradingDate, [], [remote])?.items[0].levelTwo).toEqual(remote.levelTwo);
    } finally { vi.unstubAllGlobals(); }
  });
});
