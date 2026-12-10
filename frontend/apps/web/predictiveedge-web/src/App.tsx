import { FormEvent, useEffect, useState } from 'react';
import { AuthSession, clearStoredSession, loadStoredSession, login, logout, register, Registration, resendVerificationOtp, restoreStoredSession, SESSION_EXPIRED, storeSession, toIndianE164, verifyOtp } from './auth';
import { beginZerodhaConnection, BrokerOverview, disconnectZerodhaConnection, loadBrokerOverview, releaseZerodhaBrowserLease } from './broker';
import { MarketIntelligenceDashboard } from './MarketIntelligenceDashboard';
import { IntradayOpportunityEngine } from './IntradayOpportunityEngine';
import { SettingsPage } from './SettingsPage';
import { StockSearchPage } from './StockSearchPage';
import { AutomationWorkspace } from './AutomationWorkspace';
import { AnalysisHistoryPage } from './AnalysisHistoryPage';
import { AutomationCandidate } from './automation';
import './broker.css';
import './preopen-diagnostics.css';
import './intelligence-dashboard.css';
import './dashboard-overrides.css';
import './live-stock-discovery.css';
import './intraday-opportunity-engine.css';
import './workspace-sidebar.css';

type Screen = 'login' | 'register' | 'verify';

function Brand() {
  return <div className="brand"><span className="brand-mark">PE</span><span>Predictive<b>Edge</b></span></div>;
}

type WorkspacePage = 'DASHBOARD' | 'SEARCH' | 'INTRADAY' | 'HISTORY' | 'LIST' | 'AUTOMATION' | 'BACKTEST' | 'PAPER' | 'MANUAL' | 'KNOWLEDGE' | 'SETTINGS';

const workspaceItems: { page: WorkspacePage; label: string; icon: string }[] = [
  { page: 'DASHBOARD', label: 'Dashboard', icon: '⌂' }, { page: 'SEARCH', label: 'Stock Search', icon: '⌕' },
  { page: 'INTRADAY', label: 'Intraday Engine', icon: 'ϟ' }, { page: 'HISTORY', label: 'Analysis History', icon: '◷' },
  { page: 'LIST', label: 'Intraday List', icon: '☷' }, { page: 'AUTOMATION', label: 'Automation', icon: '▷' },
  { page: 'BACKTEST', label: 'Backtest', icon: '▣' }, { page: 'PAPER', label: 'Paper Trading', icon: '▤' },
  { page: 'MANUAL', label: 'Market Intelligence', icon: '◎' }, { page: 'KNOWLEDGE', label: 'Knowledge', icon: '⬡' },
  { page: 'SETTINGS', label: 'Settings', icon: '⚙' },
];

function WorkspaceSidebar({ page, displayName, signingOut, onChange, onSignOut }: {
  page: WorkspacePage; displayName: string; signingOut: boolean;
  onChange: (page: WorkspacePage) => void; onSignOut: () => void;
}) {
  return <aside className="workspace-sidebar"><Brand />
    <div className="workspace-profile" title={displayName}><span className="workspace-user" aria-hidden="true">{displayName.slice(0, 2).toUpperCase()}</span><b>{displayName}</b></div>
    <nav aria-label="PredictiveEdge workspace">{workspaceItems.map((item) =>
    <button type="button" key={item.page} className={page === item.page ? 'active' : ''} onClick={() => onChange(item.page)}><i>{item.icon}</i><span>{item.label}</span></button>)}</nav>
    <button type="button" className="workspace-signout" onClick={onSignOut} disabled={signingOut} aria-label="Sign out" title="Sign out">
      <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M15 4h4v16h-4M10 8l-4 4 4 4M6 12h10" /></svg><span>Sign out</span></button></aside>;
}

function FutureWorkspace({ title }: { title: string }) {
  return <section className="future-workspace"><span>PE</span><p className="eyebrow">PREDICTIVEEDGE WORKSPACE</p><h1>{title}</h1><p>This workspace is present in the product navigation and will be connected in its dedicated implementation phase.</p></section>;
}

