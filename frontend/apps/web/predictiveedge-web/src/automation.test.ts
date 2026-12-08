import { describe, expect, it, vi } from 'vitest';
import { createLocalAutomationDataSource, isValidTradeSequence, suggestedQuantity, tradePlan, TradeRecommendation } from './automation';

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
        target2: 780, reasoning: 'Saved Level 1 setup.', levelOneRunId: 'run' });
      expect(result[1]).toMatchObject({ action: 'UNAVAILABLE', entry: null, stopLoss: null, target1: null });
      expect(suggestedQuantity(result[1], { capital: 100000, riskPercent: 1 })).toBe(0);
    } finally { vi.unstubAllGlobals(); }
  });

  it('sends only the explicitly requested Level 2 review and optional saved FIA input', async () => {
    const calls = vi.fn(async () => Response.json({ recommendation: 'WAIT' }));
    vi.stubGlobal('fetch', calls);
    try {
      const source = createLocalAutomationDataSource('test-user', 'token');
      await source.reviewLevelTwo({ levelOneRunId: 'first' });
      await source.reviewLevelTwo({ levelOneRunId: 'second', fiaReasoning: 'FIA noted weak volume.' });
      expect(calls).toHaveBeenNthCalledWith(1, '/api/chart-intelligence/v1/analysis-history/first/advanced',
        expect.objectContaining({ method: 'POST', body: JSON.stringify({ manuallyRequested: true }) }));
      expect(calls).toHaveBeenNthCalledWith(2, '/api/chart-intelligence/v1/analysis-history/second/advanced',
        expect.objectContaining({ method: 'POST',
          body: JSON.stringify({ manuallyRequested: true, fiaReasoning: 'FIA noted weak volume.' }) }));
    } finally { vi.unstubAllGlobals(); }
  });
});
