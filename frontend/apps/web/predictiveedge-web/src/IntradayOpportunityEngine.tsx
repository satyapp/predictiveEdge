import { useEffect, useRef, useState } from 'react';
import { LEVEL_ONE_MODEL_LABEL, LevelOneModel, levelOneModelLabel, loadAiModelSettings } from './aiModels';
import { AuthSession } from './auth';
import { FyersConnectionStatus, loadFyersConnection } from './fyers';
import {
  loadLatestPreOpenScan, loadPriceBandList, loadPriceBandReport, planEvidence, PreOpenLevelOneRun, PreOpenLevelTwoResult,
  PriceBandChange, PriceBandListSummary, PriceBandReport, LEVEL_TWO_PARALLEL_REQUESTS, rankPlans, runInParallel, runPreOpenLevelOne, runPreOpenLevelTwo,
  ScalpDirection, ScreenerBroker, TOP_PLANS, Universe, UNIVERSES, withResult,
} from './preOpenScalp';
import './intraday-opportunity-engine.css';

const rupees = (value: number | null) => value === null ? '—'
  : `₹${value.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
const istTime = (value: string) =>
  new Date(value).toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit' });
const message = (failure: unknown, fallback: string) => failure instanceof Error ? failure.message : fallback;

const todayIst = () => new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Kolkata' });
const BAND_ORDER = ['HIGH', 'MEDIUM', 'LOW', 'HIGH_RISK_ALERT', 'RISK_ALERT'];
const BAND_LABEL = { HIGH: 'High', MEDIUM: 'Medium', LOW: 'Low', RISK_ALERT: 'Risk alert', HIGH_RISK_ALERT: 'High risk alert' };

/** A band change is a range, not a direction, so it is never coloured green or red like a bias. */
function Band({ value }: { value: PriceBandChange }) {
  return <em className={`band-change ${value.changeType === 'RELAXATION' ? 'wider' : 'narrower'}`}
    title={`${BAND_LABEL[value.priority]} · ${value.changeType === 'RELAXATION' ? 'wider' : 'narrower'} price band`}>
    {value.fromPercent}→{value.toPercent}%</em>;
}

function Direction({ value }: { value: ScalpDirection }) {
  return <em className={`direction ${value === 'LONG' ? 'long' : value === 'SHORT' ? 'short' : 'none'}`}>
    {value.replace('_', ' ')}</em>;
}

export function IntradayOpportunityEngine({ session }: { session: AuthSession }) {
  const [fyers, setFyers] = useState<FyersConnectionStatus>();
  const [levelOne, setLevelOne] = useState<{ runId: string; run: PreOpenLevelOneRun }>();
  const [results, setResults] = useState<PreOpenLevelTwoResult[]>([]);
  const [failures, setFailures] = useState<{ symbol: string; reason: string }[]>([]);
  /** Stocks sent to Level 2 that have no result yet. The first one is being analysed. */
  const [queue, setQueue] = useState<string[]>([]);
  const [selected, setSelected] = useState<string[]>([]);
  const [running, setRunning] = useState<'LEVEL_ONE' | 'LEVEL_TWO'>();
  const [notice, setNotice] = useState('');
  const [broker, setBroker] = useState<ScreenerBroker>('FYERS');
  const [universe, setUniverse] = useState<Universe>(50);
  /** The date of the pre-open file to screen. Its price bands are used too; both are uploaded in Stock Search. */
  const [tradingDate, setTradingDate] = useState(todayIst);
  const [showAllPlans, setShowAllPlans] = useState(false);
  /** The Level 1 model chosen in Settings. A saved run names the model it used. */
  const [levelOneModel, setLevelOneModel] = useState<LevelOneModel>();
  const bandDate = tradingDate;
  const [bandReport, setBandReport] = useState<PriceBandReport | null>();
  const [bandList, setBandList] = useState<PriceBandListSummary | null>();
  const open = useRef(true);
  /** Set once the page has results or a scan has started, so a late reply cannot replace newer results. */
  const restored = useRef(false);

  useEffect(() => {
    open.current = true;
    return () => { open.current = false; };
  }, []);

  useEffect(() => {
    void loadAiModelSettings(session.accessToken).then((settings) => setLevelOneModel(settings.preOpenLevelOne))
      .catch(() => setLevelOneModel(undefined));
  }, [session.accessToken]);

  useEffect(() => {
    void loadFyersConnection(session.accessToken).then(setFyers).catch(() => setFyers(undefined));
    if (new URLSearchParams(window.location.search).get('provider') === 'fyers') {
      window.history.replaceState({}, '', window.location.pathname);
      setNotice('FYERS authorization completed. Refreshing connection status…');
      window.setTimeout(() => loadFyersConnection(session.accessToken).then((status) => {
        setFyers(status); setNotice(status.connected ? 'FYERS is connected and ready for the pre-open scan.' : 'FYERS authorization did not complete.');
      }).catch((failure) => setNotice(message(failure, 'FYERS status is unavailable.'))), 500);
    }
  }, [session.accessToken]);

  /** Shows the newest saved results of the chosen date. The date cannot change while a run is in progress. */
  useEffect(() => {
    let current = true;
    restored.current = false;
    setLevelOne(undefined); setResults([]); setFailures([]); setSelected([]); setShowAllPlans(false);
    void loadLatestPreOpenScan(session.accessToken, tradingDate).then((saved) => {
      if (!current || !open.current || restored.current || !saved) return;
      restored.current = true;
      setLevelOne({ runId: saved.runId, run: saved.run }); setResults(saved.plans);
    }).catch((failure) => {
      if (current && open.current && !restored.current) setNotice(`The saved results of ${tradingDate} could not be loaded. ${message(failure, '')}`);
    });
    return () => { current = false; };
  }, [session.accessToken, tradingDate]);

  useEffect(() => {
    let current = true;
    setBandReport(undefined); setBandList(undefined);
    void loadPriceBandReport(session.accessToken, bandDate).then((report) => { if (current) setBandReport(report); })
      .catch((failure) => { if (current) { setBandReport(null); setNotice(message(failure, 'The NSE price band report could not be loaded.')); } });
    void loadPriceBandList(session.accessToken, bandDate).then((list) => { if (current) setBandList(list); })
      .catch((failure) => { if (current) { setBandList(null); setNotice(message(failure, 'The NSE price band list could not be loaded.')); } });
    return () => { current = false; };
  }, [session.accessToken, bandDate]);

  /**
   * Runs Level 1 on the chosen date's pre-open file. Level 2 runs only when the user selects stocks and asks for it.
   * The previous ranking stays until the new one is ready. Level 2 plans stay until new ones replace them.
   */
  async function scan() {
    if (broker !== 'FYERS') return setNotice('Zerodha is not available yet. Choose FYERS.');
    if (!fyers?.connected) return setNotice('Connect FYERS in Settings before you run the screener.');
    const accountId = fyers.accountId;
    if (!accountId) return setNotice('Reconnect FYERS in Settings because its account identity is unavailable.');
    restored.current = true;
    setNotice(''); setRunning('LEVEL_ONE');
    try {
      const next = await runPreOpenLevelOne(session.accessToken, { broker, brokerAccountId: accountId, universe, tradingDate });
      if (!open.current) return;
      setLevelOne(next); setFailures([]); setSelected([]); setShowAllPlans(false);
    } catch (failure) { setNotice(message(failure, 'The pre-open scan failed.')); }
    finally { if (open.current) setRunning(undefined); }
  }

  /**
   * Plans the selected stocks, several at a time and started in Level 1 order; each request still holds one stock, and
   * each plan is shown as soon as it is ready. A stock that fails stays selected, so it can be run again.
   */
  async function planScalps(run: { runId: string; run: PreOpenLevelOneRun }, symbols: string[], accountId: string) {
    if (symbols.length === 0) return;
    setFailures([]); setQueue(symbols); setRunning('LEVEL_TWO');
    await runInParallel(symbols, LEVEL_TWO_PARALLEL_REQUESTS,
      (symbol) => runPreOpenLevelTwo(session.accessToken, run.runId, accountId, symbol),
      (symbol, result) => {
        // Results arrive out of order, so remove this stock rather than the first one in the queue.
        setQueue((current) => current.filter((value) => value !== symbol));
        if (result.status === 'rejected') {
          setFailures((current) => [...current, { symbol, reason: message(result.reason, 'Level 2 analysis failed.') }]);
          return;
        }
        setResults((current) => withResult(current, result.value));
        setSelected((current) => current.filter((value) => value !== symbol));
      }, () => open.current);
    if (open.current) setRunning(undefined);
  }

  function planSelected() {
    const accountId = fyers?.accountId;
    if (!levelOne || !accountId || selected.length === 0) return;
    void planScalps(levelOne, levelOne.run.stocks.map((stock) => stock.mover.symbol)
      .filter((symbol) => selected.includes(symbol)), accountId);
  }

  const toggle = (symbol: string) => setSelected((current) => current.includes(symbol)
    ? current.filter((value) => value !== symbol) : [...current, symbol]);

  const intradayBands = (bandReport?.changes ?? []).filter((change) => change.intradaySeries)
    .sort((left, right) => BAND_ORDER.indexOf(left.priority) - BAND_ORDER.indexOf(right.priority)
      || left.symbol.localeCompare(right.symbol));
  const otherSeries = (bandReport?.changes.length ?? 0) - intradayBands.length;
  const run = levelOne?.run;
  const levelOneName = LEVEL_ONE_MODEL_LABEL[levelOneModel ?? 'OLLAMA'];
  const allSelected = run !== undefined && selected.length === run.stocks.length;
  const runs = results.map((result) => result.run);
  const scalps = rankPlans(runs.map((scalp) => scalp.plan))
    .map((plan) => runs.find((scalp) => scalp.plan.symbol === plan.symbol)!);
  const shownScalps = showAllPlans ? scalps : scalps.slice(0, TOP_PLANS);
  const trades = scalps.filter(({ plan }) => plan.decision !== 'NO_TRADE').length;
  const latest = scalps.reduce<typeof scalps[number] | undefined>((last, scalp) =>
    last && last.generatedAt >= scalp.generatedAt ? last : scalp, undefined);
  const fromEarlierScan = results.some((result) => result.levelOneRunId !== levelOne?.runId);

  return <section className="intraday-engine">
    <div className="intraday-title"><div><p className="eyebrow">NSE PRE-OPEN FILE · RESEARCH</p><h2>Intraday Screener</h2><p>Find the best pre-open gainers and losers among your broker’s approved intraday stocks, then plan scalps for the first 30 minutes of trading.</p></div><span>RESEARCH · NO AUTO-EXECUTION</span></div>

    {notice && <p className="engine-note" role="status">{notice}</p>}

    <section className="category-workspace">
      <div className="section-heading"><div><p className="eyebrow">STEP 1 · PRE-OPEN SCAN</p><h3>Explore by setup</h3><p>Upload the date’s NSE pre-open market file and your FYERS-approved intraday list in Stock Search first. Then select stocks from the Level 1 list for Level 2. Before 9:16 AM IST Level 2 plans from the pre-open file and the last three sessions; after that it adds today’s completed candles.</p></div><span>TOP 20</span></div>
      <div className="screener-controls">
        <label>Broker<select value={broker} disabled={Boolean(running)} onChange={(event) => setBroker(event.target.value as ScreenerBroker)}>
          <option value="FYERS">FYERS</option><option value="ZERODHA" disabled>Zerodha · coming soon</option></select></label>
        <label>Universe<select value={universe} disabled={Boolean(running)} onChange={(event) => setUniverse(Number(event.target.value) as Universe)}>
          {UNIVERSES.map((size) => <option key={size} value={size}>{size} stocks · {size / 2} gainers + {size / 2} losers</option>)}</select></label>
        <label>Date<input type="date" value={tradingDate} max={todayIst()} disabled={Boolean(running)}
          onChange={(event) => { if (event.target.value) setTradingDate(event.target.value); }} /></label>
        <button className="start-engine" type="button" disabled={Boolean(running)} onClick={() => void scan()}>{
          running === 'LEVEL_ONE' ? 'Running Level 1…' : fyers?.connected ? '⌕ Get the Pre-open Qualified Stocks' : 'Connect FYERS in Settings to get stocks'}</button>
      </div>
      <div className="band-upload">
        <div><b>NSE price bands for today</b><p>The scan uses NSE’s complete band list for every stock’s circuit limits, and the band change report to add EQ stocks whose band was widened. Upload them in Stock Search as File types Security List and Price Band Change. A band is never a buy or sell signal.</p></div>
      </div>
      <p className="band-status" role="status">{bandList === undefined ? 'Checking the NSE price band list…'
        : bandList === null ? `No Security List for ${bandDate}. Circuit limits will be known only for stocks whose band changed.`
          : `Security List for ${bandList.effectiveDate}: ${bandList.bandedStocks.toLocaleString('en-IN')} EQ stocks with a band${bandList.noBandStocks > 0 ? `, ${bandList.noBandStocks.toLocaleString('en-IN')} with no fixed band` : ''}.`}</p>
      <p className="band-status" role="status">{bandReport === undefined ? 'Checking the NSE price band report…'
        : bandReport === null ? `No Price Band Change report for ${bandDate}. Stocks outside the Nifty 500 with a widened band will not be added.`
          : `${bandReport.changes.length} band changes for ${bandReport.effectiveDate}: ${intradayBands.length} EQ stocks shown below${otherSeries > 0 ? `, ${otherSeries} BE, ST or SM stocks left out because they are not intraday series` : ''}.`}</p>
      {intradayBands.length > 0 && <div className="engine-table band-table"><table>
        <thead><tr><th>Stock</th><th>Band</th><th>Change</th><th>Screening priority</th></tr></thead>
        <tbody>{intradayBands.map((change) => <tr key={change.symbol}><th scope="row">{change.symbol}<small>{change.securityName}</small></th>
          <td><Band value={change} /></td><td>{change.changePercentagePoints > 0 ? '+' : ''}{change.changePercentagePoints} pp</td>
          <td className={`band-priority ${change.priority.toLowerCase()}`}>{BAND_LABEL[change.priority]}</td></tr>)}</tbody>
      </table></div>}
    </section>

    <section className="qualified-panel" aria-busy={running === 'LEVEL_ONE'}>
      <div className="section-heading"><div><p className="eyebrow">STEP 2 · LEVEL 1 ANALYSIS</p><h3>Pre-open qualified stocks</h3><p>{run
        ? `${run.pricedStocks} of ${run.universeStocks} approved stocks moved in the pre-open file uploaded at ${istTime(run.pricedAt)} IST for ${run.tradingDate}${run.universe ? `. Compared the largest ${run.universe / 2} gainers and ${run.universe / 2} losers` : ''}. ${run.model}`
        : `The ${levelOneName} agent picks the best 10 gainers and 10 losers from the largest movers in the pre-open file. Choose the model in Settings.`}</p></div><span>{(run && running !== 'LEVEL_ONE' ? levelOneModelLabel(run.model) : levelOneName).toUpperCase()}</span></div>
      {run && running === 'LEVEL_ONE' && <p className="level-two-queue" role="status"><b>Level 1 is ranking the stocks</b><span>The previous results stay here until it finishes.</span></p>}
      {run?.warnings.map((warning) => <p className="engine-note" key={warning}>{warning}</p>)}
      {!run ? <div className="screener-empty"><i>◎</i><div><b>{running === 'LEVEL_ONE' ? 'Level 1 is ranking the stocks' : 'No pre-open stocks yet'}</b><p>{running === 'LEVEL_ONE'
        ? (levelOneModel === 'HAIKU' ? 'Haiku usually answers in under half a minute.' : 'The local Ollama model can take a minute or two.')
        : 'Select Get the Pre-open Qualified Stocks to start.'}</p></div></div>
        : <div className="engine-table"><table>
          <thead><tr><th><input type="checkbox" aria-label="Select all stocks for Level 2" checked={allSelected} disabled={Boolean(running)}
            onChange={() => setSelected(allSelected ? [] : run.stocks.map((stock) => stock.mover.symbol))} /></th><th>Rank</th><th>Stock</th><th>Previous close</th><th>Pre-open price</th><th>Change</th><th>Auction volume</th><th>Band</th><th>Bias</th><th>Score</th><th>Level 1 analysis</th></tr></thead>
          <tbody>{run.stocks.map(({ rank, mover, bias, score, analysis }) => <tr key={mover.symbol} className={selected.includes(mover.symbol) ? 'selected' : ''}>
            <td><input type="checkbox" aria-label={`Select ${mover.symbol} for Level 2`} checked={selected.includes(mover.symbol)}
              disabled={Boolean(running)} onChange={() => toggle(mover.symbol)} /></td><td>{rank}</td><th scope="row">{mover.symbol}<small>{mover.side === 'GAINER' ? 'Gainer' : 'Loser'}</small></th>
            <td>{rupees(mover.previousClose)}</td><td>{rupees(mover.preOpenPrice)}</td>
            <td className={mover.percentChange > 0 ? 'positive' : 'negative'}>{mover.percentChange > 0 ? '+' : ''}{mover.percentChange.toFixed(2)}%</td>
            <td>{mover.auctionVolume?.toLocaleString('en-IN') ?? '—'}</td>
            <td>{mover.priceBand ? <Band value={mover.priceBand} /> : mover.bandPercent ? `${mover.bandPercent}%` : '—'}</td>
            <td><Direction value={bias} /></td><td><b>{score}</b></td><td className="analysis">{analysis}</td>
          </tr>)}</tbody>
        </table></div>}
      {run && <div className="level-two-action"><p>{selected.length === 0 ? 'Select all stocks or only the ones you want to send to Level 2.'
        : `${selected.length} of ${run.stocks.length} stocks selected`}</p>
        <button className="start-engine" type="button" disabled={Boolean(running) || selected.length === 0} onClick={planSelected}>{
          running === 'LEVEL_TWO' ? 'Running Level 2…' : 'Run Level 2 analysis'}</button></div>}
    </section>

    <section className="consolidated-panel" aria-busy={running === 'LEVEL_TWO'}>
      <div className="section-heading"><div><p className="eyebrow">STEP 3 · LEVEL 2 ANALYSIS</p><h3>Scalping plans · 9:15 to 9:45 AM</h3><p>{latest
        ? `${trades} of ${scalps.length} stocks have a trade plan. Showing ${showAllPlans ? 'all' : `the top ${Math.min(TOP_PLANS, scalps.length)}`}: trades first, then by conviction. Last result at ${istTime(latest.generatedAt)} IST. ${latest.model}`
        : 'The Haiku 5.5 agent plans each scalp from the pre-open file and the last three sessions of five-minute candles, plus today’s completed candles once the market is open.'}</p></div><span>HAIKU 5.5</span></div>
      {queue.length > 0 && <p className="level-two-queue" role="status"><b>Analysing {queue.slice(0, LEVEL_TWO_PARALLEL_REQUESTS).join(', ')}</b>{queue.length > LEVEL_TWO_PARALLEL_REQUESTS && <span>Waiting: {queue.slice(LEVEL_TWO_PARALLEL_REQUESTS).join(', ')}</span>}</p>}
      {failures.length > 0 && <div className="engine-note"><p>No plan for these stocks. They stay selected, so you can run Level 2 again.</p>
        <ul>{failures.map((failure) => <li key={failure.symbol}><b>{failure.symbol}</b> {failure.reason}</li>)}</ul></div>}
      {fromEarlierScan && <p className="engine-note">These plans and their ranks are from an earlier scan today. They stay here until you run Level 2 on the new ranking.</p>}
      {scalps.length === 0 ? <div className="screener-empty"><i>◎</i><div><b>No scalping plans yet</b><p>{running === 'LEVEL_TWO'
        ? 'Each plan appears here as soon as it is ready.' : 'Select stocks in the Level 1 list, then run Level 2 analysis.'}</p></div></div>
        : <div className="scalp-list">{shownScalps.map(({ plan, windowStart, windowEnd }) => <article key={plan.symbol} className={plan.decision === 'NO_TRADE' ? 'no-trade' : plan.circuitRisk ? 'circuit-risk' : ''}>
          <header><span>#{plan.levelOneRank}</span><h4>{plan.symbol}</h4><Direction value={plan.decision} /><small>{plan.conviction.toLowerCase()} conviction</small></header>
          {plan.circuitRisk && <div className="circuit-risk-alert" role="alert"><b>⚠ Circuit risk · {plan.circuitRisk.side === 'UPPER' ? 'upper' : 'lower'} circuit {rupees(plan.circuitRisk.limit)}</b>
            <p>{plan.circuitRisk.warning}</p></div>}
          {plan.levelOneConflict && plan.levelOneBias && <div className="level-conflict"><b>Conflicts with Level 1</b>
            <p>Level 1: <Direction value={plan.levelOneBias} /> Haiku: <Direction value={plan.decision} /></p><p>{plan.levelOneConflict}</p></div>}
          {plan.decision !== 'NO_TRADE' && <dl className="scalp-prices"><div><dt>Entry</dt><dd>{rupees(plan.entry)}</dd></div><div><dt>Stop</dt><dd>{rupees(plan.stopLoss)}</dd></div><div><dt>Target</dt><dd>{rupees(plan.target)}</dd></div><div><dt>Reward : risk</dt><dd>{plan.riskReward?.toFixed(2)}</dd></div></dl>}
          {plan.circuitLimits && <p className="circuit-limits">Circuit limits {rupees(plan.circuitLimits.lower)} to {rupees(plan.circuitLimits.upper)} · {plan.circuitLimits.bandPercent}% band</p>}
          <dl><dt>Trigger</dt><dd>{plan.trigger}</dd><dt>Why</dt><dd>{plan.rationale}</dd><dt>Risk</dt><dd>{plan.risk}</dd></dl>
          <small>Planned for {windowStart} to {windowEnd} IST from {planEvidence(plan)}</small>
        </article>)}</div>}
      {scalps.length > TOP_PLANS && <button className="show-all-plans" type="button" onClick={() => setShowAllPlans((value) => !value)}>{
        showAllPlans ? `Show the top ${TOP_PLANS} only` : `Show all ${scalps.length} plans`}</button>}
    </section>

    <div className="freshness-rule">ⓘ These plans are AI research, not trading instructions. Scores and conviction are not probabilities of profit. Level 2 always picks a direction, so skip the trade if its trigger does not happen or its conviction is too low for you. Check the live price before you act, and close any scalp by 9:45 AM.</div>
  </section>;
}
