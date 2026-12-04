import { ChangeEvent, Dispatch, DragEvent, SetStateAction, useEffect, useMemo, useRef, useState } from 'react';
import { AuthSession } from './auth';
import { beginFyersConnection, FyersConnectionStatus, loadFyersConnection } from './fyers';
import { analyzeIntradayOpportunity, LiveMarketScreenDataCopy, LiveMarketScreenSearchResponse, saveIntradayList, searchIntradayOpportunity } from './marketScreens';
import { AutomationCandidate } from './automation';
import { analyzePreOpenCsv } from './preopen';
import { StockRecommendationDialog } from './StockRecommendationDialog';
import { AnalysisHorizon, FreshStockViews, horizonLabels, StockAnalysisView, suggestedAnalysisHorizon } from './stockAnalysisViews';
import './stock-search.css';
import './stock-search-workflow.css';

type Stock = { symbol:string; price:string; change:string; volume:string; open:string; high:string; low:string; marketCap:string; category:string; addedAt:string; reasoning:string; rsi:string; rvol:string; support:string; score:number; intradayEligible?:boolean; analysis?:StockAnalysisView };
const horizonOptions = Object.keys(horizonLabels) as AnalysisHorizon[];
const tabs = ['File','Top Gainers','Top Losers','52-Week High','52-Week Low','Intraday Surge'];
const screeners = ['Pre Open','Top Gainers','Top Losers','Most Active by Volume','Most Active by Value','52-Week High','52-Week Low','Near 52-Week High','Near 52-Week Low','Intraday Surge','Intraday Fall','Gap Up','Gap Down','Upper Circuit','Lower Circuit','Volume Gainers','Fresh Breakouts','Near Breakouts','Technical Crossovers'];
const setupForScreener: Record<string,string> = {'Pre Open':'PRE_OPEN','Top Gainers':'INTRADAY_SURGES','Top Losers':'INTRADAY_FALLS','Most Active by Volume':'MOST_TRADED','Most Active by Value':'MOST_TRADED','52-Week High':'WEEK_52_HIGH','52-Week Low':'WEEK_52_LOW','Near 52-Week High':'WEEK_52_HIGH','Near 52-Week Low':'WEEK_52_LOW','Intraday Surge':'INTRADAY_SURGES','Intraday Fall':'INTRADAY_FALLS','Gap Up':'GAP_UP','Gap Down':'GAP_DOWN','Upper Circuit':'INTRADAY_SURGES','Lower Circuit':'INTRADAY_FALLS','Volume Gainers':'UNUSUAL_VOLUME','Fresh Breakouts':'BREAKOUTS','Near Breakouts':'BREAKOUTS','Technical Crossovers':'BREAKOUTS'};
const timeframeForDuration: Record<string,string> = {'1 Day':'t0','1 Week':'c1_week','1 Month':'c1_month','3 Months':'c3_month','6 Months':'c6_month','YTD':'ytd'};

function brokerStock(observation: LiveMarketScreenDataCopy['observations'][number], category: string): Stock {
  const number = (value:number) => Number(value).toLocaleString('en-IN',{minimumFractionDigits:2,maximumFractionDigits:2});
  return { symbol:observation.symbol, price:number(observation.lastPrice), change:`${Number(observation.percentChange)>=0?'+':''}${Number(observation.percentChange).toFixed(2)}%`,
    volume:Number(observation.volume).toLocaleString('en-IN'), open:number(observation.open), high:number(observation.high), low:number(observation.low), marketCap:'—', category,
    addedAt:new Intl.DateTimeFormat('en-IN',{timeZone:'Asia/Kolkata',hour:'2-digit',minute:'2-digit'}).format(new Date()), reasoning:'Awaiting AI analysis.', rsi:'—', rvol:'—', support:'—', score:0 };
}

function Radios({ name, value, onChange }:{name:string;value:string;onChange:(v:string)=>void}) {
  return <div className="ss-radios">{['All','Top 5','Top 10','Custom'].map(v=><label key={v}><input type="radio" name={name} checked={value===v} onChange={()=>onChange(v)}/><i/>{v}</label>)}{value==='Custom'&&<input className="ss-custom" placeholder="e.g. INFY,ICICIBANK"/>}</div>;
}