function LoginForm({ onAuthenticated, onRegister }: { onAuthenticated: (session: AuthSession) => void; onRegister: () => void }) {
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  async function submit(event: FormEvent) {
    event.preventDefault(); setBusy(true); setError('');
    try { onAuthenticated(await login(email, password)); }
    catch (failure) { setError(failure instanceof Error ? failure.message : 'Unable to sign in.'); }
    finally { setBusy(false); }
  }

  return <form onSubmit={submit} className="auth-form">
    <p className="eyebrow">SECURE ACCESS</p><h1>Welcome back</h1><p className="lede">Sign in after both your email and mobile number are verified.</p>
    <label>Email address<input type="email" autoComplete="email" value={email} onChange={(event) => setEmail(event.target.value)} required /></label>
    <label>Password<input type="password" autoComplete="current-password" value={password} onChange={(event) => setPassword(event.target.value)} required /></label>
    {error && <p className="error" role="alert">{error}</p>}
    <button className="primary" disabled={busy}>{busy ? 'Signing in…' : 'Sign in'}</button>
    <p className="switch">New to PredictiveEdge? <button type="button" onClick={onRegister}>Create an account</button></p>
  </form>;
}

function RegisterForm({ onAccepted, onLogin }: { onAccepted: (registration: Registration) => void; onLogin: () => void }) {
  const [form, setForm] = useState({ displayName: '', email: '', mobileNumber: '', password: '', confirmPassword: '' });
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const update = (field: keyof typeof form, value: string) => setForm((current) => ({ ...current, [field]: value }));

  async function submit(event: FormEvent) {
    event.preventDefault(); setError('');
    if (form.password.length < 12) return setError('Use at least 12 characters for your password.');
    if (form.password !== form.confirmPassword) return setError('Passwords do not match.');
    setBusy(true);
    try {
      onAccepted(await register({ ...form, mobileNumber: toIndianE164(form.mobileNumber) }));
    } catch (failure) { setError(failure instanceof Error ? failure.message : 'Registration could not be completed.'); }
    finally { setBusy(false); }
  }

  return <form onSubmit={submit} className="auth-form register-form">
    <p className="eyebrow">CREATE YOUR IDENTITY</p><h1>Start with verified details</h1><p className="lede">We verify email through Amazon SES and mobile through our development SMS adapter.</p>
    <div className="field-grid">
      <label>Full name<input autoComplete="name" value={form.displayName} onChange={(event) => update('displayName', event.target.value)} required maxLength={120} /></label>
      <label>Email address<input type="email" autoComplete="email" value={form.email} onChange={(event) => update('email', event.target.value)} required /></label>
      <label>Mobile number<input inputMode="tel" autoComplete="tel" placeholder="9876543210" value={form.mobileNumber} onChange={(event) => update('mobileNumber', event.target.value)} required /></label>
      <label>Password<input type="password" autoComplete="new-password" value={form.password} onChange={(event) => update('password', event.target.value)} required minLength={12} /></label>
      <label>Confirm password<input type="password" autoComplete="new-password" value={form.confirmPassword} onChange={(event) => update('confirmPassword', event.target.value)} required /></label>
    </div>
    {error && <p className="error" role="alert">{error}</p>}
    <button className="primary" disabled={busy}>{busy ? 'Creating account…' : 'Create account & send OTPs'}</button>
    <p className="switch">Already registered? <button type="button" onClick={onLogin}>Sign in</button></p>
  </form>;
}

