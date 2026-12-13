import { ChangeEvent, DragEvent, useEffect, useRef, useState } from 'react';
import { AuthSession } from './auth';
import { FyersConnectionStatus, loadFyersConnection } from './fyers';
import { analyzeIntradayOpportunity, LiveMarketScreenDataCopy, LiveMarketScreenSearchResponse,
  loadIntradayApprovals, saveIntradayList, searchIntradayOpportunity, uploadIntradayApprovals } from './marketScreens';
import { AutomationCandidate } from './automation';
import { stockKey, updateDailyAnalysis } from './dailyStockAnalysis';
import { analyzePreOpenCsv } from './preopen';
import { describeNseBands, uploadNseBandFile } from './preOpenScalp';
import { StockRecommendationDialog } from './StockRecommendationDialog';
import { LevelOneFiaReview, LevelOneFiaReviewCard, loadLevelOneFiaReview } from './LevelOneFiaReviewCard';
import { AnalysisHorizon, FreshStockViews, horizonLabels, StockAnalysisView, suggestedAnalysisHorizon } from './stockAnalysisViews';
import './stock-search.css';
import './stock-search-workflow.css';

type Stock = { symbol:string; price:string; change:string; volume:string; open:string; high:string; low:string; marketCap:string; category:string; addedAt:string; reasoning:string; rsi:string; rvol:string; support:string; score:number };
type AnalyzedStock = Stock & { searchId: string; levelOneRunId: string; analysis: StockAnalysisView };
type SearchRequest = Omit<Parameters<typeof searchIntradayOpportunity>[0], 'accessToken'>;
type BrokerSearch = { result: LiveMarketScreenSearchResponse; request: SearchRequest }
  | { auctionStocks: Stock[]; request: SearchRequest };
type DailyWorkspace = { searches: Record<string, BrokerSearch>; analyzed: AnalyzedStock[]; shortlist: AnalyzedStock[] };
type FileType = 'Pre Open' | 'Intraday stocks' | 'Price Band Change' | 'Security List';
/** The NSE price band files: Security List is sec_list, Price Band Change is eq_band_changes. */
const bandFileKinds: Partial<Record<FileType, 'LIST' | 'CHANGES'>> = { 'Security List': 'LIST', 'Price Band Change': 'CHANGES' };
type DailyApproval = Awaited<ReturnType<typeof loadIntradayApprovals>>;
const marketDate = () => new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Kolkata',year:'numeric',month:'2-digit',day:'2-digit'}).format(new Date());
const marketTime = () => new Intl.DateTimeFormat('en-IN',{timeZone:'Asia/Kolkata',hour:'2-digit',minute:'2-digit'}).format(new Date());

function readWorkspace(key: string): DailyWorkspace {
  try {
    const saved = localStorage.getItem(key);
    if (saved) return JSON.parse(saved) as DailyWorkspace;
  } catch { /* The workspace can still run without browser storage. */ }
  return { searches: {}, analyzed: [], shortlist: [] };
}
const horizonOptions = Object.keys(horizonLabels) as AnalysisHorizon[];
const screeners = ['Pre Open','Top Gainers','Top Losers','Most Active by Volume','Most Active by Value','52-Week High','52-Week Low','Near 52-Week High','Near 52-Week Low','Intraday Surge','Intraday Fall','Gap Up','Gap Down','Upper Circuit','Lower Circuit','Volume Gainers','Fresh Breakouts','Near Breakouts','Technical Crossovers'];
const setupForScreener: Record<string,string> = {'Pre Open':'PRE_OPEN','Top Gainers':'INTRADAY_SURGES','Top Losers':'INTRADAY_FALLS','Most Active by Volume':'MOST_TRADED','Most Active by Value':'MOST_TRADED','52-Week High':'WEEK_52_HIGH','52-Week Low':'WEEK_52_LOW','Near 52-Week High':'WEEK_52_HIGH','Near 52-Week Low':'WEEK_52_LOW','Intraday Surge':'INTRADAY_SURGES','Intraday Fall':'INTRADAY_FALLS','Gap Up':'GAP_UP','Gap Down':'GAP_DOWN','Upper Circuit':'INTRADAY_SURGES','Lower Circuit':'INTRADAY_FALLS','Volume Gainers':'UNUSUAL_VOLUME','Fresh Breakouts':'BREAKOUTS','Near Breakouts':'BREAKOUTS','Technical Crossovers':'BREAKOUTS'};
const timeframeForDuration: Record<string,string> = {'1 Day':'t0','1 Week':'c1_week','1 Month':'c1_month','3 Months':'c3_month','6 Months':'c6_month','YTD':'ytd'};

