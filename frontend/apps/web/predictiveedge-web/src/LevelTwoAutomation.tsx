import { useEffect, useRef, useState } from 'react';
import { LevelTwoReview, runLevelTwoReview } from './analysisHistory';
import { AutomationCandidate } from './automation';
import './automation-workspace.css';

export function LevelTwoDetails({ review }: { review: LevelTwoReview }) {
  return <>
    <p><strong>{review.recommendation}</strong> · Confidence {review.confidencePercent}% · {review.modelId}</p>
    <p>{review.rationale}</p>
    {review.enhancements.length > 0 && <><h4>Review findings</h4><ul>{review.enhancements.map((item, index) => <li key={index}>{item}</li>)}</ul></>}
    {review.risks.length > 0 && <><h4>Risks</h4><ul>{review.risks.map((item, index) => <li key={index}>{item}</li>)}</ul></>}
  </>;
}

type Outcome = { review: LevelTwoReview } | { error: string };

export function LevelTwoAutomation({ accessToken, candidates, onOpenStockSearch, onOpenHistory }: {
  accessToken: string; candidates: AutomationCandidate[]; onOpenStockSearch: () => void; onOpenHistory: () => void;
}) {
  const [outcomes, setOutcomes] = useState<Record<string, Outcome>>({});
  const [running, setRunning] = useState(true);
  const [attempt, setAttempt] = useState(0);
  const batch = useRef<Promise<void> | undefined>(undefined);
  const results = useRef<Record<string, Outcome>>({});

  useEffect(() => {
    let active = true;
    const run = async () => {
      for (const candidate of candidates) {
        const id = candidate.levelOneRunId;
        if (!id || (results.current[id] && 'review' in results.current[id])) continue;
        let outcome: Outcome;
        try { outcome = { review: await runLevelTwoReview(accessToken, id) }; }
        catch (failure) { outcome = { error: failure instanceof Error ? failure.message : 'Level 2 review failed.' }; }
        results.current = { ...results.current, [id]: outcome };
        setOutcomes(results.current);
      }
    };
    // Share the in-flight batch across effect replays.
    batch.current ??= run();
    void batch.current.then(() => {
      if (!active) return;
      batch.current = undefined;
      setOutcomes(results.current);
      setRunning(false);
    });
    return () => { active = false; };
  }, [accessToken, candidates, attempt]);

  return <div className="automation-workspace-page">
    <nav className="aw-views" aria-label="Automation"><button type="button" onClick={onOpenHistory}>Analysis History</button>
      <button type="button" onClick={onOpenStockSearch}>Stock Search →</button></nav>
    <section className="aw-card aw-analysis-archive"><header><h2>Level 2 AI Review</h2></header>
      {running && <p role="status">Reviewing stocks one at a time…</p>}
      {candidates.map(candidate => {
        const outcome = candidate.levelOneRunId ? outcomes[candidate.levelOneRunId] : undefined;
        return <article key={candidate.levelOneRunId ?? `${candidate.category}:${candidate.symbol}`}>
          <h3>{candidate.symbol} · {candidate.category}</h3>
          {!candidate.levelOneRunId ? <p role="alert">This stock needs a saved Level 1 analysis.</p>
            : !outcome ? <p>Pending</p> : 'error' in outcome ? <p role="alert">{outcome.error}</p>
            : <LevelTwoDetails review={outcome.review} />}
        </article>;
      })}
      {!running && Object.values(outcomes).some(outcome => 'error' in outcome) &&
        <button type="button" className="aw-primary" onClick={() => { setRunning(true); setAttempt(value => value + 1); }}>Retry failed reviews</button>}
    </section>
  </div>;
}