function VerifyForm({ registration, onComplete }: { registration: Registration; onComplete: () => void }) {
  const [emailOtp, setEmailOtp] = useState('');
  const [mobileOtp, setMobileOtp] = useState(registration.developmentMobileOtp ?? '');
  const [developmentMobileOtp, setDevelopmentMobileOtp] = useState(registration.developmentMobileOtp ?? '');
  const [verified, setVerified] = useState({ email: false, mobile: false });
  const [error, setError] = useState('');
  const [notice, setNotice] = useState(registration.deliveryWarning ?? '');
  const [busy, setBusy] = useState<'email' | 'mobile' | ''>('');

  async function verify(channel: 'email' | 'mobile', otp: string) {
    setBusy(channel); setError('');
    try { await verifyOtp(channel, registration.verificationSessionId, otp); setVerified((current) => ({ ...current, [channel]: true })); }
    catch (failure) { setError(failure instanceof Error ? failure.message : 'The OTP could not be verified.'); }
    finally { setBusy(''); }
  }

  async function resend(channel: 'email' | 'mobile') {
    setBusy(channel); setError(''); setNotice('');
    try {
      const result = await resendVerificationOtp(channel === 'email' ? 'EMAIL' : 'MOBILE', registration.verificationSessionId);
      if (channel === 'mobile' && result.developmentOtp) {
        setMobileOtp(result.developmentOtp);
        setDevelopmentMobileOtp(result.developmentOtp);
      }
      setNotice(`${channel === 'email' ? 'Email' : 'Mobile'} OTP was reissued.`);
    } catch (failure) { setError(failure instanceof Error ? failure.message : 'The OTP could not be resent.'); }
    finally { setBusy(''); }
  }

  const complete = verified.email && verified.mobile;
  return <section className="auth-form verification">
    <p className="eyebrow">DUAL VERIFICATION</p><h1>Verify both channels</h1><p className="lede">Codes expire in {Math.round(registration.expiresInSeconds / 60)} minutes.</p>
    <div className={verified.email ? 'otp-card complete' : 'otp-card'}><span className="channel">EMAIL</span><h2>{registration.maskedEmail}</h2><label>Six-digit email OTP<input inputMode="numeric" maxLength={6} value={emailOtp} onChange={(event) => setEmailOtp(event.target.value.replace(/\D/g, ''))} disabled={verified.email} /></label><div className="otp-actions"><button className="secondary" onClick={() => verify('email', emailOtp)} disabled={verified.email || busy !== '' || emailOtp.length !== 6}>{verified.email ? 'Email verified ✓' : busy === 'email' ? 'Working…' : 'Verify email'}</button><button className="resend" onClick={() => resend('email')} disabled={verified.email || busy !== ''}>Resend</button></div></div>
    <div className={verified.mobile ? 'otp-card complete' : 'otp-card'}><span className="channel">MOBILE · MOCK</span><h2>{registration.maskedMobileNumber}</h2><label>Six-digit mobile OTP<input inputMode="numeric" maxLength={6} value={mobileOtp} onChange={(event) => setMobileOtp(event.target.value.replace(/\D/g, ''))} disabled={verified.mobile} /></label>{registration.developmentMobileOtp && <small>Development OTP supplied by the mock SMS service.</small>}<div className="otp-actions"><button className="secondary" onClick={() => verify('mobile', mobileOtp)} disabled={verified.mobile || busy !== '' || mobileOtp.length !== 6}>{verified.mobile ? 'Mobile verified ✓' : busy === 'mobile' ? 'Working…' : 'Verify mobile'}</button><button className="resend" onClick={() => resend('mobile')} disabled={verified.mobile || busy !== ''}>Resend</button></div></div>
    {developmentMobileOtp && <p className="mock-otp">Mock mobile OTP: <strong>{developmentMobileOtp}</strong></p>}
    {notice && <p className="notice" role="status">{notice}</p>}
    {error && <p className="error" role="alert">{error}</p>}
    <button className="primary" onClick={onComplete} disabled={!complete}>Continue to sign in</button>
  </section>;
}

function Workspace({ session, onSignedOut }: { session: AuthSession; onSignedOut: () => void }) {
  const [busy, setBusy] = useState(false);
  async function signOut() { setBusy(true); try { await logout(session.accessToken); } finally { onSignedOut(); } }
  return <main className="workspace"><header><Brand /><button className="secondary" onClick={signOut} disabled={busy}>Sign out</button></header><section className="welcome"><span className="success">✓</span><p className="eyebrow">IDENTITY VERIFIED</p><h1>Welcome, {session.user.displayName}</h1><p>Your email and mobile number are verified. Broker connection remains the next, separate integration phase.</p><div className="identity-summary"><span><small>EMAIL</small>{session.user.email}</span><span><small>MOBILE</small>{session.user.mobileNumber}</span></div></section></main>;
}

