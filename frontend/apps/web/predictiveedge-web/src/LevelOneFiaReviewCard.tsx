import { FormEvent, useEffect, useRef, useState } from 'react';
import { authenticatedFetch } from './auth';

type Selection = { symbol: string; category: string; date: string };
const sections = ['Scorecard', 'Snapshot', 'Technicals', 'Financials', 'Valuation', 'Strengths & Weaknesses',
  'News & Catalysts', 'Key Divergence', 'Bottom Line'];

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

export function levelOneFiaPrompt({ symbol, date }: Selection, requestedAt = new Date()) {
  const candleMinutes = requestedAt.getTime() <= timeframeCutoff(date) ? 3 : 5;
  return [
    `Provide stock research for NSE:${symbol}-EQ for ${date} (India time).`,
    'Use only available data for this stock. Give the as-of date and timeframe for every figure and India time for intraday timestamps when available. Do not guess a figure or its timeframe.',
    'Snapshot: Last traded price and timestamp, plus 1-day and 1-week price change, period high and period low.',
    'Technicals: Use the ' + candleMinutes + '-minute timeframe. If it is unavailable, state that explicitly. Give the bullish and bearish counts separately for oscillators and moving averages, and RSI, MACD, EMA and SMA with the displayed periods. Give Classic pivot P and R1–R5 / S1–S5, stating the pivot period when known. Mark incomplete readings.',
    'For the other sections, summarize available facts, including reporting periods and dated catalysts. State any missing or uncertain information. Keep each section concise.',
    `Answer in plain text using these headings in order: ${sections.join(', ')}.`,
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