function brokerStock(observation: LiveMarketScreenDataCopy['observations'][number], category: string): Stock {
  const number = (value:number) => Number(value).toLocaleString('en-IN',{minimumFractionDigits:2,maximumFractionDigits:2});
  return { symbol:observation.symbol, price:number(observation.lastPrice), change:`${Number(observation.percentChange)>=0?'+':''}${Number(observation.percentChange).toFixed(2)}%`,
    volume:Number(observation.volume).toLocaleString('en-IN'), open:number(observation.open), high:number(observation.high), low:number(observation.low), marketCap:'—', category,
    addedAt:new Intl.DateTimeFormat('en-IN',{timeZone:'Asia/Kolkata',hour:'2-digit',minute:'2-digit'}).format(new Date()), reasoning:'Awaiting AI analysis.', rsi:'—', rvol:'—', support:'—', score:0 };
}

type SearchProps = { session: AuthSession; visible: boolean; showListOnly?: boolean; onOpenSettings: () => void; onAutomate: (candidates: AutomationCandidate[]) => void };

export function StockSearchPage(props: SearchProps) {
  const [today, setToday] = useState(marketDate);
  useEffect(() => {
    const refresh = () => setToday(marketDate());
    const timer = window.setInterval(refresh, 15_000);
    window.addEventListener('focus', refresh);
    return () => { window.clearInterval(timer); window.removeEventListener('focus', refresh); };
  }, []);
  const key = `predictiveedge.stock-search.${props.session.user.id}.${today}`;
  return <DailyStockSearch key={key} {...props} today={today} storageKey={key} />;
}