function BrokerWorkspace({ session, onSignedOut }: { session: AuthSession; onSignedOut: () => void }) {
  const [busy, setBusy] = useState(false);
  const [workspacePage, setWorkspacePage] = useState<WorkspacePage>('SEARCH');
  const [automationCandidates, setAutomationCandidates] = useState<AutomationCandidate[]>();

  function openWorkspacePage(page: WorkspacePage) {
    if (page === 'AUTOMATION') setAutomationCandidates(undefined);
    setWorkspacePage(page);
  }
  const [broker, setBroker] = useState<BrokerOverview>();
  const [brokerError, setBrokerError] = useState('');

  useEffect(() => {
    let mounted = true;
    const refresh = () => loadBrokerOverview(session.accessToken)
      .then((overview) => { if (mounted) { setBroker(overview); setBrokerError(''); } })
      .catch((failure) => { if (mounted) setBrokerError(
        failure instanceof Error ? failure.message : 'Broker status is unavailable.'); });
    const release = () => { void releaseZerodhaBrowserLease(session.accessToken).catch(() => undefined); };
    void refresh();
    const heartbeat = window.setInterval(refresh, 30_000);
    window.addEventListener('pagehide', release);
    return () => {
      mounted = false;
      window.clearInterval(heartbeat);
      window.removeEventListener('pagehide', release);
    };
  }, [session.accessToken]);

  async function signOut() {
    setBusy(true);
    try {
      if (broker?.zerodhaConnected) await disconnectZerodhaConnection(session.accessToken);
    } catch {
      await releaseZerodhaBrowserLease(session.accessToken).catch(() => undefined);
    }
    try { await logout(session.accessToken); } finally { onSignedOut(); }
  }

  async function connectZerodha() {
    setBusy(true); setBrokerError('');
    try { window.location.href = (await beginZerodhaConnection(session.accessToken)).authorizationUrl; }
    catch (failure) {
      setBrokerError(failure instanceof Error ? failure.message : 'Zerodha connection could not start.');
      setBusy(false);
    }
  }

  async function disconnectZerodha() {
    setBusy(true); setBrokerError('');
    try {
      await disconnectZerodhaConnection(session.accessToken);
      setBroker(await loadBrokerOverview(session.accessToken));
    } catch (failure) {
      setBrokerError(failure instanceof Error ? failure.message : 'Zerodha could not be disconnected.');
    } finally { setBusy(false); }
  }

  const pageTitle = workspaceItems.find((item) => item.page === workspacePage)?.label ?? 'Workspace';
  const stockPage = workspacePage === 'SEARCH' || workspacePage === 'LIST';
  const focusedPage = stockPage || workspacePage === 'AUTOMATION' || workspacePage === 'HISTORY';
  return <main className={`workspace workspace-shell ${stockPage ? 'stock-search-workspace' : ''} ${workspacePage === 'AUTOMATION' || workspacePage === 'HISTORY' ? 'automation-workspace' : ''}`}><WorkspaceSidebar page={workspacePage} displayName={session.user.displayName} signingOut={busy} onChange={openWorkspacePage} onSignOut={signOut} /><div className="workspace-stage"><section className="workspace-content">
    {!focusedPage && <div className="workspace-heading"><p className="eyebrow">TRADING WORKSPACE</p><h1>Welcome, {session.user.displayName}</h1><p>Connect market data, validate strategies in simulation, and keep live execution locked.</p></div>}
    <div hidden={!stockPage}><StockSearchPage session={session} visible={stockPage} onOpenSettings={() => openWorkspacePage('SETTINGS')} showListOnly={workspacePage === 'LIST'} onAutomate={(candidates) => { setAutomationCandidates(candidates); setWorkspacePage('AUTOMATION'); }} /></div>
    <div hidden={workspacePage !== 'AUTOMATION'}>
      <AutomationWorkspace userId={session.user.id} accessToken={session.accessToken} visible={workspacePage === 'AUTOMATION'}
        candidates={automationCandidates} onOpenStockSearch={() => openWorkspacePage('SEARCH')} />
    </div>
    {workspacePage === 'HISTORY' && <AnalysisHistoryPage accessToken={session.accessToken} />}
    {workspacePage === 'MANUAL' && <MarketIntelligenceDashboard session={session} broker={broker} />}
    {workspacePage === 'INTRADAY' && <IntradayOpportunityEngine session={session} />}
    {workspacePage === 'SETTINGS' && <SettingsPage session={session} broker={broker}
      connectionBusy={busy} onConnectZerodha={connectZerodha} onDisconnectZerodha={disconnectZerodha} />}
    {!focusedPage && !['MANUAL', 'INTRADAY', 'SETTINGS'].includes(workspacePage) && <FutureWorkspace title={pageTitle} />}
    {brokerError && <p className="error" role="alert">{brokerError}</p>}
    {!focusedPage && <><div className="safety-banner"><span>LIVE</span><div><b>Live trading is locked</b><p>Execution remains unavailable until risk controls, audit persistence, and simulation quality gates are complete.</p></div></div>
    <div className="identity-summary"><span><small>VERIFIED EMAIL</small>{session.user.email}</span><span><small>VERIFIED MOBILE</small>{session.user.mobileNumber}</span></div></>}
  </section></div></main>;
}

