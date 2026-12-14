import { expect, it } from 'vitest';
import { levelOneFiaPrompt } from './LevelOneFiaReviewCard';

it('asks FIA for exactly one candle interval based on the IST cutoff', () => {
  const selection = { symbol: 'SBIN', category: 'Top Gainers', date: '2026-12-10' };

  for (const time of ['05:59:59.999Z', '06:00:00.000Z']) {
    const prompt = levelOneFiaPrompt(selection, new Date('2026-12-10T' + time));
    expect(prompt).toContain('NSE:SBIN-EQ chart on the 3-minute timeframe for 10 Dec 2026');
    expect(prompt).not.toContain('5-minute');
  }
  const afternoon = levelOneFiaPrompt(selection, new Date('2026-12-10T06:00:00.001Z'));
  expect(afternoon).toContain('on the 5-minute timeframe');
  expect(afternoon).not.toContain('3-minute');
});

it('asks for negative values in words and no fundamentals', () => {
  const prompt = levelOneFiaPrompt({ symbol: 'SBIN', category: 'Top Gainers', date: '2026-12-10' },
    new Date('2026-12-10T08:00:00Z'));
  expect(prompt).toContain('Write negative values in words');
  expect(prompt).toContain('Trend, Momentum, Participation, Range & Triggers, News & Events');
  expect(prompt).not.toMatch(/Financials|Valuation/);
});
