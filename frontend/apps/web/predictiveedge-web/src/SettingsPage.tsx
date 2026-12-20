import { useEffect, useState } from 'react';
import { LevelOneModel, loadAiModelSettings, saveAiModelSettings } from './aiModels';
import { AuthSession } from './auth';
import { BrokerOverview } from './broker';
import { beginFyersConnection, disconnectFyersConnection, FyersConnectionStatus, loadFyersConnection } from './fyers';
import { LiveMarketScreenCapability, loadLiveMarketScreenCapabilities } from './marketScreens';
import './settings-page.css';

export function SettingsPage({ session, broker, connectionBusy, onConnectZerodha, onDisconnectZerodha }: {
  session: AuthSession;
  broker?: BrokerOverview;
  connectionBusy: boolean;
  onConnectZerodha: () => void;
  onDisconnectZerodha: () => void;
}) {
  const [capability, setCapability] = useState<LiveMarketScreenCapability>();
  const [nseEnabled, setNseEnabled] = useState(true);
  const [trendlyneEnabled, setTrendlyneEnabled] = useState(true);
  const [fyers, setFyers] = useState<FyersConnectionStatus>();
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const [levelOneModel, setLevelOneModel] = useState<LevelOneModel>();
  const [savingModel, setSavingModel] = useState(false);

  useEffect(() => {
    void loadLiveMarketScreenCapabilities(session.accessToken)
      .then((values) => setCapability(values.find((value) => value.screenType === 'INTRADAY_OPPORTUNITY')))
      .catch(() => setCapability(undefined));
    void loadFyersConnection(session.accessToken).then(setFyers).catch(() => setFyers(undefined));
    void loadAiModelSettings(session.accessToken).then((settings) => setLevelOneModel(settings.preOpenLevelOne))
      .catch(() => setLevelOneModel(undefined));
  }, [session.accessToken]);

  /** Exactly one Level 1 model is on, so choosing one switches the other off. */
  async function chooseLevelOneModel(model: LevelOneModel) {
    if (model === levelOneModel) return;
    setSavingModel(true); setNotice('');
    try { setLevelOneModel((await saveAiModelSettings(session.accessToken, { preOpenLevelOne: model })).preOpenLevelOne); }
    catch (failure) { setNotice(failure instanceof Error ? failure.message : 'The Level 1 model could not be changed.'); }
    finally { setSavingModel(false); }
  }

  async function toggleFyersConnection() {
    setBusy(true); setNotice('');
    try {
      if (fyers?.connected) {
        await disconnectFyersConnection(session.accessToken); setFyers(await loadFyersConnection(session.accessToken));
        setBusy(false);
      } else {
        window.location.href = (await beginFyersConnection(session.accessToken)).authorizationUrl;
      }
    } catch (failure) { setNotice(failure instanceof Error ? failure.message : 'FYERS connection could not be changed.'); setBusy(false); }
  }

  return <section className="settings-page">
    <section className="connection-bar" aria-label="Data source connections">
      <div><p className="eyebrow">CONNECTIONS</p><h3>Research data sources</h3></div>
      <div className="connection-toggles">
        <button type="button" role="switch" aria-checked={broker?.zerodhaConnected === true} className={broker?.zerodhaConnected ? 'connected' : ''} disabled={connectionBusy || !broker?.zerodhaConfigured} onClick={broker?.zerodhaConnected ? onDisconnectZerodha : onConnectZerodha}><span><i>Z</i><b>Zerodha</b><small>{broker?.zerodhaConnected ? broker.zerodhaAccountId ?? 'Connected' : broker?.zerodhaConfigured ? 'Ready' : 'Setup required'}</small></span><em /></button>
        <button type="button" role="switch" aria-checked={fyers?.connected === true} className={fyers?.connected ? 'connected' : ''} disabled={busy || fyers?.configured === false} onClick={() => void toggleFyersConnection()}><span><i>F</i><b>FYERS</b><small>{fyers?.connected ? fyers.accountId ?? 'Connected' : fyers?.configured === false ? 'Setup required' : 'Primary discovery'}</small></span><em /></button>
        <button type="button" role="switch" aria-checked={nseEnabled && capability?.available === true} className={nseEnabled && capability?.available ? 'connected' : ''} disabled={!capability?.available} onClick={() => setNseEnabled((value) => !value)}><span><i>N</i><b>NSE</b><small>{capability?.available ? 'Fallback available' : 'Unavailable'}</small></span><em /></button>
        <button type="button" role="switch" aria-checked={trendlyneEnabled} className={trendlyneEnabled ? 'connected' : ''} onClick={() => setTrendlyneEnabled((value) => !value)}><span><i>T</i><b>Trendlyne</b><small>Research evidence</small></span><em /></button>
      </div>
    </section>
    <section className="connection-bar" aria-label="Intraday Screener AI models">
      <div><p className="eyebrow">AI MODELS</p><h3>Intraday Screener Level 1</h3></div>
      <div className="connection-toggles model-toggles" role="radiogroup" aria-label="Level 1 model">
        <button type="button" role="radio" aria-checked={levelOneModel === 'OLLAMA'} className={levelOneModel === 'OLLAMA' ? 'connected' : ''}
          disabled={savingModel || !levelOneModel} onClick={() => void chooseLevelOneModel('OLLAMA')}><span><i>O</i><b>Ollama</b><small>Local · free · about 1½ minutes</small></span><em /></button>
        <button type="button" role="radio" aria-checked={levelOneModel === 'HAIKU'} className={levelOneModel === 'HAIKU' ? 'connected' : ''}
          disabled={savingModel || !levelOneModel} onClick={() => void chooseLevelOneModel('HAIKU')}><span><i>H</i><b>Haiku 5.5</b><small>OpenRouter · paid · about 20 seconds</small></span><em /></button>
      </div>
    </section>
    {notice && <p className="connection-note" role="status">{notice}</p>}
  </section>;
}