export function App() {
  const [screen, setScreen] = useState<Screen>('login');
  const [registration, setRegistration] = useState<Registration>();
  const [session, setSession] = useState<AuthSession | undefined>(() => loadStoredSession());
  const [restoring, setRestoring] = useState(() => !loadStoredSession());
  const [sessionNotice, setSessionNotice] = useState('');
  const authenticated = (value: AuthSession) => { storeSession(value); setSession(value); setSessionNotice(''); };
  const signedOut = () => { clearStoredSession(); setSession(undefined); };
  useEffect(() => {
    const expired = () => {
      setSession(undefined); setScreen('login');
      setSessionNotice('Your PredictiveEdge session ended. Sign in to continue.');
    };
    window.addEventListener(SESSION_EXPIRED, expired);
    return () => window.removeEventListener(SESSION_EXPIRED, expired);
  }, []);
  useEffect(() => {
    if (!restoring) return;
    let active = true;
    void restoreStoredSession()
      .then(value => { if (active && value) { storeSession(value); setSession(value); } })
      .catch(() => { if (active) setSessionNotice('Could not restore your sign-in. You can sign in again.'); })
      .finally(() => { if (active) setRestoring(false); });
    return () => { active = false; };
  }, [restoring]);
  if (session) return <BrokerWorkspace session={session} onSignedOut={signedOut} />;
  if (restoring) return <main className="workspace"><p role="status">Checking your PredictiveEdge sign-in…</p></main>;
  return <main className="shell"><section className="story"><Brand /><div><p className="eyebrow">ACCOUNTABLE INTELLIGENCE</p><h2>Secure identity before broker connectivity.</h2><p>PredictiveEdge separates identity verification from broker authorization. Your broker credentials never enter this login flow.</p></div><ul><li><b>Amazon SES</b><span>Real email OTP delivery</span></li><li><b>Mock SMS</b><span>Safe development verification</span></li><li><b>Dual verification</b><span>Both channels required</span></li></ul></section><section className="panel">
    {screen === 'login' && <>{sessionNotice && <p className="notice" role="status">{sessionNotice}</p>}<LoginForm onAuthenticated={authenticated} onRegister={() => setScreen('register')} /></>}
    {screen === 'register' && <RegisterForm onAccepted={(result) => { setRegistration(result); setScreen('verify'); }} onLogin={() => setScreen('login')} />}
    {screen === 'verify' && registration && <VerifyForm registration={registration} onComplete={() => setScreen('login')} />}
  </section></main>;
}
