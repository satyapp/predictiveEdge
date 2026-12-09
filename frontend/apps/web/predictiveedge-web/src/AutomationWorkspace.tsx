import { FormEvent, useEffect, useMemo, useRef, useState } from 'react';
import {
  automationRowId, AutomationCandidate, AutomationDataSource, AutomationRun, AutomationRunItem, createAutomationDataSource,
  dailyAutomationRun, dailyAutomationRunId, finalLevelTwoReview, findAutomationRun, newRunItem, riskBudget,
  TradeAction, TradePlan, tradePlan, TradeRecommendation, validRiskSettings,
} from './automation';
import { LevelTwoDetails } from './LevelTwoDetails';
import './automation-workspace.css';

type Tab = 'analysis' | 'fia' | 'final' | 'backtest';
type View = 'current' | 'history';
type Row = AutomationRunItem;

type EditForm = { entry: string; stopLoss: string; target1: string; target2: string; quantity: string; confidence: string; action: TradeAction; reasoning: string };

const tabs: { id: Tab; label: string }[] = [
  { id: 'analysis', label: 'Level 2 AI' },
  { id: 'fia', label: 'FIA Review' },
  { id: 'final', label: 'Final Review' },
  { id: 'backtest', label: 'Backtesting' },
];

const rupees = (value: number) => `₹${Math.round(value).toLocaleString('en-IN')}`;
const price = (value: number | null) => value === null ? '—' : `₹${value.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
const istDate = () => new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata', year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date());
const displayDate = (isoDate: string) => new Intl.DateTimeFormat('en-IN', { day: '2-digit', month: 'short', year: 'numeric', timeZone: 'UTC' }).format(new Date(`${isoDate}T00:00:00Z`));
const displayTime = (timestamp: string) => new Intl.DateTimeFormat('en-IN', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit' }).format(new Date(timestamp));
const runId = () => `run-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
const FYERS_AUTOMATE = 'https://fyers.in/web/automate';

function tradeSummary(recommendation: TradeRecommendation, plan: TradePlan) {
  return `${recommendation.action} · Entry ${price(recommendation.entry)} · Stop ${price(recommendation.stopLoss)} · T1 ${price(recommendation.target1)} · T2 ${price(recommendation.target2)} · Qty ${plan.quantity} · Planned risk ${rupees(plan.plannedLoss)}`;
}

/**
 * The sidebar restores today's reviews. A Stock Search hand-off opens the selected shortlist.
 */
