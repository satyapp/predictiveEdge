export type User = {
  id: string;
  email: string;
  mobileNumber: string;
  displayName: string;
  state: string;
  emailVerified: boolean;
  mobileVerified: boolean;
};

export type Registration = {
  message: string;
  verificationSessionId: string;
  requiredChannels: ['EMAIL', 'MOBILE'];
  maskedEmail: string;
  maskedMobileNumber: string;
  developmentMobileOtp?: string;
  expiresInSeconds: number;
  deliveryWarning?: string;
};

export type AuthSession = {
  accessToken: string;
  tokenType: 'Bearer';
  expiresIn: number;
  sessionId: string;
  user: User;
};

const SESSION_KEY = 'predictiveedge.auth.session';
const SESSION_ID_KEY = 'predictiveedge.auth.session-id';
export const SESSION_EXPIRED = 'predictiveedge-session-expired';
let workspaceToken: string | undefined;
let pendingRefresh: { sessionId: string; request: Promise<AuthSession> } | undefined;

export function loadStoredSession(): AuthSession | undefined {
  try {
    const value = sessionStorage.getItem(SESSION_KEY);
    return value ? JSON.parse(value) as AuthSession : undefined;
  } catch { return undefined; }
}

export function storeSession(session: AuthSession) {
  workspaceToken = session.accessToken;
  sessionStorage.setItem(SESSION_KEY, JSON.stringify(session));
  try { localStorage.setItem(SESSION_ID_KEY, session.sessionId); } catch { /* Current tab still works. */ }
}

export function clearStoredSession() {
  const sessionId = loadStoredSession()?.sessionId;
  workspaceToken = undefined;
  sessionStorage.removeItem(SESSION_KEY);
  forgetSessionId(sessionId);
}

function rememberedSessionId() {
  try { return localStorage.getItem(SESSION_ID_KEY); } catch { return null; }
}

function forgetSessionId(sessionId?: string) {
  if (!sessionId) return;
  try {
    if (rememberedSessionId() === sessionId) localStorage.removeItem(SESSION_ID_KEY);
  } catch { /* Current tab still signs out. */ }
}

function requestRefresh(sessionId: string) {
  return fetch('/api/identity/v1/auth/refresh', {
    method: 'POST',
    headers: { 'X-PredictiveEdge-Session': sessionId },
  });
}

export async function restoreStoredSession() {
  const sessionId = rememberedSessionId();
  if (!sessionId) return undefined;
  const response = await requestRefresh(sessionId);
  if (response.status === 401) forgetSessionId(sessionId);
  if (!response.ok) return undefined;
  const restored = await response.json() as AuthSession;
  if (restored.sessionId === sessionId && rememberedSessionId() === sessionId) return restored;
}

function renewSession(session: AuthSession) {
  if (pendingRefresh?.sessionId === session.sessionId) return pendingRefresh.request;
  const refresh = (async () => {
    const response = await requestRefresh(session.sessionId);
    if (response.status === 401) {
      if (loadStoredSession()?.sessionId === session.sessionId) {
        clearStoredSession();
        window.dispatchEvent(new Event(SESSION_EXPIRED));
      }
      throw new Error('Your PredictiveEdge session ended. Sign in to continue.');
    }
    if (!response.ok) throw new Error('Could not renew your PredictiveEdge session. Try again.');
    const updated = await response.json() as AuthSession;
    if (updated.sessionId !== session.sessionId || loadStoredSession()?.sessionId !== session.sessionId) {
      throw new Error('Your PredictiveEdge sign-in changed. Try again.');
    }
    sessionStorage.setItem(SESSION_KEY, JSON.stringify(updated));
    return updated;
  })();
  const request = refresh.finally(() => {
    if (pendingRefresh?.request === request) pendingRefresh = undefined;
  });
  pendingRefresh = { sessionId: session.sessionId, request };
  return request;
}

export async function authenticatedFetch(path: string, init: RequestInit) {
  const headers = new Headers(init.headers);
  const authorization = headers.get('Authorization');
  const session = loadStoredSession();
  if (!workspaceToken && authorization === `Bearer ${session?.accessToken}`) workspaceToken = session?.accessToken;
  if (!session || !workspaceToken || authorization !== `Bearer ${workspaceToken}`) return fetch(path, init);

  headers.set('Authorization', `Bearer ${session.accessToken}`);
  const response = await fetch(path, { ...init, headers });
  // The security filter marks requests rejected before the controller, so broker errors and executed
  // mutations never trigger a replay.
  if (!requiresIdentity(response) || init.keepalive || init.signal?.aborted) return response;
  const current = loadStoredSession();
  if (current?.sessionId !== session.sessionId) return response;
  const renewed = current.accessToken === session.accessToken ? await renewSession(current) : current;
  headers.set('Authorization', `Bearer ${renewed.accessToken}`);
  return fetch(path, { ...init, headers });
}

export function requiresIdentity(response: Response) {
  return response.status === 401 && response.headers.get('X-PredictiveEdge-Auth') === 'required';
}

type ErrorPayload = { message?: string; fieldErrors?: { field: string; message?: string }[] };

async function request<T>(path: string, init: RequestInit): Promise<T> {
  const response = await fetch(`/api/identity/v1${path}`, {
    ...init,
    headers: { 'Content-Type': 'application/json', ...(init.headers ?? {}) },
  });
  if (!response.ok) {
    const payload = await response.json().catch(() => ({})) as ErrorPayload;
    const fieldMessage = payload.fieldErrors?.find((field) => field.message)?.message;
    throw new Error(fieldMessage ?? payload.message ?? 'The request could not be completed.');
  }
  if (response.status === 204) return undefined as T;
  return response.json() as Promise<T>;
}

export function register(input: { displayName: string; email: string; mobileNumber: string; password: string }) {
  return request<Registration>('/auth/register', { method: 'POST', body: JSON.stringify(input) });
}

export function verifyOtp(channel: 'email' | 'mobile', verificationSessionId: string, otp: string) {
  return request<void>(`/auth/verify-${channel}`, {
    method: 'POST',
    body: JSON.stringify({ verificationSessionId, otp }),
  });
}

export function resendVerificationOtp(channel: 'EMAIL' | 'MOBILE', verificationSessionId: string) {
  return request<{ developmentOtp?: string; expiresInSeconds: number }>('/auth/verification/otp/resend', {
    method: 'POST',
    body: JSON.stringify({ verificationSessionId, channel }),
  });
}

export function login(email: string, password: string) {
  return request<AuthSession>('/auth/login', { method: 'POST', body: JSON.stringify({ email, password }) });
}

export function logout(accessToken: string) {
  const current = loadStoredSession();
  return request<void>('/auth/logout', { method: 'POST', headers: {
    Authorization: `Bearer ${current?.accessToken ?? accessToken}`,
    ...(current && { 'X-PredictiveEdge-Session': current.sessionId }),
  } });
}

export function toIndianE164(value: string) {
  const digits = value.replace(/\D/g, '');
  const national = digits.startsWith('91') && digits.length > 10 ? digits.slice(2) : digits;
  return national.length === 10 ? `+91${national}` : value.trim();
}
