import { useEffect, useRef, useState } from 'react';
import { AuthSession } from './auth';
import { FyersConnectionStatus, loadFyersConnection } from './fyers';
import {
  bandFileKind, bandReportDate, loadLatestPreOpenScan, loadPriceBandList, loadPriceBandReport, PreOpenLevelOneRun,
  PreOpenLevelTwoResult, PriceBandChange, PriceBandListSummary, PriceBandReport, runOneByOne, runPreOpenLevelOne,
  runPreOpenLevelTwo, ScalpDirection, uploadPriceBandList, uploadPriceBandReport, withResult,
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
  const [bandDate, setBandDate] = useState(todayIst);
  const [bandReport, setBandReport] = useState<PriceBandReport | null>();
  const [bandList, setBandList] = useState<PriceBandListSummary | null>();
  const [bandBusy, setBandBusy] = useState(false);
  const bandFile = useRef<HTMLInputElement>(null);
  const open = useRef(true);
  /** Set once the page has results or a scan has started, so a late reply cannot replace newer results. */
  const restored = useRef(false);

  useEffect(() => {
    open.current = true;
    return () => { open.current = false; };
  }, []);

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

  useEffect(() => {
    void loadLatestPreOpenScan(session.accessToken).then((saved) => {
      if (!open.current || restored.current || !saved) return;
      restored.current = true;
      setLevelOne({ runId: saved.runId, run: saved.run }); setResults(saved.plans);
    }).catch((failure) => {
      if (open.current && !restored.current) setNotice(`Today’s saved results could not be loaded. ${message(failure, '')}`);
    });
  }, [session.accessToken]);

  useEffect(() => {
    let current = true;
    setBandReport(undefined); setBandList(undefined);
    void loadPriceBandReport(session.accessToken, bandDate).then((report) => { if (current) setBandReport(report); })
      .catch((failure) => { if (current) { setBandReport(null); setNotice(message(failure, 'The NSE price band report could not be loaded.')); } });
    void loadPriceBandList(session.accessToken, bandDate).then((list) => { if (current) setBandList(list); })
      .catch((failure) => { if (current) { setBandList(null); setNotice(message(failure, 'The NSE price band list could not be loaded.')); } });
    return () => { current = false; };
  }, [session.accessToken, bandDate]);

  /** The date in NSE's file name wins, because the bands apply to that day and not to the day of upload. */
  async function uploadBands(file: File | undefined) {
    if (!file) return;
    setBandBusy(true); setNotice('');
    try {
      const kind = bandFileKind((await file.text()).split(/\r?\n/, 1)[0] ?? '');
      if (!kind) throw new Error('Upload NSE’s eq_band_changes or sec_list CSV.');
      const effectiveDate = bandReportDate(file.name, kind) ?? bandDate;
      if (kind === 'LIST') {
        const list = await uploadPriceBandList(session.accessToken, effectiveDate, file);
        if (list.effectiveDate !== bandDate) setBandDate(list.effectiveDate); else setBandList(list);
      } else {
        const report = await uploadPriceBandReport(session.accessToken, effectiveDate, file);
        if (report.effectiveDate !== bandDate) setBandDate(report.effectiveDate); else setBandReport(report);
      }
    } catch (failure) { setNotice(message(failure, 'The NSE price band report could not be uploaded.')); }
    finally { setBandBusy(false); if (bandFile.current) bandFile.current.value = ''; }
  }

  /** The previous ranking stays until the new one is ready. Level 2 plans stay until new ones replace them. */
  async function scan() {
    if (!fyers?.connected) return setNotice('Connect FYERS in Settings before you run the pre-open scan.');
    if (!fyers.accountId) return setNotice('Reconnect FYERS in Settings because its account identity is unavailable.');
    restored.current = true;
    setNotice(''); setRunning('LEVEL_ONE');
    try {
      const next = await runPreOpenLevelOne(session.accessToken);
      setLevelOne(next); setFailures([]); setSelected([]);
    } catch (failure) { setNotice(message(failure, 'The pre-open scan failed.')); }
    finally { setRunning(undefined); }
  }

  /** Level 2 gets one stock at a time, in Level 1 order. A stock that fails stays selected. */
  async function planScalps() {
    const accountId = fyers?.accountId;
    if (!levelOne || !accountId || selected.length === 0) return;
    const symbols = levelOne.run.stocks.map((stock) => stock.mover.symbol).filter((symbol) => selected.includes(symbol));
    setFailures([]); setQueue(symbols); setRunning('LEVEL_TWO');
    await runOneByOne(symbols, (symbol) => runPreOpenLevelTwo(session.accessToken, levelOne.runId, accountId, symbol),
      (symbol, result) => {
        setQueue((current) => current.slice(1));
        if (result.status === 'rejected') {
          setFailures((current) => [...current, { symbol, reason: message(result.reason, 'Level 2 analysis failed.') }]);
          return;
        }
        setResults((current) => withResult(current, result.value));
        setSelected((current) => current.filter((value) => value !== symbol));
      }, () => open.current);
    if (open.current) setRunning(undefined);
  }

  const toggle = (symbol: string) => setSelected((current) => current.includes(symbol)
    ? current.filter((value) => value !== symbol) : [...current, symbol]);

  const intradayBands = (bandReport?.changes ?? []).filter((change) => change.intradaySeries)
    .sort((left, right) => BAND_ORDER.indexOf(left.priority) - BAND_ORDER.indexOf(right.priority)
      || left.symbol.localeCompare(right.symbol));
  const otherSeries = (bandReport?.changes.length ?? 0) - intradayBands.length;
  const run = levelOne?.run;
  const allSelected = run !== undefined && selected.length === run.stocks.length;
  const scalps = results.map((result) => result.run).sort((left, right) => left.plan.levelOneRank - right.plan.levelOneRank);
  const trades = scalps.filter(({ plan }) => plan.decision !== 'NO_TRADE').length;
  const latest = scalps.reduce<typeof scalps[number] | undefined>((last, scalp) =>
    last && last.generatedAt >= scalp.generatedAt ? last : scalp, undefined);
  const fromEarlierScan = results.some((result) => result.levelOneRunId !== levelOne?.runId);

  return <section className="intraday-engine">
    <div className="intraday-title"><div><p className="eyebrow">NIFTY 500 · PRE-OPEN RESEARCH</p><h2>Intraday Screener</h2><p>Find the top pre-open gainers and losers, then plan scalps for the first 30 minutes of trading.</p></div><span>RESEARCH · NO AUTO-EXECUTION</span></div>

    {notice && <p className="engine-note" role="status">{notice}</p>}

    <section className="category-workspace">
      <div className="section-heading"><div><p className="eyebrow">STEP 1 · PRE-OPEN SCAN</p><h3>Explore by setup</h3><p>Run it between 9:08 and 9:15 AM IST, when the pre-open prices are final.</p></div><span>TOP 20</span></div>
      <div className="screener-controls">
        <label>Universe<select disabled><option>Nifty 500 · NSE EQ</option></select></label>
        <label>Timeframe<select disabled><option>5 minutes</option></select></label>
        <label>Recommendations<select disabled><option>Top 20 gainers and losers</option></select></label>
        <button className="start-engine" type="button" disabled={Boolean(running)} onClick={() => void scan()}>{
          running === 'LEVEL_ONE' ? 'Running Level 1…' : fyers?.connected ? '⌕ Get the Pre-open Qualified Stocks' : 'Connect FYERS in Settings to get stocks'}</button>
      </div>
      <div className="band-upload">
        <div><b>NSE price bands</b><p>Upload NSE’s complete band list (sec_list CSV) and its band change report (eq_band_changes CSV) before the open, one file at a time. The list is saved for the next weekday after its file date, because it already holds that day’s bands; without a date in the file name, the effective date above is used. The list gives every stock’s circuit limits. The change report adds EQ stocks whose band was widened. A band is never a buy or sell signal.</p></div>
        <label>Effective date<input type="date" value={bandDate} onChange={(event) => setBandDate(event.target.value)} /></label>
        <button type="button" className="band-upload-button" disabled={bandBusy} onClick={() => bandFile.current?.click()}>{bandBusy ? 'Uploading…' : 'Upload band CSV'}</button>
        <input hidden ref={bandFile} type="file" accept=".csv" onChange={(event) => void uploadBands(event.target.files?.[0])} />
      </div>
      <p className="band-status" role="status">{bandList === undefined ? 'Checking the NSE price band list…'
        : bandList === null ? `No complete band list for ${bandDate}.${bandDate === todayIst() ? ' Circuit limits will be known only for stocks whose band changed.' : ''}`
          : `Complete band list for ${bandList.effectiveDate}: ${bandList.bandedStocks.toLocaleString('en-IN')} EQ stocks with a band${bandList.noBandStocks > 0 ? `, ${bandList.noBandStocks.toLocaleString('en-IN')} with no fixed band` : ''}.`}</p>
      <p className="band-status" role="status">{bandReport === undefined ? 'Checking the NSE price band report…'
        : bandReport === null ? `No band change report for ${bandDate}.${bandDate === todayIst() ? ' Stocks outside the Nifty 500 with a widened band will not be added.' : ''}`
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
        ? `${run.pricedStocks} of ${run.universeStocks} stocks priced at ${istTime(run.pricedAt)} IST on ${run.tradingDate}. ${run.model}`
        : 'The Ollama agent selects and ranks 20 stocks from the largest pre-open gainers and losers.'}</p></div><span>OLLAMA</span></div>
      {run && running === 'LEVEL_ONE' && <p className="level-two-queue" role="status"><b>Level 1 is ranking the stocks</b><span>The previous results stay here until it finishes.</span></p>}
      {run?.warnings.map((warning) => <p className="engine-note" key={warning}>{warning}</p>)}
      {!run ? <div className="screener-empty"><i>◎</i><div><b>{running === 'LEVEL_ONE' ? 'Level 1 is ranking the stocks' : 'No pre-open stocks yet'}</b><p>{running === 'LEVEL_ONE'
        ? 'The local Ollama model can take a few minutes.' : 'Select Get the Pre-open Qualified Stocks to start.'}</p></div></div>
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
      {run && <div className="level-two-action"><p>{selected.length === 0 ? 'Select the stocks you want to send to Level 2.'
        : `${selected.length} of ${run.stocks.length} stocks selected`}</p>
        <button className="start-engine" type="button" disabled={Boolean(running) || selected.length === 0} onClick={() => void planScalps()}>{
          running === 'LEVEL_TWO' ? 'Running Level 2…' : 'Run Level 2 analysis'}</button></div>}
    </section>

    <section className="consolidated-panel" aria-busy={running === 'LEVEL_TWO'}>
      <div className="section-heading"><div><p className="eyebrow">STEP 3 · LEVEL 2 ANALYSIS</p><h3>Scalping plans · 9:15 to 9:45 AM</h3><p>{latest
        ? `${trades} of ${scalps.length} stocks have a trade plan. Last result at ${istTime(latest.generatedAt)} IST. ${latest.model}`
        : 'The Haiku 5.5 agent plans each scalp from the previous day’s five-minute candles and recent daily prices.'}</p></div><span>HAIKU 5.5</span></div>
      {queue.length > 0 && <p className="level-two-queue" role="status"><b>Analysing {queue[0]}</b>{queue.length > 1 && <span>Waiting: {queue.slice(1).join(', ')}</span>}</p>}
      {failures.length > 0 && <div className="engine-note"><p>No plan for these stocks. They stay selected, so you can run Level 2 again.</p>
        <ul>{failures.map((failure) => <li key={failure.symbol}><b>{failure.symbol}</b> {failure.reason}</li>)}</ul></div>}
      {fromEarlierScan && <p className="engine-note">These plans and their ranks are from an earlier scan today. They stay here until you run Level 2 on the new ranking.</p>}
      {scalps.length === 0 ? <div className="screener-empty"><i>◎</i><div><b>No scalping plans yet</b><p>{running === 'LEVEL_TWO'
        ? 'Each plan appears here as soon as it is ready.' : 'Select stocks in the Level 1 ranking, then run Level 2 analysis.'}</p></div></div>
        : <div className="scalp-list">{scalps.map(({ plan, windowStart, windowEnd }) => <article key={plan.symbol} className={plan.decision === 'NO_TRADE' ? 'no-trade' : plan.circuitRisk ? 'circuit-risk' : ''}>
          <header><span>#{plan.levelOneRank}</span><h4>{plan.symbol}</h4><Direction value={plan.decision} /><small>{plan.conviction.toLowerCase()} conviction</small></header>
          {plan.circuitRisk && <div className="circuit-risk-alert" role="alert"><b>⚠ Circuit risk · {plan.circuitRisk.side === 'UPPER' ? 'upper' : 'lower'} circuit {rupees(plan.circuitRisk.limit)}</b>
            <p>{plan.circuitRisk.warning}</p></div>}
          {plan.levelOneConflict && plan.levelOneBias && <div className="level-conflict"><b>Conflicts with Level 1</b>
            <p>Level 1: <Direction value={plan.levelOneBias} /> Haiku: <Direction value={plan.decision} /></p><p>{plan.levelOneConflict}</p></div>}
          {plan.decision !== 'NO_TRADE' && <dl className="scalp-prices"><div><dt>Entry</dt><dd>{rupees(plan.entry)}</dd></div><div><dt>Stop</dt><dd>{rupees(plan.stopLoss)}</dd></div><div><dt>Target</dt><dd>{rupees(plan.target)}</dd></div><div><dt>Reward : risk</dt><dd>{plan.riskReward?.toFixed(2)}</dd></div></dl>}
          {plan.circuitLimits && <p className="circuit-limits">Circuit limits {rupees(plan.circuitLimits.lower)} to {rupees(plan.circuitLimits.upper)} · {plan.circuitLimits.bandPercent}% band</p>}
          <dl><dt>Trigger</dt><dd>{plan.trigger}</dd><dt>Why</dt><dd>{plan.rationale}</dd><dt>Risk</dt><dd>{plan.risk}</dd></dl>
          <small>Planned for {windowStart} to {windowEnd} IST from {plan.previousSessionCandles} candles of {plan.previousSession}</small>
        </article>)}</div>}
    </section>

    <div className="freshness-rule">ⓘ These plans are AI research, not trading instructions. Scores and conviction are not probabilities of profit. Level 2 always picks a direction, so skip the trade if its trigger does not happen or its conviction is too low for you. Check the live price before you act, and close any scalp by 9:45 AM.</div>
  </section>;
}