function DailyStockSearch({ session, visible, showListOnly, onOpenSettings, onAutomate, today, storageKey }: SearchProps & { today: string; storageKey: string }) {
  const [input,setInput]=useState<'File'|'Real-Time'|'Custom'>('Real-Time'); const [date,setDate]=useState(today);
  const [fileType, setFileType] = useState<FileType>('Pre Open');
  const [approvals, setApprovals] = useState<Partial<Record<string, DailyApproval>>>({});
  const [approvalsVersion, setApprovalsVersion] = useState(0);
  const [approvalErrors, setApprovalErrors] = useState<Record<string, string>>({});
  const [bandStatus, setBandStatus] = useState('');
  const [bandVersion, setBandVersion] = useState(0);
  /** The date of the band file just uploaded. It is shown in the status but never changes the search Date. */
  const [bandDate, setBandDate] = useState<string>();
  const [screener,setScreener]=useState('Top Gainers'); const [universe,setUniverse]=useState('NIFTY 500'); const [duration,setDuration]=useState('1 Day');
  const [customSymbols,setCustomSymbols]=useState('');
  const [daily, setDaily] = useState(() => readWorkspace(storageKey));
  const [fyers,setFyers]=useState<FyersConnectionStatus>();
  const [fileName,setFileName]=useState(''); const [selectedFile,setSelectedFile]=useState<File>();
  const [resultTab, setResultTab] = useState(() => Object.keys(daily.searches).at(-1) ?? 'Top Gainers');
  const [aiTab, setAiTab] = useState('All screeners');
  const [selectedSymbol, setSelectedSymbol] = useState('');
  const [fiaOpen, setFiaOpen] = useState(false);
  const [fiaSaving, setFiaSaving] = useState(false);
  const [fiaReviews, setFiaReviews] = useState<Record<string, { review?: LevelOneFiaReview; error?: string }>>({});
  const [selectedAi, setSelectedAi] = useState(new Set<string>());
  const [excluded, setExcluded] = useState(new Set<string>());
  const [notice,setNotice]=useState(''); const [aiError,setAiError]=useState(''); const [busy,setBusy]=useState('');
  const [suggestedHorizon,setSuggestedHorizon]=useState<AnalysisHorizon>('INTRADAY');
  const [chosenHorizon,setChosenHorizon]=useState<AnalysisHorizon>();
  const [review, setReview] = useState<{ stock: Stock; searchId: string; horizon: AnalysisHorizon; analysis?: StockAnalysisView }>();
  const [freshViews,setFreshViews]=useState<FreshStockViews>({});
  const horizon=chosenHorizon??suggestedHorizon;
  const source = daily.searches[resultTab];
  const liveResult = source && 'result' in source ? source.result : undefined;
  const sourceDate = source?.request.tradingDate;
  const sourceApprovals = sourceDate ? approvals[sourceDate] : undefined;
  const approvedSymbols = new Set(sourceApprovals?.symbols);
  const qualifiedStocks = (source && 'auctionStocks' in source ? source.auctionStocks
    : liveResult?.dataCopy.observations.map(observation => brokerStock(observation, resultTab)) ?? [])
    .filter(stock => sourceApprovals === null || approvedSymbols.has(stock.symbol)).slice(0, 20);
  useEffect(() => {
    if (showListOnly) return;
    const controller = new AbortController();
    for (const tradingDate of new Set([date, sourceDate])) {
      if (!tradingDate) continue;
      void loadIntradayApprovals(session.accessToken, tradingDate, controller.signal)
        .then(loaded => {
          if (controller.signal.aborted) return;
          setApprovals(current => {
            const saved = current[tradingDate];
            return saved && (!loaded || saved.tradingDate > loaded.tradingDate
              || (saved.tradingDate === loaded.tradingDate && Date.parse(saved.uploadedAt) >= Date.parse(loaded.uploadedAt)))
              ? current : { ...current, [tradingDate]: loaded };
          });
          setApprovalErrors(current => ({ ...current, [tradingDate]: '' }));
        })
        .catch(failure => {
          if (controller.signal.aborted) return;
          setApprovalErrors(current => ({ ...current, [tradingDate]: failure instanceof Error
            ? failure.message : 'Could not verify the FYERS intraday approvals.' }));
        });
    }
    return () => controller.abort();
  }, [date, sourceDate, source, session.accessToken, showListOnly, approvalsVersion]);
  const bandKind = input === 'File' ? bandFileKinds[fileType] : undefined;
  const showBands = bandKind !== undefined;
  useEffect(() => {
    const statusDate = bandDate ?? date;
    if (!bandKind || !statusDate) return;
    let current = true;
    setBandStatus(`Checking the saved ${bandKind === 'LIST' ? 'Security List' : 'Price Band Change report'}…`);
    void describeNseBands(session.accessToken, statusDate, bandKind).then(text => { if (current) setBandStatus(text); })
      .catch(failure => { if (current) setBandStatus(failure instanceof Error ? failure.message : 'The NSE price bands could not be checked.'); });
    return () => { current = false; };
  }, [bandKind, date, bandDate, session.accessToken, bandVersion]);
  const selectedStock = qualifiedStocks.find(stock => stock.symbol === selectedSymbol);
  /** Any selected stock of any search date and horizon. The review is saved for the search's date, as Level 1 reads it. */
  const fiaSelection = selectedStock && source
    ? { symbol: selectedStock.symbol, category: selectedStock.category, date: source.request.tradingDate } : undefined;
  const fiaSymbol = fiaSelection?.symbol;
  const fiaCategory = fiaSelection?.category;
  const fiaDate = fiaSelection?.date;
  const fiaKey = fiaSelection ? JSON.stringify([fiaDate, fiaCategory, fiaSymbol]) : '';
  const fiaLookup = fiaReviews[fiaKey];
  const fiaReady = !!fiaLookup?.review?.fiaResponse.trim();
  useEffect(() => {
    if (!fiaSymbol || !fiaCategory || !fiaDate) return;
    const controller = new AbortController();
    void loadLevelOneFiaReview(session.accessToken, { symbol: fiaSymbol, category: fiaCategory, date: fiaDate }, controller.signal)
      .then(review => {
        if (!controller.signal.aborted) setFiaReviews(current => current[fiaKey]?.review
          ? current : { ...current, [fiaKey]: { review } });
      })
      .catch(failure => {
        if (!controller.signal.aborted) {
          const error = failure instanceof Error ? failure.message : 'Could not check the saved FIA review.';
          setFiaReviews(current => current[fiaKey]?.review ? current : { ...current, [fiaKey]: { error } });
        }
      });
    return () => controller.abort();
  }, [fiaKey, fiaSymbol, fiaCategory, fiaDate, session.accessToken]);
  const categoryRanks = new Map<string, number>();
  const aiStocks = daily.analyzed.filter(stock => aiTab === 'All screeners' || stock.category === aiTab)
    .sort((left, right) => left.category.localeCompare(right.category) || right.score - left.score)
    .map(stock => {
      const rank = (categoryRanks.get(stock.category) ?? 0) + 1;
      categoryRanks.set(stock.category, rank);
      return { stock, rank };
    });
  const shortlisted = new Set(daily.shortlist.map(stockKey));
  const availableAi = aiStocks.map(({ stock }) => stock).filter(stock => !shortlisted.has(stockKey(stock)));
  const selectedStocks = daily.analyzed.filter(stock => selectedAi.has(stockKey(stock)));
  const selectedInView = availableAi.filter(stock => selectedAi.has(stockKey(stock))).length;
  const intradayStocks = daily.shortlist;
  const fileInput=useRef<HTMLInputElement>(null); const aiSection=useRef<HTMLElement>(null);
  useEffect(() => {
    try { localStorage.setItem(storageKey, JSON.stringify(daily)); }
    catch { setNotice('Browser storage is unavailable. Keep this tab open to retain today’s list.'); }
  }, [daily, storageKey]);
  // The page stays mounted while hidden, so re-read the status that Settings may have changed.
  useEffect(()=>{if(!visible)return;void loadFyersConnection(session.accessToken).then(setFyers).catch(failure=>setNotice(failure instanceof Error?failure.message:'FYERS status is unavailable.'));if(new URLSearchParams(window.location.search).get('provider')==='fyers'){window.history.replaceState({},'',window.location.pathname);void loadFyersConnection(session.accessToken).then(status=>{setFyers(status);setNotice(status.connected?'FYERS connected. Live Stock Search is ready.':'FYERS authorization did not complete.');});}},[session.accessToken,visible]);
  useEffect(()=>{
    let current=true;
    const refresh=()=>void suggestedAnalysisHorizon(session.accessToken).then(value=>{if(current)setSuggestedHorizon(value);}).catch(()=>undefined);
    refresh();
    const timer=window.setInterval(refresh,60_000);
    return ()=>{current=false;window.clearInterval(timer);};
  },[session.accessToken]);
  const toggle = (current: Set<string>, key: string) => {
    const next = new Set(current);
    if (next.has(key)) next.delete(key);
    else next.add(key);
    return next;
  };
  const chooseFile=(file?:File)=>{if(!file)return;if(!/\.csv$/i.test(file.name))return setNotice('Choose a .csv market-data file.');if(file.size>10*1024*1024)return setNotice('The selected file is too large.');setFileName(file.name);setSelectedFile(file);setNotice(`${file.name} is ready. Click Get Qualified Stocks to process it.`)};
  const drop=(e:DragEvent<HTMLDivElement>)=>{e.preventDefault();chooseFile(e.dataTransfer.files[0])}; const fileChanged=(e:ChangeEvent<HTMLInputElement>)=>chooseFile(e.target.files?.[0]);
  const requestInput=()=>({accessToken:session.accessToken,brokerAccountId:fyers?.accountId??'',tradingDate:date,maximumCandidates:20,setup:input==='Custom'?'CUSTOM':setupForScreener[screener],universe:universe.replaceAll(' ','_').toUpperCase(),timeframe:timeframeForDuration[duration]});
  const runFileUpload = async () => {
    if (!selectedFile) return setNotice('Choose a CSV file first.');
    if (!date) return setNotice('Choose the trading date for this file.');
    const kind = bandFileKinds[fileType];
    if (kind) {
      setBusy('bands'); setNotice('');
      try {
        const saved = await uploadNseBandFile(session.accessToken, selectedFile, date, kind);
        setBandDate(saved.effectiveDate); setBandVersion(version => version + 1);
        setSelectedFile(undefined); setFileName('');
        if (fileInput.current) fileInput.current.value = '';
        setNotice(saved.message);
      } catch (failure) {
        setNotice(failure instanceof Error ? failure.message : 'NSE price band upload failed.');
      } finally { setBusy(''); }
      return;
    }
    if (fileType === 'Intraday stocks') {
      setBusy('approvals'); setNotice('');
      try {
        const saved = await uploadIntradayApprovals(session.accessToken, date, selectedFile);
        setApprovals(current => ({ ...current, [saved.tradingDate]: saved }));
        setApprovalsVersion(version => version + 1);
        setApprovalErrors(current => ({ ...current, [saved.tradingDate]: '' }));
        setSelectedSymbol('');
        setNotice('Saved ' + saved.symbols.length + ' FYERS-approved intraday stocks for ' + saved.tradingDate + '.');
      } catch (failure) {
        setNotice(failure instanceof Error ? failure.message : 'FYERS intraday list upload failed.');
      } finally { setBusy(''); }
      return;
    }
    if (!fyers?.accountId) return setNotice('Connect FYERS in Settings before uploading pre-open data.');
    const { accessToken, ...request } = requestInput();
    setBusy('upload'); setNotice('');
    try {
      const saved = await analyzePreOpenCsv({ accessToken, brokerAccountId: request.brokerAccountId,
        tradingDate: request.tradingDate, file: selectedFile, includeAllCandidates: true });
      const auctionStocks = [...new Map((saved.candidates ?? []).map(row => [row.symbol, row])).values()].map<Stock>(row => ({
        symbol: row.symbol, category: 'Pre Open', price: Number(row.auctionPrice).toLocaleString('en-IN'),
        change: `${((row.auctionPrice / row.previousClose - 1) * 100).toFixed(2)}%`,
        volume: Number(row.auctionVolume).toLocaleString('en-IN'), open: '—', high: '—', low: '—',
        marketCap: '—', addedAt: marketTime(), reasoning: '', rsi: '—', rvol: '—', support: '—', score: 0,
      }));
      setDaily(current => ({ ...current, searches: { ...current.searches,
        'Pre Open': { request: { ...request, setup: 'PRE_OPEN' }, auctionStocks } } }));
      setResultTab('Pre Open'); setSelectedSymbol('');
      setNotice(`${saved.savedRows} pre-open rows saved, ${saved.rejectedRows.length} rejected.`);
    } catch (failure) {
      setNotice(failure instanceof Error ? failure.message : 'Pre-open upload failed.');
    } finally { setBusy(''); }
  };
  const run = async () => {
    if (input === 'File') return runFileUpload();
    if (screener === 'Pre Open') return setNotice('Pre Open uses a CSV upload. Choose File as the input type.');
    if (!fyers?.connected || !fyers.accountId) return setNotice('Connect FYERS in Settings before requesting live qualified stocks.');
    if (input === 'Custom' && !customSymbols.trim()) return setNotice('Enter at least one NSE stock symbol.');
    const category = input === 'Custom' ? 'Custom' : screener;
    const { accessToken, ...request } = requestInput();
    setBusy('search'); setNotice('');
    try {
      const result = await searchIntradayOpportunity({ ...request, accessToken, selectedSymbol: input === 'Custom' ? customSymbols : '' });
      setDaily(current => ({ ...current, searches: { ...current.searches, [category]: { request, result } } }));
      setResultTab(category);
      setSelectedSymbol('');
      setNotice(result.dataCopy.observations.length
        ? `${result.dataCopy.observations.length} FYERS-approved intraday stocks in ${category}.`
        : `No FYERS-approved intraday stocks matched ${category}.`);
    } catch (failure) {
      setNotice(failure instanceof Error ? failure.message : 'Live FYERS stock search failed.');
    } finally { setBusy(''); }
  };
  const openReview = (stock: Stock, searchId: string, viewHorizon: AnalysisHorizon, analysis?: StockAnalysisView) => {
    setFreshViews({});
    setReview({ stock, searchId, horizon: viewHorizon, analysis });
  };
  const analyze = async () => {
    const stock = qualifiedStocks.find(candidate => candidate.symbol === selectedSymbol);
    if (!stock || !source) return setNotice('Select one screener stock for Level 1 analysis.');
    if (horizon !== 'INTRADAY') {
      if (!liveResult?.searchId) return setNotice('Choose the Intraday horizon for a Pre Open candidate.');
      return openReview(stock, liveResult.searchId, horizon);
    }
    if (source.request.tradingDate !== today) return setNotice('Run a search for today to build the intraday list.');
    if (!fiaReady || fiaSaving) return setNotice('Save the FIA review for this stock before running Level 1.');
    if (!fyers?.connected || !fyers.accountId) return setNotice('Reconnect FYERS in Settings before starting intraday analysis.');
    setBusy('ai'); setNotice(''); setAiError('');
    try {
      const result = await analyzeIntradayOpportunity({ ...source.request, accessToken: session.accessToken,
        brokerAccountId: fyers.accountId, maximumCandidates: 1, selectedSymbol: stock.symbol, screenerCategory: stock.category });
      if (!result.historyRunId) throw new Error('The server did not return the saved Level 1 run.');
      const observationBySymbol=new Map(result.dataCopy.observations.map(value=>[value.symbol,value]));
      const assessmentBySymbol=new Map(result.deterministic.analyses.map(value=>[value.observation.symbol,value.assessment]));
      const rankingBySymbol=new Map(result.deterministic.ranking.candidates.map(value=>[value.symbol,value]));
      const candidate = result.ollama.candidates.find(value => value.symbol === stock.symbol);
      const observation = observationBySymbol.get(stock.symbol);
      if (!candidate || !observation) throw new Error(result.ollama.overview || 'No Level 1 analysis was returned for the selected stock.');
      const assessment = assessmentBySymbol.get(stock.symbol);
      const action = candidate.stance === 'LONG_WATCH' ? 'BUY' : candidate.stance === 'SHORT_WATCH' ? 'SELL'
        : candidate.stance === 'INSUFFICIENT_EVIDENCE' ? 'INSUFFICIENT_DATA' : candidate.stance;
      const analyzed: AnalyzedStock = {
        ...brokerStock(observation, stock.category),
        searchId: result.searchId,
        levelOneRunId: result.historyRunId,
        reasoning: candidate.thesis,
        rsi: assessment?.rsi14?.toFixed(1) ?? '—',
        rvol: action.replaceAll('_', ' '),
        support: assessment?.indicativeStop ? `Screener stop ${Number(assessment.indicativeStop).toLocaleString('en-IN')}` : '—',
        score: Math.round(rankingBySymbol.get(stock.symbol)?.score ?? 0),
        analysis: { horizon: 'INTRADAY', status: result.ollama.invoked ? 'PARTIAL' : 'EVIDENCE_ONLY', action, summary: candidate.thesis,
          confirmation: candidate.confirmation, risk: candidate.risk, model: result.ollama.invoked ? result.ollama.model : null,
          generatedAt: result.ollama.generatedAt, evidence: assessment?.reasons ?? [],
          warnings: result.ollama.cautions, screenerAction: assessment?.action },
      };
      setDaily(current => ({ ...current, ...updateDailyAnalysis(current, analyzed) }));
      setAiTab(stock.category);
      setNotice(`Level 1 analysis saved for ${stock.symbol}.`);
    } catch (failure) {
      setAiError(failure instanceof Error ? failure.message : 'Fresh AI analysis is unavailable.');
    } finally {
      setBusy('');
      window.requestAnimationFrame(() => aiSection.current?.scrollIntoView({ behavior: 'smooth', block: 'start' }));
    }
  };
  const add = async () => {
    if (marketDate() !== today || !selectedStocks.length) return;
    setBusy('intraday'); setNotice('');
    const issues: string[] = [];
    let added = 0;
    for (const stock of selectedStocks) {
      try {
        await saveIntradayList({ accessToken: session.accessToken, searchId: stock.searchId, symbols: [stock.symbol] });
        setDaily(current => ({ ...current, shortlist: [...current.shortlist, { ...stock, addedAt: marketTime() }] }));
        setSelectedAi(current => { const next = new Set(current); next.delete(stockKey(stock)); return next; });
        added++;
      } catch (failure) {
        issues.push(`${stock.symbol}: ${failure instanceof Error ? failure.message : 'Could not save'}`);
      }
    }
    setNotice([`${added} stocks added to today’s Intraday List.`, ...issues].join(' '));
    setBusy('');
  };
  const automationStocks = intradayStocks.filter(stock => !excluded.has(stockKey(stock)));
  const automate = () => {
    if (marketDate() !== today || !automationStocks.length) return;
    onAutomate(automationStocks.map((stock, index) => ({
      symbol: stock.symbol, category: stock.category, rank: index + 1, levelOneRunId: stock.levelOneRunId,
      searchId: stock.searchId, levelOne: stock.analysis,
    })));
  };
  const isApprovalUpload = input === 'File' && fileType === 'Intraday stocks';
  const actionLabel = isApprovalUpload ? (busy === 'approvals' ? 'Uploading intraday stocks…' : 'Upload Intraday stocks')
    : showBands ? (busy === 'bands' ? `Uploading ${fileType}…` : `Upload ${fileType}`)
    : busy === 'upload' ? 'Uploading pre-open CSV…' : busy === 'search' ? 'Loading live FYERS data…'
      : fyers?.connected ? (input === 'File' ? 'Upload Pre Open CSV' : `Click Process "${screener}" Stocks`)
        : 'Connect FYERS in Settings';
  const selectedDateApprovals = approvals[date];
  const emptyResults = !sourceDate ? 'Run a screener search to load broker results.'
    : approvalErrors[sourceDate] || (sourceApprovals === undefined ? 'Checking the FYERS intraday list…'
      : !sourceApprovals ? 'No stocks matched this screener.'
        : 'No FYERS-approved intraday stocks matched this screener.');
  return <section className={`stock-search-page${showListOnly ? ' ss-list-only' : ''}`}>
    {!showListOnly && <div className="ss-title"><div><span>MARKET DISCOVERY</span><h1>Stock Search &amp; Screener</h1><p>Find, analyze and shortlist high-potential stocks for intraday trading using screeners and AI.</p></div></div>}
    <div className="ss-layout"><main className="ss-main" hidden={showListOnly}>
      <section className="ss-card"><header><span>⌕</span><h2>Search Qualified Stocks</h2></header><div className="ss-controls">
        <label>Date <b>*</b><input type="date" value={date} onChange={e=>{setDate(e.target.value);setBandDate(undefined);}}/></label>
        <fieldset><legend>Input Type <b>*</b></legend><div className="ss-segmented">{(['File','Real-Time','Custom'] as const).map(v=><button type="button" className={input===v?'active':''} onClick={()=>setInput(v)} key={v}><i/>{v}</button>)}</div></fieldset>
        {input === 'File' ? <label>File type <b>*</b><select value={fileType} disabled={!!busy} onChange={event => {
          setFileType(event.target.value as FileType); setSelectedFile(undefined); setFileName('');
          if (fileInput.current) fileInput.current.value = '';
        }}><option>Pre Open</option><option>Intraday stocks</option><option>Price Band Change</option><option>Security List</option></select></label>
          : <label>Screener <b>*</b><select value={screener} onChange={e=>setScreener(e.target.value)}>{screeners.map(v=><option key={v}>{v}</option>)}</select></label>}
        <label>Universe <b>*</b><select value={universe} onChange={e=>setUniverse(e.target.value)}>{['NIFTY 500','NIFTY 200','NIFTY 100','NIFTY 50','All NSE Equities'].map(v=><option key={v}>{v}</option>)}</select></label>
        <label>Duration <b>*</b><select value={duration} onChange={e=>setDuration(e.target.value)}>{['1 Day','1 Week','1 Month','3 Months','6 Months','YTD'].map(v=><option key={v}>{v}</option>)}</select></label></div>
        <div className="ss-search-bottom">{input==='File'?<div><b className="ss-upload-label">Upload File (CSV)</b><div className="ss-drop" onDragOver={e=>e.preventDefault()} onDrop={drop} onClick={()=>fileInput.current?.click()}><span>☁</span><p>{fileName||<>Drag &amp; drop file here or <b>Browse</b></>}</p><small>Supported: .csv (Max 10 MB)</small><input hidden ref={fileInput} type="file" accept=".csv" onChange={fileChanged}/></div></div>:input==='Custom'?<label className="ss-custom-symbols"><b>Stock Symbols</b><input value={customSymbols} onChange={e=>setCustomSymbols(e.target.value.toUpperCase())} placeholder="INFY, ICICIBANK, TCS"/><small>Enter multiple NSE symbols separated by commas.</small></label>:<div className="ss-input-info"><b>Real-Time input</b><p>Use the selected FYERS screener, universe and timeframe to find current candidates.</p></div>}
        <div className="ss-selection"><b>ⓘ &nbsp; Current Selection</b><p>Date: {date} <i/> Input: {input} <i/>
          {input === 'File' ? 'File type: ' + fileType : 'Screener: ' + screener + ' · Universe: ' + universe + ' · Duration: ' + duration}</p>
          {showBands && <p role="status">{bandStatus}</p>}
          {bandKind === 'LIST' && <p>Upload NSE’s sec_list CSV after the close. It is saved for the next weekday after the date in its name, because it already holds that day’s bands.</p>}
          {bandKind === 'CHANGES' && <p>Upload NSE’s eq_band_changes CSV after the close. It is saved for the date in its name, the day the new bands apply.</p>}
          {date && !showBands && <p role="status">{approvalErrors[date] || (selectedDateApprovals
            ? `${selectedDateApprovals.symbols.length} FYERS-approved intraday stocks from ${selectedDateApprovals.tradingDate}`
            : selectedDateApprovals === null ? 'No FYERS list available for this date. Searches use the selected stock universe.'
              : 'Checking the FYERS intraday list…')}</p>}</div>
        <button className="ss-primary" onClick={() => isApprovalUpload || showBands || fyers?.connected ? void run() : onOpenSettings()}
          disabled={!!busy}>▶ &nbsp; {actionLabel}</button></div>
      </section>
      <section className="ss-card ss-table-card">
        <header><span>▥</span><h2>Qualified Stocks (Screener Result)</h2>
          {resultTab === 'Pre Open' && <em className="ss-source-badge broker">PRE-OPEN AUCTION CSV</em>}</header>
        <div className="ss-tabs" aria-label="Screener results">{Object.keys(daily.searches).map(category =>
          <button key={category} className={resultTab === category ? 'active' : ''} disabled={!!busy}
            onClick={() => { setResultTab(category); setSelectedSymbol(''); }}>{category}</button>)}</div>
        <div className="ss-scroll"><table><thead><tr><th>Select</th><th>Symbol</th><th>{resultTab === 'Pre Open' ? 'Auction Price (₹)' : 'Price (₹)'}</th><th>Change</th>
          <th>Volume</th><th>Open (₹)</th><th>High (₹)</th><th>Low (₹)</th></tr></thead>
          <tbody>{qualifiedStocks.map(stock => <tr key={stock.symbol}><td><input type="radio" name="level-one-stock"
            aria-label={`Analyse ${stock.symbol}`} disabled={!!busy} checked={selectedSymbol === stock.symbol}
            onChange={() => setSelectedSymbol(stock.symbol)} /></td><td><b>{stock.symbol}</b></td>
            <td>{stock.price}</td><td>{stock.change}</td><td>{stock.volume}</td><td>{stock.open}</td><td>{stock.high}</td><td>{stock.low}</td></tr>)}
            {!qualifiedStocks.length && <tr className="ss-empty-row"><td colSpan={8}>{emptyResults}</td></tr>}</tbody>
        </table></div>
        <footer><label>Analysis horizon <select value={horizon} disabled={!!busy}
          onChange={event => setChosenHorizon(event.target.value as AnalysisHorizon)}>
          {horizonOptions.map(value => <option key={value} value={value}>{horizonLabels[value]}</option>)}</select></label>
          <button type="button" className="ss-view-button" disabled={!fiaSelection}
            aria-expanded={fiaOpen && !!fiaSelection} onClick={() => setFiaOpen(true)}>Run Level 1 FIA Analysis</button>
          {fiaSelection && horizon === 'INTRADAY' && !fiaReady && <small role="status">{!fiaLookup ? 'Checking for a saved FIA review…'
            : fiaLookup.error ? 'Could not verify the FIA review. Open FIA Review to save it.' : 'Save FIA before running Level 1.'}</small>}
          <button className="ss-primary" onClick={() => void analyze()}
            disabled={!!busy || fiaSaving || !selectedSymbol || (horizon === 'INTRADAY' && !fiaReady)}>
            {busy === 'ai' ? 'Analysing…' : horizon === 'INTRADAY' ? 'Run Level 1 AI analysis' : 'Review positional view'}</button></footer>
      </section>
      <section ref={aiSection} className="ss-card ss-table-card">
        <header><span>✦</span><h2>AI Qualified Stocks (AI Analysis &amp; Ranking)</h2><em className="ss-source-badge ai">{today}</em></header>
        <div className="ss-tabs" aria-label="AI screener categories">{['All screeners', ...new Set(daily.analyzed.map(stock => stock.category))].map(category =>
          <button key={category} className={aiTab === category ? 'active' : ''} disabled={!!busy}
            onClick={() => setAiTab(category)}>{category} ({daily.analyzed.filter(stock => category === 'All screeners' || stock.category === category).length})</button>)}</div>
        {aiError && <p className="ss-view-warning" role="alert">{aiError}</p>}
        <div className="ss-scroll"><table className="ss-ai-table"><thead><tr><th>
          <input type="checkbox" aria-label="Select all available stocks in this view"
            checked={availableAi.length > 0 && selectedInView === availableAi.length} disabled={!!busy || !availableAi.length}
            onChange={() => setSelectedAi(current => {
              const next = new Set(current);
              for (const stock of availableAi) {
                if (selectedInView === availableAi.length) next.delete(stockKey(stock));
                else next.add(stockKey(stock));
              }
              return next;
            })} /></th>
          <th>Symbol / Rank</th><th>Screener</th><th>AI Reasoning</th><th>Data Summary</th><th>Action / Score</th></tr></thead>
          <tbody>{aiStocks.map(({ stock, rank }) => {
            const key = stockKey(stock);
            const added = shortlisted.has(key);
            return <tr key={key}><td><input type="checkbox" aria-label={`Select ${stock.symbol} from ${stock.category}`}
              disabled={!!busy || added} checked={added || selectedAi.has(key)}
              onChange={() => setSelectedAi(current => toggle(current, key))} /></td>
              <td><b>{stock.symbol}</b> <span className="ss-rank">#{rank}</span></td><td>{stock.category}</td><td>{stock.reasoning}</td>
              <td><div className="ss-pills"><span>RSI {stock.rsi}</span><span>{stock.support}</span></div></td>
              <td><span className="ss-score">{stock.rvol} · {stock.score}/100</span>
                <button type="button" className="ss-view-button"
                  onClick={() => openReview(stock, stock.searchId, 'INTRADAY', stock.analysis)}>View</button></td></tr>;
          })}
          {!aiStocks.length && <tr className="ss-empty-row"><td colSpan={6}>Run Level 1 analysis for a stock to start today’s list.</td></tr>}
          </tbody></table></div>
        <footer><strong>Selected across screeners: {selectedStocks.length}</strong>
          <button className="ss-primary" onClick={() => void add()} disabled={!!busy || !selectedStocks.length}>
            {busy === 'intraday' ? 'Saving…' : 'Add to Intraday List'}</button>
        </footer>
      </section>
      {review && <StockRecommendationDialog key={`${review.searchId}:${review.stock.symbol}`}
        symbol={review.stock.symbol} searchId={review.searchId} accessToken={session.accessToken}
        initialHorizon={review.horizon} fallback={review.analysis} currentViews={freshViews} loadIntraday={!!review.analysis}
        onClearView={viewHorizon => setFreshViews(current => ({ ...current, [viewHorizon]: undefined }))}
        onView={view => setFreshViews(current => ({ ...current, [view.horizon]: view }))}
        onClose={() => setReview(undefined)} />}
    </main><aside>
    {!showListOnly && fiaOpen && fiaSelection && <LevelOneFiaReviewCard
      key={fiaKey} accessToken={session.accessToken} selection={fiaSelection}
      savedReview={fiaLookup?.review} loading={!fiaLookup} loadError={fiaLookup?.error}
      onSaved={review => setFiaReviews(current => ({ ...current, [fiaKey]: { review } }))}
      onSavingChange={setFiaSaving} onClose={() => setFiaOpen(false)} />}
    <section className="ss-card ss-intraday">
      <header><span>☷</span><h2>Intraday List (Today)</h2><em>{intradayStocks.length} Stocks</em></header>
      <p>{today} · Select stocks to send for Level 2 review.</p>
      <div className="ss-side-table"><div className="ss-side-head"><span>✓</span><b>Symbol</b><b>Rank</b><b>Screener Category</b><b>Added At</b></div>
        {intradayStocks.map((stock, index) => <div className="ss-side-row" key={stockKey(stock)}>
          <input type="checkbox" aria-label={`Send ${stock.symbol} from ${stock.category} to Automation`}
            checked={!excluded.has(stockKey(stock))} onChange={() => setExcluded(current => toggle(current, stockKey(stock)))} />
          <b>{stock.symbol}</b><span className="ss-rank">#{index + 1}</span><span>{stock.category}</span><span>{stock.addedAt}</span>
        </div>)}
      </div>
      <button type="button" className="ss-primary ss-automate" onClick={automate} disabled={!!busy || !automationStocks.length}>
        ▷ &nbsp; Automate
      </button>
    </section></aside></div>
    {notice && <p className="ss-notice" role="status">{notice}</p>}
  </section>;
}
