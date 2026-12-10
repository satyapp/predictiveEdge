import { useEffect, useState } from 'react';
import { AuthSession } from './auth';
import { FyersConnectionStatus, loadFyersConnection } from './fyers';
import {
  orderPlans, PreOpenLevelOneRun, PreOpenLevelTwoRun, runPreOpenLevelOne, runPreOpenLevelTwo, ScalpDirection,
} from './preOpenScalp';
import './intraday-opportunity-engine.css';

const rupees = (value: number | null) => value === null ? '—'
  : `₹${value.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
const istTime = (value: string) =>
  new Date(value).toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit' });
const message = (failure: unknown, fallback: string) => failure instanceof Error ? failure.message : fallback;

function Direction({ value }: { value: ScalpDirection }) {
  return <em className={`direction ${value === 'LONG' ? 'long' : value === 'SHORT' ? 'short' : 'none'}`}>
    {value.replace('_', ' ')}</em>;
}

export function IntradayOpportunityEngine({ session }: { session: AuthSession }) {
  const [fyers, setFyers] = useState<FyersConnectionStatus>();
  const [levelOne, setLevelOne] = useState<{ runId: string; run: PreOpenLevelOneRun }>();
  const [levelTwo, setLevelTwo] = useState<PreOpenLevelTwoRun>();
  const [running, setRunning] = useState<'LEVEL_ONE' | 'LEVEL_TWO'>();
  const [notice, setNotice] = useState('');
  const [levelTwoError, setLevelTwoError] = useState('');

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

  async function scan() {
    if (!fyers?.connected) return setNotice('Connect FYERS in Settings before you run the pre-open scan.');
    if (!fyers.accountId) return setNotice('Reconnect FYERS in Settings because its account identity is unavailable.');
    setNotice(''); setLevelOne(undefined); setLevelTwo(undefined); setLevelTwoError(''); setRunning('LEVEL_ONE');
    try {
      const result = await runPreOpenLevelOne(session.accessToken);
      setLevelOne(result);
      await planScalps(result.runId, fyers.accountId);
    } catch (failure) { setNotice(message(failure, 'The pre-open scan failed.')); }
    finally { setRunning(undefined); }
  }

  /** Runs on its own after a failure, so a retry does not repeat the slower Level 1 analysis. */
  async function planScalps(runId: string, accountId: string) {
    setLevelTwoError(''); setRunning('LEVEL_TWO');
    try {
      setLevelTwo((await runPreOpenLevelTwo(session.accessToken, runId, accountId)).run);
    } catch (failure) { setLevelTwoError(message(failure, 'Level 2 analysis failed.')); }
    finally { setRunning(undefined); }
  }

  const run = levelOne?.run;
  const plans = levelTwo ? orderPlans(levelTwo.plans) : [];
  const trades = plans.filter((plan) => plan.decision !== 'NO_TRADE').length;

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
          running === 'LEVEL_ONE' ? 'Running Level 1…' : running === 'LEVEL_TWO' ? 'Running Level 2…'
            : fyers?.connected ? '⌕ Get the Pre-open Qualified Stocks' : 'Connect FYERS in Settings to get stocks'}</button>
      </div>
    </section>

    <section className="qualified-panel" aria-busy={running === 'LEVEL_ONE'}>
      <div className="section-heading"><div><p className="eyebrow">STEP 2 · LEVEL 1 ANALYSIS</p><h3>Pre-open qualified stocks</h3><p>{run
        ? `${run.pricedStocks} of ${run.universeStocks} stocks priced at ${istTime(run.pricedAt)} IST on ${run.tradingDate}. ${run.model}`
        : 'The Ollama agent selects and ranks 20 stocks from the largest pre-open gainers and losers.'}</p></div><span>OLLAMA</span></div>
      {run?.warnings.map((warning) => <p className="engine-note" key={warning}>{warning}</p>)}
      {!run ? <div className="screener-empty"><i>◎</i><div><b>{running === 'LEVEL_ONE' ? 'Level 1 is ranking the stocks' : 'No pre-open stocks yet'}</b><p>{running === 'LEVEL_ONE'
        ? 'The local Ollama model can take a few minutes.' : 'Select Get the Pre-open Qualified Stocks to start.'}</p></div></div>
        : <div className="engine-table"><table>
          <thead><tr><th>Rank</th><th>Stock</th><th>Previous close</th><th>Pre-open price</th><th>Change</th><th>Auction volume</th><th>Bias</th><th>Score</th><th>Level 1 analysis</th></tr></thead>
          <tbody>{run.stocks.map(({ rank, mover, bias, score, analysis }) => <tr key={mover.symbol}>
            <td>{rank}</td><th scope="row">{mover.symbol}<small>{mover.side === 'GAINER' ? 'Gainer' : 'Loser'}</small></th>
            <td>{rupees(mover.previousClose)}</td><td>{rupees(mover.preOpenPrice)}</td>
            <td className={mover.percentChange > 0 ? 'positive' : 'negative'}>{mover.percentChange > 0 ? '+' : ''}{mover.percentChange.toFixed(2)}%</td>
            <td>{mover.auctionVolume?.toLocaleString('en-IN') ?? '—'}</td>
            <td><Direction value={bias} /></td><td><b>{score}</b></td><td className="analysis">{analysis}</td>
          </tr>)}</tbody>
        </table></div>}
    </section>

    <section className="consolidated-panel" aria-busy={running === 'LEVEL_TWO'}>
      <div className="section-heading"><div><p className="eyebrow">STEP 3 · LEVEL 2 ANALYSIS</p><h3>Scalping plans · 9:15 to 9:45 AM</h3><p>{levelTwo
        ? `${trades} of ${plans.length} stocks have a trade plan. Created at ${istTime(levelTwo.generatedAt)} IST. ${levelTwo.model}`
        : 'The Haiku 5.5 agent plans each scalp from the previous day’s five-minute candles and recent daily prices.'}</p></div><span>HAIKU 5.5</span></div>
      {levelTwoError && <div className="engine-note" role="alert"><p>{levelTwoError}</p><button type="button" disabled={Boolean(running) || !levelOne || !fyers?.accountId}
        onClick={() => void planScalps(levelOne!.runId, fyers!.accountId!)}>Try Level 2 again</button></div>}
      {levelTwo && levelTwo.failures.length > 0 && <div className="engine-note"><p>{levelTwo.failures.length} stocks have no plan:</p>
        <ul>{levelTwo.failures.map((failure) => <li key={failure.symbol}><b>{failure.symbol}</b> {failure.reason}</li>)}</ul></div>}
      {!levelTwo ? !levelTwoError && <div className="screener-empty"><i>◎</i><div><b>{running === 'LEVEL_TWO' ? 'Level 2 is planning the scalps' : 'No scalping plans yet'}</b><p>{running === 'LEVEL_TWO'
        ? 'It is reading the previous day’s candles for each stock.' : 'Level 2 starts by itself when Level 1 finishes.'}</p></div></div>
        : <div className="scalp-list">{plans.map((plan) => <article key={plan.symbol} className={plan.decision === 'NO_TRADE' ? 'no-trade' : ''}>
          <header><span>#{plan.levelOneRank}</span><h4>{plan.symbol}</h4><Direction value={plan.decision} /><small>{plan.conviction.toLowerCase()} conviction</small></header>
          {plan.decision !== 'NO_TRADE' && <dl className="scalp-prices"><div><dt>Entry</dt><dd>{rupees(plan.entry)}</dd></div><div><dt>Stop</dt><dd>{rupees(plan.stopLoss)}</dd></div><div><dt>Target</dt><dd>{rupees(plan.target)}</dd></div><div><dt>Reward : risk</dt><dd>{plan.riskReward?.toFixed(2)}</dd></div></dl>}
          <dl><dt>Trigger</dt><dd>{plan.trigger}</dd><dt>Why</dt><dd>{plan.rationale}</dd><dt>Risk</dt><dd>{plan.risk}</dd></dl>
          <small>Based on {plan.previousSessionCandles} candles from {plan.previousSession}</small>
        </article>)}</div>}
    </section>

    <div className="freshness-rule">ⓘ These plans are AI research, not trading instructions. Scores and conviction are not probabilities of profit. Check the live price before you act, and close any scalp by 9:45 AM.</div>
  </section>;
}
