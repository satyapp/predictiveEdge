import { FormEvent, useEffect, useRef, useState } from 'react';
import { authenticatedFetch } from './auth';

type Selection = { symbol: string; category: string; date: string };
type LevelOneFiaMetadata = {
  reviewType: 'STOCK_RESEARCH';
  symbol: string;
  analysisDate: string;
};
export type LevelOneFiaReview = LevelOneFiaMetadata & { fiaResponse: string };
export type LegacyLevelOneFiaReview = LevelOneFiaMetadata & {
  sections: Record<string, { text: string; sourceSections: string[]; limitations: string[] }>;
};

const timeframeCutoff = (date: string) => Date.parse(date + 'T11:30:00+05:30');

const months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
const displayDate = (date: string) => {
  const [year, month, day] = date.split('-').map(Number);
  return `${day} ${months[month - 1]} ${year}`;
};

/**
 * The intraday FIA prompt. FIA reads one chart timeframe reliably, and copying its answer drops minus and dash
 * symbols, so the prompt asks for one timeframe and for negative values in words.
 */
export function levelOneFiaPrompt({ symbol, date }: Selection, requestedAt = new Date()) {
  const candleMinutes = requestedAt.getTime() <= timeframeCutoff(date) ? 3 : 5;
  return [
    `Intraday Analysis: Analyze the NSE:${symbol}-EQ chart on the ${candleMinutes}-minute timeframe for ${displayDate(date)} (India time).`,
    'Trend: price, EMA 9, EMA 21, VWAP and DMI/ADX 14. Give each value and whether price is above or below it. State which side leads, plus DI or minus DI, and the trend strength.',
    'Momentum: RSI 14, ROC 12 and MACD (12,26,9) with signal and histogram.',
    'Participation: last candle volume against the 20-candle average, and the last 10 candles against the 10 before.',
    'Range & Triggers: today\'s open, high and low, the current trading range and how long it has held, the price that would confirm a bullish move, and the price that would confirm a bearish move.',
    'News & Events: news about this company only from the last 3 days, with date, and any event today or the next trading day. Say "none found" if there is none. Ignore other companies with similar names.',
    'Rules: Give the India time of the latest completed candle. Never use a minus or dash symbol. Write negative values in words, for example "minus DI 33.8", "MACD minus 0.57", "ROC minus 0.30%", "down 3.19%", "0.39% below price", and ranges as "131.15 to 132.66". Report readings only; do not give a buy or sell call.',
    'Answer in plain text with these headings in order: Trend, Momentum, Participation, Range & Triggers, News & Events.',
  ].join('\n\n');
}

const root = '/api/chart-intelligence/v1/level-one-fia-reviews';

async function readReview(response: Response) {
  if (!response.ok) {
    const error = await response.json().catch(() => ({})) as { message?: string; fieldErrors?: { message?: string }[] };
    throw new Error(error.fieldErrors?.find(field => field.message)?.message ?? error.message
      ?? `FIA review request failed (HTTP ${response.status}).`);
  }
  if (response.status === 204) return undefined;
  return response.json() as Promise<LevelOneFiaReview>;
}

export async function loadLevelOneFiaReview(accessToken: string, selection: Selection, signal: AbortSignal) {
  return readReview(await authenticatedFetch(`${root}?${new URLSearchParams(selection)}`, {
    signal, headers: { Authorization: `Bearer ${accessToken}` },
  }));
}

export function LevelOneFiaReviewCard({ accessToken, selection, savedReview, loading, loadError, onSaved, onClose, onSavingChange }: {
  accessToken: string; selection: Selection; onClose: () => void; onSavingChange: (saving: boolean) => void;
  savedReview?: LevelOneFiaReview; loading: boolean; loadError?: string; onSaved: (review: LevelOneFiaReview) => void;
}) {
  const { symbol, category, date } = selection;
  const promptField = useRef<HTMLTextAreaElement>(null);
  const [draft, setDraft] = useState<string>();
  const [saving, setSaving] = useState(false);
  const [notice, setNotice] = useState('');
  const [error, setError] = useState('');
  const [promptTime, setPromptTime] = useState(() => new Date());
  useEffect(() => {
    const remaining = timeframeCutoff(date) - Date.now();
    if (remaining < 0) return;
    const timer = window.setTimeout(() => setPromptTime(new Date()), remaining + 1);
    return () => window.clearTimeout(timer);
  }, [date]);

  const response = draft ?? savedReview?.fiaResponse ?? '';
  const prompt = levelOneFiaPrompt(selection, promptTime);
  async function copyPrompt() {
    const now = new Date();
    setPromptTime(now);
    try {
      await navigator.clipboard.writeText(levelOneFiaPrompt(selection, now));
      setNotice('Prompt copied.');
    } catch {
      promptField.current?.focus();
      promptField.current?.select();
      setNotice('Prompt selected. Use Ctrl+C to copy.');
    }
  }

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (loading || saving || !response.trim()) return;
    setSaving(true);
    onSavingChange(true);
    setError('');
    setNotice('');
    try {
      const saved = await readReview(await authenticatedFetch(root, {
        method: 'POST', headers: { Authorization: `Bearer ${accessToken}`, 'Content-Type': 'application/json' },
        body: JSON.stringify({ ...selection, response }),
      }));
      if (!saved?.fiaResponse.trim()) throw new Error('PredictiveEdge did not confirm that the FIA review was saved.');
      onSaved(saved);
      setDraft(undefined);
      setNotice(`FIA review saved for ${symbol}. It will be included when you run Level 1.`);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : 'The FIA review could not be saved.');
    } finally {
      setSaving(false);
      onSavingChange(false);
    }
  }

  return <section className="ss-card ss-fia-card" aria-labelledby="ss-fia-title">
    <header><span>✦</span><h2 id="ss-fia-title">Level 1 FIA Review</h2>
      <button type="button" className="ss-view-button" onClick={onClose} disabled={saving} aria-label="Close Level 1 FIA Review">×</button>
    </header>
    <form onSubmit={event => void save(event)}>
      <p><b>{symbol}</b> · {category} · {date}</p>
      <label>Prompt to copy<textarea ref={promptField} readOnly rows={5} value={prompt} /></label>
      <div className="ss-fia-actions">
        <button type="button" className="ss-view-button" onClick={() => void copyPrompt()}>Copy Prompt</button>
        <a className="ss-view-button" href="https://fyers.in/web/fia" target="_blank" rel="noopener noreferrer">FIA Review ↗</a>
      </div>
      <label>FIA response<textarea rows={6} value={response} onChange={event => setDraft(event.target.value)}
        disabled={loading || saving} maxLength={24000} placeholder="Paste the FYERS FIA response text here" /></label>
      <button type="submit" className="ss-primary" disabled={loading || saving || !response.trim()}>
        {saving ? 'Saving…' : 'Save FIA Review'}
      </button>
      {loading && <p role="status">Loading saved FIA review…</p>}
      {notice && <p role="status">{notice}</p>}
      {(error || loadError) && <p className="ss-view-warning" role="alert">{error || loadError}</p>}
    </form>
  </section>;
}
