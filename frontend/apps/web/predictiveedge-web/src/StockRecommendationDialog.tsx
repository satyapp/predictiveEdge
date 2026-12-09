import { useEffect, useRef, useState } from 'react';
import { AnalysisHorizon, FreshStockViews, generateStockAnalysisView, horizonLabels, loadStockAnalysisViews, StockAnalysisView } from './stockAnalysisViews';
import './stock-recommendation.css';

const horizons = Object.keys(horizonLabels) as AnalysisHorizon[];
const actions = { BUY: 'Buy', SELL: 'Sell', CONDITIONAL_BUY: 'Conditional buy', CONDITIONAL_SELL: 'Conditional sell',
  WAIT: 'Wait', NO_TRADE: 'No trade', INSUFFICIENT_DATA: 'Insufficient data', UNAVAILABLE: 'Recommendation unavailable' };
const statuses = { COMPLETE: 'Complete', PARTIAL: 'Partial analysis', EVIDENCE_ONLY: 'Evidence only' };
const responses = {
  NOT_REQUESTED: 'No request sent to AI', REQUEST_FAILED: 'Provider did not return a usable completion',
  RECEIVED: 'AI responded, but no recommendation was validated', VALIDATED: 'AI response received and validated',
  UNKNOWN: 'No AI response status was received by the browser',
};
const failureStages = {
  EVIDENCE: 'Evidence collection or coverage', REQUEST: 'Application request preparation',
  AI_PROVIDER: 'AI provider', RESPONSE_PROCESSING: 'Application response processing', APPLICATION: 'Application request or delivery',
};
const timingLabels = {
  marketPreparation: 'Broker search, history and screener', evidenceCollection: 'Evidence collection and storage',
  requestPreparation: 'Prompt and request preparation', aiProvider: 'AI provider round trip',
  responseProcessing: 'Application response validation',
};
const price = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' });
const time = new Intl.DateTimeFormat('en-IN', { dateStyle: 'medium', timeStyle: 'short', timeZone: 'Asia/Kolkata' });

