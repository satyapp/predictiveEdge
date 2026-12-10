import { useEffect, useState } from 'react';
import { AnalysisHistoryDetail, AnalysisHistorySummary, loadAnalysisHistory, loadAnalysisHistoryDetail, SavedPreOpenLevelTwo } from './analysisHistory';
import { LevelTwoDetails } from './LevelTwoDetails';

function PreOpenPlans({ report, onOpenLevelOne }: { report: SavedPreOpenLevelTwo; onOpenLevelOne: (runId: string) => void }) {
  const { run } = report;
  const plans = 'plan' in run ? [run.plan] : run.plans;
  return <>
    {plans.map((plan) => <article key={plan.symbol}>
      <h3>Level 2 · {plan.symbol} · {plan.decision.replace('_', ' ')}</h3>
      <p>Scalping window {run.windowStart} to {run.windowEnd} IST</p>
      {plan.decision !== 'NO_TRADE' && <p>Entry ₹{plan.entry} · Stop ₹{plan.stopLoss} · Target ₹{plan.target} · Reward : risk {plan.riskReward}</p>}
      {plan.levelOneConflict && plan.levelOneBias && <p><b>Conflicts with Level 1 ({plan.levelOneBias.replace('_', ' ')}):</b> {plan.levelOneConflict}</p>}
      <p>Trigger: {plan.trigger}</p><p>Why: {plan.rationale}</p><p>Risk: {plan.risk}</p>
    </article>)}
    <button className="aw-secondary" onClick={() => onOpenLevelOne(report.levelOneRunId)}>Open source Level 1 analysis</button>
  </>;
}

