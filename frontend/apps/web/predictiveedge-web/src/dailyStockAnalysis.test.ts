import { expect, it } from 'vitest';
import { updateDailyAnalysis } from './dailyStockAnalysis';

it('keeps analyses across stocks and screeners and refreshes only the matching shortlist entry', () => {
  const previous = { symbol: 'INFY', category: 'Top Gainers', levelOneRunId: 'one', addedAt: '10:00' };
  const otherStock = { ...previous, symbol: 'TCS', levelOneRunId: 'two' };
  const otherScreener = { ...previous, category: 'Volume Gainers', levelOneRunId: 'three' };
  const latest = { ...previous, levelOneRunId: 'four', addedAt: '11:00' };

  const next = updateDailyAnalysis({
    analyzed: [previous, otherStock, otherScreener],
    shortlist: [previous, otherScreener],
  }, latest);

  expect(next.analyzed).toEqual([otherStock, otherScreener, latest]);
  expect(next.shortlist).toEqual([{ ...latest, addedAt: previous.addedAt }, otherScreener]);
});