export function StockSearchPage({ session, onAutomate }:{ session: AuthSession; onAutomate?: (candidates: AutomationCandidate[]) => void }){
  const today=new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Kolkata',year:'numeric',month:'2-digit',day:'2-digit'}).format(new Date());
  const [input,setInput]=useState<'File'|'Real-Time'|'Custom'>('Real-Time'); const [date,setDate]=useState(today);
  const [screener,setScreener]=useState('Top Gainers'); const [universe,setUniverse]=useState('NIFTY 500'); const [duration,setDuration]=useState('1 Day');
  const [customSymbols,setCustomSymbols]=useState('');
  const [resultStocks,setResultStocks]=useState<Stock[]>([]); const [aiStocks,setAiStocks]=useState<Stock[]>([]); const [fyers,setFyers]=useState<FyersConnectionStatus>(); const [liveResult,setLiveResult]=useState<LiveMarketScreenSearchResponse>();
  const [fileName,setFileName]=useState(''); const [selectedFile,setSelectedFile]=useState<File>(); const [tab,setTab]=useState('File'); const [qualifiedMode,setQualifiedMode]=useState('All'); const [aiMode,setAiMode]=useState('Top 5');
  const [qualified,setQualified]=useState(new Set<string>()); const [ai,setAi]=useState(new Set<string>());
  const [intraday,setIntraday]=useState(new Set<string>()); const [analysisSearchId,setAnalysisSearchId]=useState(''); const [screening,setScreening]=useState('All'); const [notice,setNotice]=useState(''); const [aiError,setAiError]=useState(''); const [busy,setBusy]=useState('');
  const [suggestedHorizon,setSuggestedHorizon]=useState<AnalysisHorizon>('INTRADAY');
  const [chosenHorizon,setChosenHorizon]=useState<AnalysisHorizon>();
  const [resultHorizon,setResultHorizon]=useState<AnalysisHorizon>('INTRADAY');
  const [reviewedStock,setReviewedStock]=useState<Stock>();
  const [freshViews,setFreshViews]=useState<Record<string,FreshStockViews>>({});
  const [loadIntradayDetails,setLoadIntradayDetails]=useState(false);
  const horizon=chosenHorizon??suggestedHorizon;
  const eligibleAiStocks=aiStocks.filter(stock=>stock.intradayEligible);
  const fileInput=useRef<HTMLInputElement>(null); const aiSection=useRef<HTMLElement>(null); const qualifiedStocks=resultStocks.slice(0,20); const intradayStocks=useMemo(()=>[...aiStocks,...resultStocks.filter(s=>!aiStocks.some(value=>value.symbol===s.symbol))].filter(s=>intraday.has(s.symbol)),[intraday,resultStocks,aiStocks]);
  useEffect(()=>{void loadFyersConnection(session.accessToken).then(setFyers).catch(failure=>setNotice(failure instanceof Error?failure.message:'FYERS status is unavailable.'));if(new URLSearchParams(window.location.search).get('provider')==='fyers'){window.history.replaceState({},'',window.location.pathname);void loadFyersConnection(session.accessToken).then(status=>{setFyers(status);setNotice(status.connected?'FYERS connected. Live Stock Search is ready.':'FYERS authorization did not complete.');});}},[session.accessToken]);
  useEffect(()=>{
    let current=true;
    const refresh=()=>void suggestedAnalysisHorizon(session.accessToken).then(value=>{if(current)setSuggestedHorizon(value);}).catch(()=>undefined);
    refresh();
    const timer=window.setInterval(refresh,60_000);
    return ()=>{current=false;window.clearInterval(timer);};
  },[session.accessToken]);
  const toggle=(setter:Dispatch<SetStateAction<Set<string>>>,symbol:string)=>setter(current=>{const next=new Set(current);next.has(symbol)?next.delete(symbol):next.add(symbol);return next});
  const chooseFile=(file?:File)=>{if(!file)return;if(!/\.csv$/i.test(file.name))return setNotice('Choose a .csv market-data file.');if(file.size>10*1024*1024)return setNotice('The selected file is too large.');setFileName(file.name);setSelectedFile(file);setNotice(`${file.name} is ready. Click Get Qualified Stocks to process it.`)};
  const drop=(e:DragEvent<HTMLDivElement>)=>{e.preventDefault();chooseFile(e.dataTransfer.files[0])}; const fileChanged=(e:ChangeEvent<HTMLInputElement>)=>chooseFile(e.target.files?.[0]);
  const connectFyers=async()=>{setBusy('connect');setNotice('');try{window.location.href=(await beginFyersConnection(session.accessToken)).authorizationUrl;}catch(failure){setBusy('');setNotice(failure instanceof Error?failure.message:'FYERS connection could not start.')}};
  const requestInput=()=>({accessToken:session.accessToken,brokerAccountId:fyers?.accountId??'',tradingDate:date,maximumCandidates:20,setup:input==='Custom'?'CUSTOM':setupForScreener[screener],universe:universe.replaceAll(' ','_').toUpperCase(),timeframe:timeframeForDuration[duration]});
  const runFileUpload=async()=>{if(!selectedFile)return setNotice('Choose a CSV file first.');if(screener!=='Pre Open')return setNotice('File upload is for the Pre Open screener. Use Real-Time input for other screeners.');if(!selectedFile.name.toLowerCase().endsWith('.csv'))return setNotice('Pre-open upload needs a .csv file.');if(!fyers?.accountId)return setNotice('Connect FYERS before uploading pre-open data.');setBusy('upload');setNotice('');try{const saved=await analyzePreOpenCsv({accessToken:session.accessToken,brokerAccountId:fyers.accountId??'',tradingDate:date,file:selectedFile});setNotice(`${saved.savedRows} pre-open rows saved from ${saved.parsedRows} read, ${saved.rejectedRows.length} rejected. Saved run ${saved.searchId}.`);}catch(failure){setNotice(failure instanceof Error?failure.message:'Pre-open upload failed.');}finally{setBusy('')}};
  const run=async()=>{if(input==='File'){await runFileUpload();return;}if(screener==='Pre Open')return setNotice('Pre Open uses a CSV upload. Choose File as the input type.');if(!fyers?.connected||!fyers.accountId){setNotice('Connect FYERS before requesting live qualified stocks.');return;}if(input==='Custom'&&!customSymbols.trim()){setNotice('Enter at least one NSE stock symbol.');return;}setBusy('search');setNotice('');setAiError('');try{const result=await searchIntradayOpportunity({...requestInput(),selectedSymbol:input==='Custom'?customSymbols:''});const live=result.dataCopy.observations.map(observation=>brokerStock(observation,screener));setLiveResult(result);setResultStocks(live);setQualified(new Set(live.map(stock=>stock.symbol)));setAiStocks([]);setAi(new Set());setAnalysisSearchId('');setTab(screener);setNotice(`${live.length} stocks returned directly from FYERS · no AI analysis was run.`);}catch(failure){setResultStocks([]);setQualified(new Set());setAiStocks([]);setAi(new Set());setNotice(failure instanceof Error?failure.message:'Live FYERS stock search failed.');}finally{setBusy('')}};
  const analyze=async()=>{
    const selected=qualifiedStocks.filter(stock=>qualified.has(stock.symbol));
    if(!selected.length)return setNotice('Select at least one qualified stock for analysis.');
    setFreshViews({});setLoadIntradayDetails(false);
    const scrollToAnalysis=()=>window.requestAnimationFrame(()=>aiSection.current?.scrollIntoView({behavior:'smooth',block:'start'}));
    setNotice('');setAiError('');setAi(new Set());setResultHorizon(horizon);
    if(horizon!=='INTRADAY'){
      if(!liveResult?.searchId)return setNotice('Run a broker search before requesting a positional view.');
      setAnalysisSearchId(liveResult.searchId);
      setAiStocks(selected.map(stock=>({...stock,reasoning:'Open the stock’s recommendation to generate a fresh positional view.'})));
      scrollToAnalysis();
      return;
    }
    if(!fyers?.connected||!fyers.accountId)return setNotice('Reconnect FYERS before starting intraday analysis.');
    setBusy('ai');setAiStocks([]);setAnalysisSearchId('');
    try{
      const result=await analyzeIntradayOpportunity({...requestInput(),maximumCandidates:selected.length,
        selectedSymbol:selected.map(stock=>stock.symbol).join(',')});
      const observationBySymbol=new Map(result.dataCopy.observations.map(value=>[value.symbol,value]));
      const assessmentBySymbol=new Map(result.deterministic.analyses.map(value=>[value.observation.symbol,value.assessment]));
      const rankingBySymbol=new Map(result.deterministic.ranking.candidates.map(value=>[value.symbol,value]));
      const analyzed=result.ollama.candidates.flatMap<Stock>(candidate=>{
        const observation=observationBySymbol.get(candidate.symbol);
        if(!observation)return[];
        const assessment=assessmentBySymbol.get(candidate.symbol);
        const action=candidate.stance==='LONG_WATCH'?'BUY':candidate.stance==='SHORT_WATCH'?'SELL'
          :candidate.stance==='INSUFFICIENT_EVIDENCE'?'INSUFFICIENT_DATA':candidate.stance;
        const intradayEligible=result.ollama.invoked&&(action==='BUY'||action==='SELL');
        return [{...brokerStock(observation,screener),reasoning:candidate.thesis,
          rsi:assessment?.rsi14?.toFixed(1)??'—',rvol:action.replaceAll('_',' '),
          support:assessment?.indicativeStop?`Screener stop ${Number(assessment.indicativeStop).toLocaleString('en-IN')}`:'—',
          score:Math.round(rankingBySymbol.get(candidate.symbol)?.score??0),intradayEligible,
          analysis:{horizon:'INTRADAY',status:result.ollama.invoked?'PARTIAL':'EVIDENCE_ONLY',action,
            summary:candidate.thesis,confirmation:candidate.confirmation,risk:candidate.risk,
            model:result.ollama.invoked?result.ollama.model:null,generatedAt:result.ollama.generatedAt,
            evidence:assessment?.reasons??[],warnings:result.ollama.cautions,screenerAction:assessment?.action}}];
      }).sort((left,right)=>right.score-left.score);
      if(!analyzed.length)throw new Error('No stock analysis was available for the selected stocks.');
      setAiStocks(analyzed);setAi(new Set(analyzed.filter(stock=>stock.intradayEligible).map(stock=>stock.symbol)));
      setAnalysisSearchId(result.searchId);
      setLoadIntradayDetails(true);
      setNotice(result.ollama.invoked?`${analyzed.length} stock analyses available.`:result.ollama.overview);
    }catch(failure){
      const message=failure instanceof Error?failure.message:'Fresh AI analysis is unavailable.';
      setAiError(message);setAnalysisSearchId(liveResult?.searchId??'');
      setAiStocks(selected.map(stock=>({...stock,reasoning:'Showing the last broker search. Fresh AI analysis is unavailable.',
        analysis:{horizon:'INTRADAY',status:'EVIDENCE_ONLY',action:'UNAVAILABLE',
          summary:'Fresh AI analysis is unavailable. The broker observation remains available below.',
          confirmation:'',risk:'No actionable recommendation has been validated.',
          generatedAt:liveResult?.dataCopy.fetchedAt??new Date().toISOString(),
          evidence:[`Broker observation · Price ₹${stock.price} · Change ${stock.change} · Volume ${stock.volume}`],
          warnings:[],diagnostics:{aiResponse:'UNKNOWN',elapsedMillis:{},
            failure:{stage:'APPLICATION',code:'LIVE_REQUEST_FAILED',detail:message}}}})));
    }finally{setBusy('');scrollToAnalysis();}
  };
  const add=async()=>{if(!ai.size)return setNotice('Select at least one AI-qualified stock.');if(!analysisSearchId)return setNotice('Run AI analysis again before adding stocks to the intraday list.');const symbols=[...ai];setBusy('intraday');setNotice('');try{await saveIntradayList({accessToken:session.accessToken,searchId:analysisSearchId,symbols});setIntraday(v=>new Set([...v,...symbols]));setNotice(`${symbols.length} AI-qualified stocks saved to today’s intraday list.`);}catch(failure){setNotice(failure instanceof Error?failure.message:'The intraday list could not be saved.');}finally{setBusy('')}};
  const automate=()=>{const limit=screening==='Top 5'?5:screening==='Top 10'?10:undefined;const chosen=intradayStocks.slice(0,limit).map<AutomationCandidate>((s,i)=>{const lastPrice=Number(s.price.replaceAll(',',''));const percentChange=Number.parseFloat(s.change);return{symbol:s.symbol,category:s.category,rank:i+1,lastPrice:Number.isFinite(lastPrice)?lastPrice:undefined,percentChange:Number.isFinite(percentChange)?percentChange:undefined,reasoning:s.reasoning,score:s.score||undefined}});if(!onAutomate)return setNotice(`Automation prepared for ${screening.toLowerCase()} stocks in the intraday list.`);onAutomate(chosen)};
  const all=(setter:Dispatch<SetStateAction<Set<string>>>, current:Set<string>, available:Stock[])=>setter(available.length>0&&current.size===available.length?new Set():new Set(available.map(s=>s.symbol)));
  return <section className="stock-search-page">
    <div className="ss-title"><div><span>MARKET DISCOVERY</span><h1>Stock Search &amp; Screener</h1><p>Find, analyze and shortlist high-potential stocks for intraday trading using screeners and AI.</p></div><em><i className={fyers?.connected?'live':'offline'}/>{fyers?.connected?`FYERS ${fyers.accountId??'connected'}`:'FYERS disconnected'}</em></div>
    <div className={`ss-live-bar ${fyers?.connected?'connected':''}`}><span>F</span><div><b>FYERS live market data</b><small>{fyers?.connected?`Connected as ${fyers.accountId}`:fyers?.configured===false?'FYERS environment configuration is incomplete.':'OAuth is configured, but a fresh daily FYERS connection is required.'}</small></div><button type="button" onClick={()=>void connectFyers()} disabled={busy==='connect'||fyers?.configured===false}>{busy==='connect'?'Opening FYERS…':fyers?.connected?'Reconnect FYERS':'Connect FYERS'}</button>{liveResult&&<strong>{liveResult.dataCopy.freshness} · {new Date(liveResult.dataCopy.fetchedAt).toLocaleTimeString('en-IN',{timeZone:'Asia/Kolkata'})}</strong>}</div>
    <div className="ss-layout"><main className="ss-main">
      <section className="ss-card"><header><span>⌕</span><h2>Search Qualified Stocks</h2></header><div className="ss-controls">
        <label>Date <b>*</b><input type="date" value={date} onChange={e=>setDate(e.target.value)}/></label>
        <fieldset><legend>Input Type <b>*</b></legend><div className="ss-segmented">{(['File','Real-Time','Custom'] as const).map(v=><button type="button" className={input===v?'active':''} onClick={()=>setInput(v)} key={v}><i/>{v}</button>)}</div></fieldset>
        <label>Screener <b>*</b><select value={screener} onChange={e=>setScreener(e.target.value)}>{screeners.map(v=><option key={v}>{v}</option>)}</select></label>
        <label>Universe <b>*</b><select value={universe} onChange={e=>setUniverse(e.target.value)}>{['NIFTY 500','NIFTY 200','NIFTY 100','NIFTY 50','All NSE Equities'].map(v=><option key={v}>{v}</option>)}</select></label>
        <label>Duration <b>*</b><select value={duration} onChange={e=>setDuration(e.target.value)}>{['1 Day','1 Week','1 Month','3 Months','6 Months','YTD'].map(v=><option key={v}>{v}</option>)}</select></label></div>
        <div className="ss-search-bottom">{input==='File'?<div><b className="ss-upload-label">Upload File (CSV)</b><div className="ss-drop" onDragOver={e=>e.preventDefault()} onDrop={drop} onClick={()=>fileInput.current?.click()}><span>☁</span><p>{fileName||<>Drag &amp; drop file here or <b>Browse</b></>}</p><small>Supported: .csv (Max 10 MB)</small><input hidden ref={fileInput} type="file" accept=".csv" onChange={fileChanged}/></div></div>:input==='Custom'?<label className="ss-custom-symbols"><b>Stock Symbols</b><input value={customSymbols} onChange={e=>setCustomSymbols(e.target.value.toUpperCase())} placeholder="INFY, ICICIBANK, TCS"/><small>Enter multiple NSE symbols separated by commas.</small></label>:<div className="ss-input-info"><b>Real-Time input</b><p>Use the selected FYERS screener, universe and timeframe to find current candidates.</p></div>}
        <div className="ss-selection"><b>ⓘ &nbsp; Current Selection</b><p>Date: {date} <i/> Input: {input} <i/> Screener: {screener} <i/> Universe: {universe} <i/> Duration: {duration}</p></div><button className="ss-primary" onClick={()=>void (fyers?.connected?run():connectFyers())} disabled={!!busy||fyers?.configured===false}>▶ &nbsp; {busy==='upload'?'Uploading pre-open CSV…':busy==='search'?'Loading live FYERS data…':fyers?.connected?`Click Process "${screener}" Stocks`:'Connect FYERS to Continue'}</button></div>
      </section>
      <section className="ss-card ss-table-card"><header><span>▥</span><h2>Qualified Stocks (Screener Result)</h2><em className="ss-source-badge broker">BROKER SEARCH · NO AI</em></header><TabBar active={tab} setActive={setTab} currentCount={qualifiedStocks.length}/><div className="ss-scroll"><table><thead><tr><th><input type="checkbox" checked={qualifiedStocks.length>0&&qualified.size===qualifiedStocks.length} onChange={()=>all(setQualified,qualified,qualifiedStocks)}/></th><th>Symbol</th><th>Price (₹) ↕</th><th>1D Chg (%) ↕</th><th>Volume ↕</th><th>Open (₹) ↕</th><th>High (₹) ↕</th><th>Low (₹) ↕</th><th>M.Cap (₹ Cr) ↕</th><th>MTF Leverage</th></tr></thead><tbody>{qualifiedStocks.map(s=><tr key={s.symbol}><td><input type="checkbox" checked={qualified.has(s.symbol)} onChange={()=>toggle(setQualified,s.symbol)}/></td><td><b>{s.symbol}</b></td><td>{s.price}</td><td className={s.change.startsWith('-')?'negative':'positive'}>{s.change}</td><td>{s.volume}</td><td>{s.open}</td><td>{s.high}</td><td>{s.low}</td><td>{s.marketCap}</td><td>—</td></tr>)}{qualifiedStocks.length===0&&<tr className="ss-empty-row"><td colSpan={10}>Run <b>Get Qualified Stocks</b> to load current broker screener results.</td></tr>}</tbody></table></div><footer><b>Select:</b><Radios name="qualified" value={qualifiedMode} onChange={setQualifiedMode}/><label>Analysis horizon <select value={horizon} onChange={event=>setChosenHorizon(event.target.value as AnalysisHorizon)}>
        {horizonOptions.map(value=><option key={value} value={value}>{horizonLabels[value]}</option>)}</select></label><strong>Selected: {qualified.size}</strong><button className="ss-primary" onClick={()=>void analyze()} disabled={!!busy||qualified.size===0}>✦ &nbsp; {busy==='ai'?'AI analysis in progress…':horizon==='INTRADAY'?'Analyse with AI':'Review positional views'}</button></footer></section>
      <section ref={aiSection} className="ss-card ss-table-card">
        <header><span>✦</span><h2>AI Qualified Stocks (AI Analysis &amp; Ranking)</h2>
          <em className="ss-source-badge ai">{horizonLabels[resultHorizon]}</em></header>
        <TabBar active={tab} setActive={setTab} ai currentCount={aiStocks.length}/>
        {aiError&&aiStocks.length>0&&<p className="ss-view-warning" role="status">Fresh AI analysis unavailable. Broker evidence is shown below.</p>}
        <div className="ss-scroll"><table className="ss-ai-table">
          <thead><tr><th><input type="checkbox" aria-label="Select all eligible intraday stocks"
            checked={eligibleAiStocks.length>0&&ai.size===eligibleAiStocks.length} disabled={!eligibleAiStocks.length}
            onChange={()=>all(setAi,ai,eligibleAiStocks)}/></th>
            <th>Symbol</th><th>Ranking ↑</th><th>AI Reasoning (Summary)</th><th>Data Summary</th><th>Action/Score</th></tr></thead>
          <tbody>{aiStocks.map((stock,index)=><tr key={stock.symbol}>
            <td><input type="checkbox" aria-label={`Select ${stock.symbol} for intraday`} disabled={!stock.intradayEligible}
              checked={ai.has(stock.symbol)} onChange={()=>toggle(setAi,stock.symbol)}/></td>
            <td><b>{stock.symbol}</b></td>
            <td>{resultHorizon==='INTRADAY'&&stock.score>0?<span className="ss-rank">#{index+1}</span>:'—'}</td>
            <td>{stock.reasoning}</td>
            <td><div className="ss-pills"><span>RSI {stock.rsi}</span><span>{stock.rvol}</span><span>{stock.support}</span></div></td>
            <td>{resultHorizon==='INTRADAY'&&stock.score>0&&<span className="ss-score">Screener score {stock.score}/100</span>}
              <button type="button" className="ss-view-button" aria-label={`View AI recommendation for ${stock.symbol}`}
                onClick={()=>setReviewedStock(stock)}>View</button></td>
          </tr>)}
          {aiStocks.length===0&&<tr className="ss-empty-row"><td colSpan={6}>Select broker-qualified stocks above and choose an analysis horizon.</td></tr>}
          </tbody>
        </table></div>
        {resultHorizon==='INTRADAY'&&<footer><b>Select for Intraday List:</b>
          <Radios name="ai" value={aiMode} onChange={setAiMode}/><strong>Selected: {ai.size}</strong>
          <button className="ss-primary" onClick={()=>void add()} disabled={ai.size===0||busy==='intraday'}>
            ＋ &nbsp; {busy==='intraday'?'Saving intraday list…':'Add to Intraday List'}</button>
        </footer>}
      </section>
      {reviewedStock&&<StockRecommendationDialog key={`${analysisSearchId}:${reviewedStock.symbol}`}
        symbol={reviewedStock.symbol} searchId={analysisSearchId} accessToken={session.accessToken}
        initialHorizon={resultHorizon} fallback={reviewedStock.analysis?.horizon==='INTRADAY'?reviewedStock.analysis:undefined}
        currentViews={freshViews[reviewedStock.symbol]??{}} loadIntraday={loadIntradayDetails}
        onClearView={viewHorizon=>{
          const symbol=reviewedStock.symbol;
          setFreshViews(current=>({...current,[symbol]:{...current[symbol],[viewHorizon]:undefined}}));
          if(viewHorizon===resultHorizon)setAiStocks(stocks=>stocks.map(stock=>stock.symbol===symbol
            ? {...stock,reasoning:'Generating a fresh positional view…',rvol:'—',analysis:undefined}:stock));
        }}
        onView={view=>{
          const symbol=reviewedStock.symbol;
          setFreshViews(current=>({...current,[symbol]:{...current[symbol],[view.horizon]:view}}));
          if(view.horizon===resultHorizon&&view.horizon!=='INTRADAY')
            setAiStocks(stocks=>stocks.map(stock=>stock.symbol===symbol
              ? {...stock,reasoning:view.summary,rvol:view.action.replaceAll('_',' '),analysis:view}:stock));
        }}
        onClose={()=>setReviewedStock(undefined)}/>}
      {notice&&<p className="ss-notice" role="status">✓ {notice}</p>}
    </main><aside><section className="ss-card ss-intraday"><header><span>☷</span><h2>Intraday List (Today)</h2><em>{intradayStocks.length} Stocks</em></header><p>All intraday stocks for 21 Nov 2026 with source, rank and addition time.</p><div className="ss-side-table"><div className="ss-side-head"><span>✓</span><b>Symbol</b><b>Rank</b><b>Screener Category</b><b>Added At</b></div>{intradayStocks.map((s,i)=><div className="ss-side-row" key={s.symbol}><input type="checkbox" checked={intraday.has(s.symbol)} onChange={()=>toggle(setIntraday,s.symbol)}/><b>{s.symbol}</b><span className="ss-rank">#{i+1}</span><span>{s.category}</span><span>{s.addedAt}</span></div>)}</div><div className="ss-screening"><h3>Select Stocks for Screening</h3><Radios name="screening" value={screening} onChange={setScreening}/></div><button className="ss-primary ss-automate" onClick={automate}>▷ &nbsp; Automate</button><small className="ss-help">Proceed to create / run automated intraday screening and trading rules.</small></section></aside></div>
  </section>;
}

function TabBar({active,setActive,ai=false,currentCount=0}:{active:string;setActive:(v:string)=>void;ai?:boolean;currentCount?:number}){return <div className="ss-tabs">{tabs.map(v=><button key={v} className={active===v?'active':''} onClick={()=>setActive(v)}>{v}{ai?' (AI)':''} ({active===v?currentCount:0})</button>)}{!ai&&<button>More⌄</button>}</div>}