export function AnalysisHistoryPage({ accessToken }: { accessToken: string }) {
  const [date, setDate] = useState('');
  const [category, setCategory] = useState('');
  const [offset, setOffset] = useState(0);
  const [runs, setRuns] = useState<AnalysisHistorySummary[]>([]);
  const [runId, setRunId] = useState('');
  const [detail, setDetail] = useState<AnalysisHistoryDetail>();
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [detailError, setDetailError] = useState('');
  useEffect(() => {
    let active = true;
    setLoading(true); setError('');
    void loadAnalysisHistory(accessToken, offset, date, category)
      .then(result => { if (active) setRuns(result); })
      .catch(failure => { if (active) setError(failure.message); })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [accessToken, offset, date, category]);
  useEffect(() => {
    setDetail(undefined); setDetailError('');
    if (!runId) return;
    let active = true;
    void loadAnalysisHistoryDetail(accessToken, runId)
      .then(result => { if (active) setDetail(result); })
      .catch(failure => { if (active) setDetailError(failure.message); });
    return () => { active = false; };
  }, [accessToken, runId]);
  const grouped = new Map<string, Map<string, AnalysisHistorySummary[]>>();
  for (const run of runs) {
    const categories = grouped.get(run.tradingDate) ?? new Map<string, AnalysisHistorySummary[]>();
    const entries = categories.get(run.category) ?? [];
    entries.push(run);
    categories.set(run.category, entries);
    grouped.set(run.tradingDate, categories);
  }

  return <div className="automation-workspace-page">
    <section className="aw-card aw-analysis-archive"><header><h2>Analysis History</h2></header>
      <div className="aw-analysis-filters">
        <label className="aw-field">Trading date<input type="date" value={date} onChange={event => { setDate(event.target.value); setOffset(0); setRunId(''); }} /></label>
        <label className="aw-field">Screener category<input value={category} placeholder="e.g. Top Gainers"
          onChange={event => { setCategory(event.target.value); setOffset(0); setRunId(''); }} /></label>
      </div>
      {error && <p role="alert">{error}</p>}
      {loading ? <p role="status">Loading analysis history…</p> : !error && <>
        {runs.length === 0 && <p>No saved runs match these filters.</p>}
        {[...grouped].sort(([left], [right]) => right.localeCompare(left)).map(([tradingDate, categories]) => <section key={tradingDate}>
          <h3>{tradingDate}</h3>
          {[...categories].map(([label, entries]) => <div key={label}>
            <h4>{label}</h4>
            <ul>{entries.map(run => <li key={run.runId}><button type="button" className="aw-secondary"
              onClick={() => setRunId(run.runId)} aria-pressed={runId === run.runId}>
              {run.resultKind === 'LEVEL_TWO' || run.resultKind === 'PRE_OPEN_SCALP_LEVEL_TWO' ? 'Level 2' : run.resultKind === 'LEVEL_ONE_FIA' ? 'Level 1 FIA' : 'Level 1'} · {run.candidateCount} stocks · {
                new Date(run.createdAt).toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata' })} IST
            </button></li>)}</ul>
          </div>)}
        </section>)}
        {offset > 0 && <button className="aw-secondary" onClick={() => { setOffset(offset - 50); setRunId(''); }}>Previous page</button>}
        {runs.length === 50 && <button className="aw-secondary" onClick={() => { setOffset(offset + 50); setRunId(''); }}>Next page</button>}
      </>}
    </section>
    {runId && <section className="aw-card aw-analysis-archive" aria-live="polite">
      <header><h2>Saved analysis details</h2></header>
      {detailError ? <p role="alert">{detailError}</p> : !detail ? <p>Loading details…</p> : <>
        <p>{detail.tradingDate} · {detail.category} · {detail.stageOneModel}</p>
        {'review' in detail.result ? <>
          <h3>Level 2 · {detail.result.symbols.join(', ')}</h3>
          <LevelTwoDetails review={detail.result.review} />
          {detail.result.fiaReasoning && <p>FIA input: {detail.result.fiaReasoning}</p>}
          {detail.result.backtestResult && <p>Backtest result used: {detail.result.backtestResult}</p>}
          <button className="aw-secondary" onClick={() => { if ('review' in detail.result) setRunId(detail.result.levelOneRunId); }}>Open source Level 1 analysis</button>
        </> : 'fiaResponse' in detail.result ? <>
          <h3>Level 1 FIA Review · {detail.result.symbol}</h3>
          <p style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>{detail.result.fiaResponse}</p>
        </> : 'sections' in detail.result ? <>
          <h3>Level 1 FIA Review · {detail.result.symbol}</h3>
          {Object.entries(detail.result.sections).map(([name, section]) => <article key={name}>
            <h4>{name}</h4><p>{section.text}</p>
            {section.sourceSections.length > 0 && <p>Source sections: {section.sourceSections.join(', ')}</p>}
            {section.limitations.map((limitation, index) => <p key={index}>{limitation}</p>)}
          </article>)}
        </> : 'stocks' in detail.result ? <>
          <h3>Level 1 · Pre-open ranking</h3>
          {detail.result.stocks.map(({ rank, mover, bias, score, analysis }) => <article key={mover.symbol}>
            <h4>#{rank} {mover.symbol} · {bias.replace('_', ' ')}</h4>
            <p>Pre-open ₹{mover.preOpenPrice} ({mover.percentChange}%) · Score {score}</p><p>{analysis}</p>
          </article>)}
        </> : 'run' in detail.result ? <PreOpenPlans report={detail.result} onOpenLevelOne={setRunId} />
        : 'ollama' in detail.result && detail.result.ollama ? <>
          <h3>Level 1</h3><p>{detail.result.ollama.overview}</p>
          {detail.result.ollama.candidates.map(candidate => <article key={candidate.symbol}>
            <h4>{candidate.symbol} · {candidate.stance.replaceAll('_', ' ')}</h4>
            <p>{candidate.thesis}</p><p>{candidate.confirmation}</p><p>{candidate.risk}</p>
          </article>)}
          {detail.result.ollama.cautions.map((warning, index) => <p key={index}>{warning}</p>)}
        </> : <p>{detail.fileName} · {detail.candidateCount} stocks</p>}
        <details><summary>Full saved report</summary><pre style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>{JSON.stringify(detail.result, null, 2)}</pre></details>
      </>}
    </section>}
  </div>;
}