export function AutomationWorkspace({ userId, accessToken, candidates, visible, dataSource: providedSource, onOpenStockSearch }: {
  userId: string;
  accessToken: string;
  visible: boolean;
  candidates?: AutomationCandidate[];
  dataSource?: AutomationDataSource;
  onOpenStockSearch?: () => void;
}) {
  const dataSource = useMemo(() => providedSource ?? createAutomationDataSource(userId, accessToken), [providedSource, userId, accessToken]);
  const [view, setView] = useState<View>(candidates?.length ? 'current' : 'history');
  const [run, setRun] = useState<AutomationRun>();
  const currentRun = useRef<AutomationRun | undefined>(undefined);
  const runsById = useRef(new Map<string, AutomationRun>());
  const navigation = useRef(0);
  const [runs, setRuns] = useState<AutomationRun[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');

  // A new hand-off from Stock Search starts a new run for current processing.
  useEffect(() => {
    if (!candidates?.length) return;
    let mounted = true;
    const tradingDate = istDate();
    setView('current'); setLoading(true); setError('');
    void (async () => {
      const saved = await dataSource.listRuns();
      if (!mounted) return;
      const existing = findAutomationRun(saved, tradingDate, candidates);
      if (existing) return openRun(existing);
      const recommendations = await dataSource.loadRecommendations({ tradingDate, candidates });
      if (!mounted) return;
      const now = new Date().toISOString();
      const created: AutomationRun = { id: runId(), tradingDate, createdAt: now, updatedAt: now,
        source: 'INTRADAY_LIST', settings: { capital: 100000, riskPercent: 1 }, items: recommendations.map(newRunItem) };
      openRun(created);
      await dataSource.saveRun(created);
    })()
      .catch((failure) => mounted && setError(failure instanceof Error ? failure.message : 'Recommendations could not be loaded.'))
      .finally(() => mounted && setLoading(false));
    return () => { mounted = false; };
  }, [candidates, dataSource]);

  useEffect(() => {
    if (!visible || candidates?.length) return;
    let active = true;
    const date = istDate();
    const entryNavigation = navigation.current;
    setLoading(true);
    setError('');
    void (async () => {
      const saved = await dataSource.listRuns();
      if (!active) return;
      const availableRuns = () => {
        const available = new Map(saved.map(item => [item.id, item]));
        for (const [id, item] of runsById.current) available.set(id, item);
        return [...available.values()];
      };
      function openDaily(completed: Row[] = []) {
        const daily = dailyAutomationRun(date, availableRuns(), completed);
        if (!daily) return;
        runsById.current.set(daily.id, daily);
        if (navigation.current === entryNavigation) openRun(daily);
        else if (currentRun.current?.id === daily.id) {
          currentRun.current = daily;
          setRun(daily);
        }
      }
      openDaily();
      const completed = await dataSource.loadCompletedReviews(date, availableRuns());
      if (active && navigation.current === entryNavigation && currentRun.current?.tradingDate !== date && !completed.length) {
        currentRun.current = undefined;
        setRun(undefined);
        setView('history');
      }
      if (active) openDaily(completed);
    })()
      .catch(() => { if (active) setError('Could not load all of today’s saved reviews. Your browser’s saved reviews are still available.'); })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [candidates, dataSource, visible]);

  useEffect(() => {
    if (view !== 'history') return;
    let mounted = true;
    setLoading(true); setError('');
    dataSource.listRuns()
      .then(items => { if (mounted) setRuns(items.map(item => runsById.current.get(item.id) ?? item)); })
      .catch((failure) => mounted && setError(failure instanceof Error ? failure.message : 'Automation history could not be loaded.'))
      .finally(() => mounted && setLoading(false));
    return () => { mounted = false; };
  }, [dataSource, view]);

  function changeRun(id: string, change: (current: AutomationRun) => AutomationRun) {
    const current = runsById.current.get(id);
    if (!current) return;
    const updated = { ...change(current), updatedAt: new Date().toISOString() };
    runsById.current.set(id, updated);
    if (currentRun.current?.id === id) {
      currentRun.current = updated;
      setRun(updated);
    } else if (currentRun.current?.id === dailyAutomationRunId(updated.tradingDate)) {
      const daily = dailyAutomationRun(updated.tradingDate, [...runsById.current.values()]);
      if (daily) {
        runsById.current.set(daily.id, daily);
        currentRun.current = daily;
        setRun(daily);
      }
    }
    setRuns(items => items.map(item => item.id === id ? updated : item));
    void dataSource.saveRun(updated).catch(() => setError('This browser could not save the Automation run.'));
  }

  function openRun(item: AutomationRun) {
    const latest = runsById.current.get(item.id) ?? item;
    runsById.current.set(item.id, latest);
    currentRun.current = latest;
    setRun(latest);
    setView('current');
  }

  function changeView(next: View) {
    navigation.current++;
    if (next === 'current') {
      const daily = runsById.current.get(dailyAutomationRunId(istDate()));
      if (!currentRun.current && daily) return openRun(daily);
    }
    setView(next);
  }

  return <div className="automation-workspace-page">
    <nav className="aw-views" aria-label="Automation views"><button type="button" className={view === 'current' ? 'active' : ''} onClick={() => changeView('current')}>Current processing</button><button type="button" className={view === 'history' ? 'active' : ''} onClick={() => changeView('history')}>Automation History</button>{onOpenStockSearch && <button type="button" className="aw-secondary aw-stock-search-link" onClick={onOpenStockSearch}>Stock Search →</button>}</nav>
    {error && <p className="aw-warning" role="alert">⚠ {error}</p>}

    {view === 'history' && <AutomationHistory runs={runs} loading={loading} activeRunId={run?.id}
      onOpen={item => { navigation.current++; openRun(item); }} onOpenStockSearch={onOpenStockSearch} />}
    {run && <div hidden={view !== 'current'}><AutomationRunView key={run.id} run={run} dataSource={dataSource}
      onChange={change => changeRun(run.id, change)} /></div>}
    {view === 'current' && !run && <div className="aw-empty-state"><span>▷</span><h2>{loading ? 'Preparing automation run…' : 'No automation run in progress'}</h2>{!loading && <p>Add stocks to today's Intraday List on Stock Search and press <b>Automate</b>, or open a past run from History.</p>}{!loading && onOpenStockSearch && <button type="button" className="aw-primary" onClick={onOpenStockSearch}>Open Stock Search</button>}</div>}

    <p className="aw-disclaimer">{dataSource.label} Save FIA before running Level 2.</p>
  </div>;
}

function AutomationHistory({ runs, loading, activeRunId, onOpen, onOpenStockSearch }: { runs: AutomationRun[]; loading: boolean; activeRunId?: string; onOpen: (run: AutomationRun) => void; onOpenStockSearch?: () => void }) {
  if (!runs.length) return <div className="aw-empty-state"><span>◷</span><h2>{loading ? 'Loading automation history…' : 'No automation runs yet'}</h2>{!loading && <p>Runs appear here after you send stocks from the Stock Search intraday list with <b>Automate</b>.</p>}{!loading && onOpenStockSearch && <button type="button" className="aw-primary" onClick={onOpenStockSearch}>Open Stock Search</button>}</div>;
  return <section className="aw-card">
    <header><span>◷</span><h2>Automation History</h2><em className="aw-count">{runs.length} runs</em></header>
    <div className="aw-scroll"><table className="aw-table aw-history"><thead><tr><th>Run</th><th>Stocks</th><th>FIA Reviewed</th><th>Final Saved</th><th>Backtests</th><th>Capital / Risk</th><th>Last Updated</th><th /></tr></thead>
      <tbody>{runs.map((item) => {
        const fia = item.items.filter((row) => row.fiaSaved).length;
        const final = item.items.filter(finalLevelTwoReview).length;
        const backtests = item.items.filter((row) => row.backtestStatus).length;
        return <tr key={item.id} className={item.id === activeRunId ? 'active' : ''}>
          <td><b>{displayDate(item.tradingDate)}</b><small>Started {displayTime(item.createdAt)}</small></td>
          <td><div className="aw-chips">{item.items.map((row) => <span key={automationRowId(row.recommendation)} className={row.recommendation.action.toLowerCase()}>{row.recommendation.symbol}</span>)}</div></td>
          <td>{fia} / {item.items.length}</td>
          <td>{final} / {item.items.length}</td>
          <td>{backtests}</td>
          <td>{rupees(item.settings.capital)}<small>{item.settings.riskPercent}% per trade</small></td>
          <td>{displayDate(item.updatedAt.slice(0, 10))}<small>{displayTime(item.updatedAt)}</small></td>
          <td><button type="button" className="aw-secondary" onClick={() => onOpen(item)}>Open</button></td>
        </tr>;
      })}</tbody></table></div>
  </section>;
}

function AutomationRunView({ run, dataSource, onChange }: { run: AutomationRun; dataSource: AutomationDataSource; onChange: (change: (current: AutomationRun) => AutomationRun) => void }) {
  const rows = run.items;
  const setRows = (change: (current: Row[]) => Row[]) => onChange(current => ({ ...current, items: change(current.items) }));
  const [capitalInput, setCapitalInput] = useState(String(run.settings.capital));
  const [riskInput, setRiskInput] = useState(String(run.settings.riskPercent));
  const [selectedRow, setActiveSymbol] = useState(run.items[0] ? automationRowId(run.items[0].recommendation) : '');
  const pendingLevelTwo = useRef(false);
  const [reviewing, setReviewing] = useState<string>();
  const [tab, setTab] = useState<Tab>('analysis');
  const [notice, setNotice] = useState('');
  const [fiaDrafts, setFiaDrafts] = useState<Record<string, string>>({});
  const [backtestDrafts, setBacktestDrafts] = useState<Record<string, string>>({});
  const [editing, setEditing] = useState<string>();
  const [editForm, setEditForm] = useState<EditForm>();
  const [editError, setEditError] = useState('');
  const reasoningPanel = useRef<HTMLElement>(null);

  const settings = run.settings;
  const editedRow = rows.find(row => automationRowId(row.recommendation) === editing);
  const editingConditional = editedRow?.recommendation.action.startsWith('CONDITIONAL_');

  const active = rows.find((row) => automationRowId(row.recommendation) === selectedRow) ?? rows[0];
  const activeSymbol = active ? automationRowId(active.recommendation) : '';
  const activePlan = active ? tradePlan(active.recommendation, settings, active.quantityOverride) : undefined;

  const fiaDraft = fiaDrafts[activeSymbol] ?? active?.fiaReasoning ?? '';
  const backtestDraft = backtestDrafts[activeSymbol] ?? active?.backtestResult ?? '';
  const finalReview = active ? finalLevelTwoReview(active) : undefined;

  const selectedRows = rows.filter((row) => row.selected);
  const plans = selectedRows.map((row) => tradePlan(row.recommendation, settings, row.quantityOverride));
  const capitalUsed = plans.reduce((total, plan) => total + plan.capitalRequired, 0);
  const plannedLoss = plans.reduce((total, plan) => total + plan.plannedLoss, 0);
  const expectedProfit = plans.reduce((total, plan) => total + plan.expectedProfit, 0);
  const budget = riskBudget(settings);
  const portfolioWarning = capitalUsed > settings.capital
    ? 'Selected positions exceed available capital. Reduce quantities before approving trades.'
    : plannedLoss > budget ? 'Combined planned risk exceeds the one-trade risk budget. Apply a separate portfolio risk limit.' : '';

  function updateRow(symbol: string, change: (row: Row) => Row) {
    setRows((current) => current.map((row) => automationRowId(row.recommendation) === symbol ? change(row) : row));
  }

  function changeRisk(field: 'capital' | 'riskPercent', value: string) {
    (field === 'capital' ? setCapitalInput : setRiskInput)(value);
    // Recalculate quantities for the new sizing inputs while keeping the saved reviews.
    onChange(current => ({
      ...current,
      settings: { ...current.settings, [field]: Math.max(0, Number(value) || 0) },
      items: current.items.map(row => ({ ...row, quantityOverride: null })),
    }));
  }

  function viewReasoning(symbol: string) {
    setActiveSymbol(symbol); setTab('analysis');
    window.requestAnimationFrame(() => reasoningPanel.current?.scrollIntoView({ behavior: 'smooth', block: 'center' }));
  }

  async function requestLevelTwo(row: Row) {
    const levelOneRunId = row.recommendation.levelOneRunId;
    const id = automationRowId(row.recommendation);
    const fiaReasoning = row.fiaSaved ? row.fiaReasoning.trim() : '';
    if (!levelOneRunId || !fiaReasoning || pendingLevelTwo.current) return;
    const backtestResult = row.backtestResult;
    pendingLevelTwo.current = true;
    setReviewing(id);
    setNotice('');
    try {
      const levelTwo = await dataSource.reviewLevelTwo({ levelOneRunId, fiaReasoning, backtestResult });
      updateRow(id, current => ({ ...current, levelTwo, levelTwoFiaReasoning: fiaReasoning,
        levelTwoBacktestResult: backtestResult, finalSaved: current.fiaReasoning.trim() === fiaReasoning,
        finalReasoning: levelTwo.rationale }));
      setNotice(`Level 2 review saved for ${row.recommendation.symbol}.`);
    } catch (failure) {
      setNotice(failure instanceof Error ? failure.message : 'Level 2 analysis could not be completed.');
    } finally {
      pendingLevelTwo.current = false;
      setReviewing(undefined);
    }
  }

  function openFiaReview(id: string) {
    setActiveSymbol(id);
    setTab('fia');
    updateRow(id, current => ({ ...current, fiaRequested: true }));
  }

  function saveFia() {
    const reasoning = fiaDraft.trim();
    if (!active) return;
    if (!reasoning) return setNotice('Enter the FIA reasoning before saving.');
    updateRow(activeSymbol, row => ({ ...row, fiaReasoning: reasoning, fiaSaved: true, fiaSavedAt: new Date().toISOString(),
      finalSaved: row.levelTwoFiaReasoning === reasoning && Boolean(row.levelTwo) }));
    setFiaDrafts(current => {
      const next = { ...current };
      delete next[activeSymbol];
      return next;
    });
    setNotice(`FIA review saved for ${active.recommendation.symbol}.`);
  }

  function saveBacktestResult() {
    const backtestResult = backtestDraft.trim();
    if (!active || !backtestResult) return setNotice('Enter the backtest result before saving.');
    updateRow(activeSymbol, row => ({ ...row, backtestResult, backtestStatus: 'SAVED' }));
    setBacktestDrafts(current => ({ ...current, [activeSymbol]: backtestResult }));
    setNotice(`Backtest result saved for ${active.recommendation.symbol}.`);
  }

  function openBacktesting() {
    window.open(FYERS_AUTOMATE, '_blank', 'noopener,noreferrer');
    setTab('backtest');
  }

  function openEdit(symbol: string) {
    const row = rows.find((item) => automationRowId(item.recommendation) === symbol);
    if (!row) return;
    const { recommendation } = row;
    setEditing(symbol); setEditError('');
    const short = recommendation.action === 'SELL' || recommendation.action === 'CONDITIONAL_SELL';
    setEditForm({ entry: String(recommendation.entry ?? ''), stopLoss: String(recommendation.stopLoss ?? ''), target1: String(recommendation.target1 ?? ''), target2: String(recommendation.target2 ?? ''), quantity: String(tradePlan(recommendation, settings, row.quantityOverride).quantity), confidence: String(recommendation.confidence ?? ''), action: short ? 'SELL' : 'BUY', reasoning: recommendation.reasoning });
  }

  function saveEdit(event: FormEvent) {
    event.preventDefault();
    const row = editedRow;
    if (!row || !editForm) return;
    const draft: TradeRecommendation = { ...row.recommendation, entry: Number(editForm.entry), stopLoss: Number(editForm.stopLoss), target1: Number(editForm.target1), target2: Number(editForm.target2), confidence: editForm.confidence.trim() ? Number(editForm.confidence) : null, action: editForm.action, reasoning: editForm.reasoning };
    const quantity = Number(editForm.quantity);
    const plan = tradePlan(draft, settings);
    if (!plan.valid) return setEditError(`Invalid entry, stop loss or target order for a ${draft.action} trade.`);
    if (!Number.isInteger(quantity) || quantity < 0 || quantity > plan.suggestedQuantity) return setEditError(`Quantity must be a whole number between 0 and ${plan.suggestedQuantity} for the current capital and risk.`);
    if (draft.confidence !== null && !(draft.confidence >= 0 && draft.confidence <= 100)) return setEditError('Confidence must be between 0 and 100.');
    updateRow(automationRowId(row.recommendation), current => ({
      ...current,
      recommendation: { ...draft, action: editingConditional ? current.recommendation.action : draft.action,
        levelOneReasoning: current.recommendation.levelOneReasoning ?? current.recommendation.reasoning },
      quantityOverride: quantity === plan.suggestedQuantity ? null : quantity,
    }));
    setEditing(undefined);
    setNotice(`${draft.symbol} trade parameters updated. Saved reviews were kept.`);
  }

  const stockPicker = <select aria-label="Stock under review" value={activeSymbol} onChange={(event) => setActiveSymbol(event.target.value)}>{rows.map((row) => <option key={automationRowId(row.recommendation)} value={automationRowId(row.recommendation)}>{row.recommendation.symbol} · {row.recommendation.category}</option>)}</select>;

  return <div className="aw-run">
    <section className="aw-card">
      <header><span>₹</span><h2>Capital &amp; Risk Configuration</h2></header>
      <div className="aw-risk">
        <label>Total Capital (₹)<input type="number" min="1" value={capitalInput} onChange={(event) => changeRisk('capital', event.target.value)} /></label>
        <label>Risk Factor (%) per trade<input type="number" min="0.01" max="100" step="0.1" value={riskInput} onChange={(event) => changeRisk('riskPercent', event.target.value)} /></label>
      </div>
      <p className="aw-help">Position size = floor(min(risk budget ÷ stop distance, capital ÷ entry price)). This is a per-trade calculation, not a portfolio allocator.{!validRiskSettings(settings) && <b> Enter a capital above zero and a risk factor between 0 and 100%.</b>}</p>
    </section>

    <section className="aw-stats" aria-label="Automation summary">
      <article><small>RISK BUDGET / TRADE</small><strong>{rupees(budget)}</strong></article>
      <article><small>CAPITAL REQUIRED</small><strong className={capitalUsed > settings.capital ? 'negative' : ''}>{rupees(capitalUsed)}</strong></article>
      <article><small>PLANNED STOP RISK</small><strong>{rupees(plannedLoss)}</strong></article>
      <article><small>EXPECTED PROFIT (T1)</small><strong className="positive">{rupees(expectedProfit)}</strong></article>
    </section>
    {portfolioWarning && <p className="aw-warning" role="alert">⚠ {portfolioWarning}</p>}

    <nav className="aw-tabs" role="tablist" aria-label="Automation review steps">{tabs.map((item) => <button key={item.id} type="button" role="tab" aria-selected={tab === item.id} className={tab === item.id ? 'active' : ''} onClick={() => item.id === 'backtest' ? openBacktesting() : setTab(item.id)}>{item.label}</button>)}</nav>

    {tab === 'analysis' && <>
      <section className="aw-card">
        <header><span>✦</span><h2>Level 2 AI Recommendations</h2><label className="aw-select-all"><input type="checkbox" checked={rows.length > 0 && rows.every((row) => row.selected)} onChange={(event) => setRows((current) => current.map((row) => ({ ...row, selected: event.target.checked })))} /> Select all</label></header>
        <div className="aw-scroll"><table className="aw-table"><thead><tr><th>Select / Symbol</th><th>Date / Category</th><th>Rank / Confidence</th><th>AI Reasoning</th><th>Action / Entry</th><th>Stop Loss</th><th>Targets 1 / 2</th><th>Quantity</th><th>Expected Profit / Risk</th><th>R:R</th><th>Actions</th></tr></thead>
          <tbody>{rows.map((row) => { const r = row.recommendation; const id = automationRowId(r); const plan = tradePlan(r, settings, row.quantityOverride); return <tr key={id} className={id === activeSymbol ? 'active' : ''}>
            <td><label className="aw-symbol"><input type="checkbox" checked={row.selected} onChange={(event) => updateRow(id, (current) => ({ ...current, selected: event.target.checked }))} /><b>{r.symbol}</b></label><Stage row={row} /></td>
            <td>{displayDate(r.tradingDate)}<small>{r.category}</small></td>
            <td><span className="aw-rank">#{r.rank}</span><small>{row.levelTwo ? `${row.levelTwo.confidencePercent}% Level 2 confidence` : r.confidence === null ? '—' : `${r.confidence}% confidence`}</small></td>
            <td><button type="button" className="aw-link" onClick={() => viewReasoning(id)}>Level 1 AI Reasoning</button></td>
            <td><span className={`aw-action ${r.action.toLowerCase()}`}>{r.action.replaceAll('_', ' ')}</span><small>{price(r.entry)}</small></td>
            <td>{price(r.stopLoss)}</td>
            <td>{price(r.target1)}<small>{price(r.target2)}</small></td>
            <td><b>{plan.quantity}</b>{row.quantityOverride !== null && <small>edited</small>}</td>
            <td><span className="positive">+{rupees(plan.expectedProfit)}</span><small className="negative">−{rupees(plan.plannedLoss)}</small></td>
            <td>{plan.rewardToRisk === undefined ? '—' : `${plan.rewardToRisk.toFixed(2)}:1`}</td>
            <td><div className="aw-row-actions">{r.levelOneRunId && <button type="button" className="aw-primary"
              disabled={!!reviewing || !row.fiaSaved || !row.fiaReasoning.trim()}
              title={!row.fiaSaved ? 'Save the FIA review first' : undefined} onClick={() => void requestLevelTwo(row)}>
              {reviewing === id ? 'Running Level 2…' : row.levelTwo ? 'Run Level 2 again' : 'Run Level 2'}
            </button>}<button type="button" className="aw-secondary" onClick={() => openEdit(id)}>Edit</button><button type="button" className="aw-primary" onClick={() => openFiaReview(id)}>FIA Review</button></div></td>
          </tr>; })}
          {rows.length === 0 && <tr className="aw-empty"><td colSpan={11}>No recommendations in this run.</td></tr>}</tbody></table></div>
      </section>
      <section ref={reasoningPanel} className="aw-card">
        <header><span>☰</span><h2>Level 1 AI Reasoning</h2>{stockPicker}</header>
        <p className="aw-body">{active ? <><b>{active.recommendation.levelOneRunId ? 'Level 1 recommendation' : 'Legacy run'}: </b>{active.recommendation.levelOneReasoning ?? active.recommendation.reasoning}</>
          : 'Select a stock to read its reasoning.'}</p>
      </section>
    </>}

    {tab === 'fia' && active && activePlan && <section className="aw-card">
      <header><span>F</span><h2>FYERS FIA Review</h2>{stockPicker}</header>
      <div className="aw-panel-body">
        <div className="aw-setup"><b>{active.recommendation.symbol}</b>{active.fiaSaved && <p>{active.fiaReasoning}</p>}</div>
        <a className="aw-secondary aw-fia-link" href="https://fyers.in/web/fia" target="_blank" rel="noopener noreferrer"
          onClick={() => { if (!active.fiaRequested) openFiaReview(activeSymbol); }}>
          {active.fiaRequested ? 'Request FIA Review again' : 'Request FIA Review'}
        </a>
        <label className="aw-field">FIA reasoning<textarea maxLength={4000} value={fiaDraft}
          onChange={event => { const value = event.target.value; setFiaDrafts(current => ({ ...current, [activeSymbol]: value })); }}
          placeholder="Paste the FYERS FIA response for this stock here." /></label>
        <div className="aw-buttons"><button type="button" className="aw-primary" onClick={() => void saveFia()}>Save FIA Review</button><button type="button" className="aw-secondary" disabled={!active.fiaSaved} onClick={() => setTab('final')}>Final Review →</button></div>
      </div>
    </section>}

    {tab === 'final' && active && activePlan && <section className="aw-card">
      <header><span>✓</span><h2>Final Review / Recommendation</h2>{stockPicker}</header>
      <div className="aw-panel-body">
        {finalReview
          ? <div className="aw-compare">
            <div><small>LEVEL 2 AI</small><LevelTwoDetails review={finalReview} /></div>
            <div><small>FIA REVIEW USED FOR LEVEL 2</small><p>{active.levelTwoFiaReasoning || '—'}</p></div>
            {active.levelTwoBacktestResult && <div className="wide"><small>BACKTEST RESULT USED</small><p>{active.levelTwoBacktestResult}</p></div>}
            <div className="wide"><small>TRADE</small><p>{tradeSummary(active.recommendation, activePlan)} · Expected profit {rupees(activePlan.expectedProfit)}</p></div>
          </div>
          : <p className="aw-blocked">{active.fiaSaved ? 'Run Level 2 to generate the final review.' : 'Save the FIA review before running Level 2.'}</p>}
        <div className="aw-buttons"><button type="button" className="aw-secondary" onClick={openBacktesting}>Backtesting →</button></div>
      </div>
    </section>}

    {tab === 'backtest' && active && activePlan && <>
      <section className="aw-card">
        <header><span>▣</span><h2>Backtesting &amp; Execution</h2>{stockPicker}</header>
        <div className="aw-panel-body">
          <div className="aw-setup"><b>{active.recommendation.symbol}</b><p>{tradeSummary(active.recommendation, activePlan)}</p><p className={finalReview ? 'positive' : 'aw-muted'}>Status: {finalReview ? 'Final assessment saved' : 'Final assessment pending'}</p></div>
          <div className="aw-buttons"><a className="aw-primary aw-fia-link" href={FYERS_AUTOMATE} target="_blank" rel="noopener noreferrer">Open FYERS Automate</a></div>
        </div>
      </section>
      <section className="aw-card">
        <header><span>◷</span><h2>Backtest Results</h2></header>
        <div className="aw-panel-body">
          <label className="aw-field">Backtest result (optional)
            <textarea maxLength={4000} value={backtestDraft} placeholder="Paste the FYERS backtest result for this stock."
              onChange={event => { const value = event.target.value; setBacktestDrafts(current => ({ ...current, [activeSymbol]: value })); }} />
          </label>
          <div className="aw-buttons"><button type="button" className="aw-primary" onClick={saveBacktestResult}>Save Backtest Result</button>
            <button type="button" className="aw-primary" disabled>Approve Live Order</button></div>
        </div>
      </section>
    </>}

    {notice && <div className="aw-notice" role="status"><span>✓</span>{notice}<button type="button" aria-label="Dismiss notice" onClick={() => setNotice('')}>×</button></div>}

    {editing && editForm && <div className="aw-modal-backdrop" role="presentation" onMouseDown={() => setEditing(undefined)}>
      <form className="aw-modal" role="dialog" aria-modal="true" aria-label={`Edit trade ${editing}`} onSubmit={saveEdit} onMouseDown={(event) => event.stopPropagation()}>
        <header><div><span>EDIT TRADE</span><h2>{editedRow?.recommendation.symbol}</h2></div><button type="button" aria-label="Close" onClick={() => setEditing(undefined)}>×</button></header>
        <div className="aw-modal-grid">{([['entry', 'Entry price'], ['stopLoss', 'Stop loss'], ['target1', 'Target 1'], ['target2', 'Target 2'], ['quantity', 'Quantity'], ['confidence', 'Confidence %']] as const).map(([key, label]) =>
          <label key={key} className="aw-field">{label}<input type="number" step="any" value={editForm[key]} onChange={(event) => setEditForm({ ...editForm, [key]: event.target.value })} /></label>)}
          <label className="aw-field">Action<select value={editForm.action}
            disabled={editingConditional}
            onChange={(event) => setEditForm({ ...editForm, action: event.target.value as TradeAction })}><option>BUY</option><option>SELL</option></select></label>
        </div>
        <label className="aw-field">Reasoning / user override notes<textarea value={editForm.reasoning} onChange={(event) => setEditForm({ ...editForm, reasoning: event.target.value })} /></label>
        {editError && <p className="aw-modal-warning" role="alert">{editError}</p>}
        <footer><button type="button" className="aw-secondary" onClick={() => setEditing(undefined)}>Cancel</button><button type="submit" className="aw-primary">Save changes</button></footer>
      </form>
    </div>}
  </div>;
}

function Stage({ row }: { row: Row }) {
  const [label, tone] = finalLevelTwoReview(row) ? ['Final saved', 'done'] : row.fiaSaved ? ['FIA saved', 'progress'] : row.fiaRequested ? ['FIA requested', 'progress'] : row.recommendation.levelOneRunId ? ['Level 1 ready', 'idle'] : ['Legacy run', 'idle'];
  return <span className={`aw-stage ${tone}`}>{label}</span>;
}
