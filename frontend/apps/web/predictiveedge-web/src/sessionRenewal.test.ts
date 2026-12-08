import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { authenticatedFetch, AuthSession, clearStoredSession, loadStoredSession, restoreStoredSession, SESSION_EXPIRED, storeSession } from './auth';

const session: AuthSession = {
  sessionId: 'session-one', accessToken: 'original', tokenType: 'Bearer', expiresIn: 900,
  user: { id: 'user-one', email: 'user@example.com', mobileNumber: '', displayName: 'User',
    state: 'ACTIVE', emailVerified: true, mobileVerified: true },
};
const request = { method: 'POST', headers: { Authorization: 'Bearer original' }, body: '{"symbol":"INFY"}' };
const required = () => new Response(null, { status: 401, headers: { 'X-PredictiveEdge-Auth': 'required' } });

function storage() {
  const values = new Map<string, string>();
  return {
    getItem: (key: string) => values.get(key) ?? null,
    setItem: (key: string, value: string) => values.set(key, value),
    removeItem: (key: string) => values.delete(key),
  };
}

beforeEach(() => {
  vi.stubGlobal('sessionStorage', storage());
  vi.stubGlobal('localStorage', storage());
  vi.stubGlobal('window', new EventTarget());
  storeSession(session);
});
afterEach(() => {
  clearStoredSession();
  vi.unstubAllGlobals();
});

it('renews once for parallel expired requests and retries each with the same body', async () => {
  const replayed: RequestInit['body'][] = [];
  const fetchMock = vi.fn(async (url: string, init: RequestInit) => {
    if (url.endsWith('/auth/refresh')) return Response.json({ ...session, accessToken: 'renewed' });
    if (new Headers(init.headers).get('Authorization') === 'Bearer original') return required();
    replayed.push(init.body);
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer renewed');
    return new Response(null, { status: 204 });
  });
  vi.stubGlobal('fetch', fetchMock);

  const results = await Promise.all([authenticatedFetch('/search', request), authenticatedFetch('/status', request)]);

  expect(results.map(response => response.status)).toEqual([204, 204]);
  expect(fetchMock.mock.calls.filter(([url]) => url.endsWith('/auth/refresh'))).toHaveLength(1);
  expect(replayed).toEqual([request.body, request.body]);
});

it('leaves the PredictiveEdge sign-in intact when a broker returns 401', async () => {
  const fetchMock = vi.fn(async () => new Response(null, { status: 401 }));
  vi.stubGlobal('fetch', fetchMock);
  expect((await authenticatedFetch('/search', request)).status).toBe(401);
  expect(fetchMock).toHaveBeenCalledTimes(1);
  expect(loadStoredSession()).toEqual(session);
});

it('clears the session only when the identity server rejects renewal', async () => {
  const expired = vi.fn();
  window.addEventListener(SESSION_EXPIRED, expired);
  vi.stubGlobal('fetch', vi.fn(async (url: string) => url.endsWith('/auth/refresh')
    ? new Response(null, { status: 401 }) : required()));
  await expect(authenticatedFetch('/search', request)).rejects.toThrow('Sign in to continue');
  expect(loadStoredSession()).toBeUndefined();
  expect(expired).toHaveBeenCalledOnce();
});

it('resumes in a new tab using the saved session ID rather than an access token', async () => {
  vi.stubGlobal('sessionStorage', storage());
  const fetchMock = vi.fn(async (_url: string, init: RequestInit) => {
    const headers = new Headers(init.headers);
    expect(headers.get('X-PredictiveEdge-Session')).toBe(session.sessionId);
    expect(headers.has('Authorization')).toBe(false);
    return Response.json({ ...session, accessToken: 'restored' });
  });
  vi.stubGlobal('fetch', fetchMock);
  expect((await restoreStoredSession())?.accessToken).toBe('restored');
  expect(fetchMock).toHaveBeenCalledOnce();
});