export function StockRecommendationDialog({ symbol, searchId, accessToken, initialHorizon, fallback, currentViews,
    loadIntraday, onView, onClearView, onClose }: {
  symbol: string; searchId: string; accessToken: string; initialHorizon: AnalysisHorizon;
  fallback?: StockAnalysisView; currentViews: FreshStockViews; loadIntraday: boolean;
  onView: (view: StockAnalysisView) => void; onClearView: (horizon: AnalysisHorizon) => void; onClose: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const activeRequest = useRef<AbortController>(null);
  const [horizon, setHorizon] = useState(initialHorizon);
  const [views, setViews] = useState<FreshStockViews>(currentViews);
  const [loading, setLoading] = useState(Boolean(searchId && loadIntraday));
  const [generating, setGenerating] = useState(false);
  const [error, setError] = useState('');
  const [panel, setPanel] = useState<'analysis'|'failure'>('analysis');

  useEffect(() => {
    const element = dialog.current;
    element?.showModal();
    return () => element?.close();
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    if (searchId && loadIntraday) {
      void loadStockAnalysisViews(accessToken, searchId, symbol, controller.signal)
        .then(rows => {
          const intraday = rows.find(row => row.horizon === 'INTRADAY');
          if (intraday && !controller.signal.aborted) setViews(current => ({ ...current, INTRADAY: intraday }));
        })
        .catch(failure => {
          if (!controller.signal.aborted) setError(failure instanceof Error ? failure.message : 'Saved views are unavailable.');
        })
        .finally(() => { if (!controller.signal.aborted) setLoading(false); });
    }
    return () => { controller.abort(); activeRequest.current?.abort(); };
  }, [accessToken, searchId, symbol, loadIntraday]);

  const generate = async () => {
    if (horizon === 'INTRADAY' || !searchId || generating || loading) return;
    const controller = new AbortController();
    activeRequest.current = controller;
    setError('');
    setGenerating(true);
    setViews(current=>({ ...current, [horizon]: undefined }));
    onClearView(horizon);
    try {
      const result = await generateStockAnalysisView(accessToken, searchId, symbol, horizon, controller.signal);
      if (!controller.signal.aborted) {
        setViews(current => ({ ...current, [horizon]: result }));
        if (result.diagnostics?.failure) setPanel('failure');
        onView(result);
      }
    } catch (failure) {
      if (!controller.signal.aborted) {
        const detail = failure instanceof Error ? failure.message : 'The view could not be generated.';
        const result: StockAnalysisView = {
          horizon, status:'EVIDENCE_ONLY', action:'UNAVAILABLE', summary:'No fresh recommendation is available.',
          confirmation:'', risk:'', generatedAt:new Date().toISOString(), evidence:[], warnings:[],
          diagnostics:{aiResponse:'UNKNOWN',elapsedMillis:{},failure:{stage:'APPLICATION',code:'VIEW_REQUEST_FAILED',detail}},
        };
        setViews(current=>({ ...current, [horizon]: result }));
        setPanel('failure');
        onView(result);
      }
    } finally {
      if (!controller.signal.aborted) setGenerating(false);
    }
  };

  const view = views[horizon] ?? (fallback?.horizon === horizon ? fallback : undefined);
  const conditional = view?.action === 'CONDITIONAL_BUY' || view?.action === 'CONDITIONAL_SELL';
  const levels = view ? [[conditional ? 'Proposed entry' : 'Entry', view.entryPrice],
    ['Entry range low', view.entryRange?.minimum], ['Entry range high', view.entryRange?.maximum],
    ['Stop', view.stopLoss], ['Target 1', view.target1], ['Target 2', view.target2]] as const : [];
  return <dialog ref={dialog} className="ss-recommendation" aria-labelledby="ss-recommendation-title"
      onCancel={event => { event.preventDefault(); onClose(); }}>
    <header><div><h2 id="ss-recommendation-title">{symbol} · AI recommendation</h2>
      {view && <p>{view.model ? `${view.model} · ` : ''}{time.format(new Date(view.generatedAt))} IST</p>}
    </div><button type="button" onClick={onClose} aria-label="Close recommendation">×</button></header>
    <nav aria-label="Analysis horizon">{horizons.map(item => <button key={item} type="button"
      aria-pressed={item === horizon} disabled={generating} onClick={() => { setHorizon(item); setError(''); }}>
      {horizonLabels[item]}</button>)}</nav>
    <nav aria-label="Recommendation details">
      <button type="button" aria-pressed={panel==='analysis'} onClick={()=>setPanel('analysis')}>Analysis</button>
      <button type="button" aria-pressed={panel==='failure'} onClick={()=>setPanel('failure')}>Failure details</button>
    </nav>
    <div className="ss-recommendation-body" aria-busy={loading || generating}>
      {loading && !view && <p role="status">Loading the current analysis…</p>}
      {generating && <p role="status">Generating a fresh analysis…</p>}
      {panel==='failure' && <>
        {error && <p className="ss-view-warning" role="alert">Application could not load the current view. {error}</p>}
        {view?.diagnostics ? <>
          <section><h3>AI response</h3><p>{responses[view.diagnostics.aiResponse]}</p></section>
          <section><h3>Application or provider outcome</h3>
            {view.diagnostics.failure ? <div className="ss-view-warning">
              <p><strong>{failureStages[view.diagnostics.failure.stage]}</strong> · {view.diagnostics.failure.code}</p>
              <p>{view.diagnostics.failure.detail}</p>
            </div> : <p>{view.diagnostics.previousFailures?.length
              ? 'The current result passed validation after a retry.'
              : 'No technical failure recorded. Evidence limitations are listed under Analysis.'}</p>}
          </section>
          {!!view.diagnostics.previousFailures?.length && <section><h3>Earlier attempts in this run</h3><ul>
            {view.diagnostics.previousFailures.map((failure,index)=><li key={index}>
              <strong>{failureStages[failure.stage]}</strong> · {failure.code}. {failure.detail}
            </li>)}</ul></section>}
          {Object.keys(view.diagnostics.elapsedMillis).length>0&&<section><h3>Time by phase</h3>
            <dl className="ss-view-levels">{Object.entries(timingLabels).map(([key,label])=>{
              const ms=view.diagnostics?.elapsedMillis[key];
              return ms==null?null:<div key={key}><dt>{label}</dt><dd>{ms<1000?`${ms} ms`:`${(ms/1000).toFixed(2)} s`}</dd></div>;
            })}</dl>
            {view.diagnostics.aiRequests!=null&&<p>AI requests in this run: {view.diagnostics.aiRequests}</p>}
          </section>}
        </> : !loading && !generating && <p>No technical diagnostics are available for this view.</p>}
      </>}
      {panel==='analysis' && !view && !loading && !generating && <p>{horizon === 'INTRADAY' ? 'No fresh intraday result is available for this stock.'
        : 'Generate this view to collect evidence for the selected holding period.'}</p>}
      {panel==='analysis' && view && <>
        <div className="ss-view-status"><strong>{actions[view.action]}</strong><span>{statuses[view.status]}</span>
          {view.score != null && <span>Setup score {view.score}/100</span>}</div>
        <p style={{ whiteSpace: 'pre-line' }}>{view.summary}</p>
        {view.screenerAction && <p><strong>Rule-based screener</strong> · {view.screenerAction === 'WAIT'
          ? 'Entry unconfirmed' : view.screenerAction === 'NO_TRADE'
            ? 'Screen criteria not met' : view.screenerAction.replaceAll('_',' ')}</p>}
        {levels.some(([, value]) => value != null) && <dl className="ss-view-levels">{levels.map(([name, value]) =>
          value == null ? null : <div key={name}><dt>{name}</dt><dd>{price.format(value)}</dd></div>)}</dl>}
        {view.confirmation && <section><h3>{conditional ? 'Conditional entry' : 'Entry condition'}</h3><p>{view.confirmation}</p></section>}
        {view.risk && <section><h3>Risk and invalidation</h3><p>{view.risk}</p></section>}
        {!!view.strategyAssessments?.length && <section><h3>Strategy assessments</h3><ul>
          {view.strategyAssessments.map((item, index) => <li key={index}>{item}</li>)}</ul></section>}
        {view.evidence.length > 0 && <section><h3>Evidence</h3><ul>{view.evidence.map((item, index) =>
          <li key={index}>{item}</li>)}</ul></section>}
        {(view.status !== 'COMPLETE' || view.warnings.length > 0) && <section className="ss-view-warning">
          <h3>Cautions</h3>
          <p>{view.diagnostics?.failure ? 'See Failure details for the cause.'
            : view.action === 'UNAVAILABLE' ? 'The analysis explains why no recommendation is available.'
            : 'This view is advisory. Review the evidence before acting.'}</p>
          {view.warnings.length > 0 && <ul>{view.warnings.map((item, index) => <li key={index}>{item}</li>)}</ul>}
        </section>}
      </>}
    </div>
    {searchId && horizon !== 'INTRADAY' && <footer>
      <button type="button" className="ss-primary" onClick={() => void generate()} disabled={loading || generating}>
        {generating ? 'Generating analysis…' : view ? 'Refresh positional analysis' : 'Generate positional analysis'}
      </button>
    </footer>}
  </dialog>;
}
