import { expect, it } from 'vitest';
import { levelOneFiaPrompt } from './LevelOneFiaReviewCard';

it('asks FIA for exactly one candle interval based on the IST cutoff', () => {
  const selection = { symbol: 'SBIN', category: 'Top Gainers', date: '2026-12-10' };

  for (const time of ['05:59:59.999Z', '06:00:00.000Z']) {
    const prompt = levelOneFiaPrompt(selection, new Date('2026-12-10T' + time));
    expect(prompt).toContain('Use the 3-minute timeframe');
    expect(prompt).not.toContain('5-minute');
  }
  const afternoon = levelOneFiaPrompt(selection, new Date('2026-12-10T06:00:00.001Z'));
  expect(afternoon).toContain('Use the 5-minute timeframe');
  expect(afternoon).not.toContain('3-minute');
});
