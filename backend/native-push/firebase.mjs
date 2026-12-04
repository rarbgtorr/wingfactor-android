// Optional FCM delivery for the existing WingFactor support notification queue.
const tokenUrl = 'https://oauth2.googleapis.com/token';
const scope = 'https://www.googleapis.com/auth/firebase.messaging';
const kinds = new Set(['message', 'reply', 'assigned', 'reminder', 'escalation', 'call', 'test']);
const uuid = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/;
const bytes = new TextEncoder();

export function parseRegistration(value) {
  if (!value || typeof value.token !== 'string' || !/^[A-Za-z0-9_:-]{50,4096}$/.test(value.token)
      || typeof value.binding !== 'string' || !uuid.test(value.binding)) {
    return null;
  }
  return { transport: 'fcm', token: value.token, binding: value.binding };
}

function base64url(value) {
  return btoa(String.fromCharCode(...value)).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '');
}

export function messageFor(device, job, now = Date.now()) {
  const until = Math.min(Number(job.expires_at), now + 300_000);
  const test = job.kind === 'test';
  if (!kinds.has(job.kind) || (!test && !/^[\w-]{10,100}$/.test(job.room_id ?? ''))
      || !Number.isFinite(until) || until <= now) return null;
  return {
    message: {
      token: device.token,
      data: { 'push.binding': device.binding, kind: job.kind, room: test ? '' : job.room_id, expiresAt: String(until) },
      android: { priority: 'high', ttl: Math.max(1, Math.ceil((until - now) / 1000)) + 's' }
    }
  };
}

export function createFirebaseSender(raw, request = fetch, clock = Date.now) {
  if (!raw) return null;
  const service = JSON.parse(raw);
  if (!/^[a-z0-9-]{5,63}$/.test(service.project_id ?? '') || typeof service.client_email !== 'string'
      || !service.private_key?.startsWith('-----BEGIN PRIVATE KEY-----')) {
    throw new Error('Invalid Firebase service account configuration.');
  }
  const endpoint = `https://fcm.googleapis.com/v1/projects/${service.project_id}/messages:send`;
  let credentials;
  let pending;

  async function exchangeToken() {
    const seconds = Math.floor(clock() / 1000);
    const claims = { iss: service.client_email, scope, aud: tokenUrl, iat: seconds, exp: seconds + 3600 };
    const prefix = base64url(bytes.encode('{"alg":"RS256","typ":"JWT"}')) + '.'
      + base64url(bytes.encode(JSON.stringify(claims)));
    const pem = service.private_key.replace(/-----[^-]+-----|\s/g, '');
    const key = await crypto.subtle.importKey('pkcs8', Uint8Array.from(atob(pem), char => char.charCodeAt(0)),
      { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
    const signed = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, bytes.encode(prefix));
    const assertion = prefix + '.' + base64url(new Uint8Array(signed));
    const response = await request(tokenUrl, {
      method: 'POST',
      redirect: 'error',
      body: new URLSearchParams({ grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer', assertion }),
      signal: AbortSignal.timeout(5000)
    });
    if (!response.ok) throw new Error('FCM authorization failed.');
    const token = await response.json();
    if (typeof token.access_token !== 'string' || !Number.isFinite(token.expires_in)) {
      throw new Error('FCM authorization response was invalid.');
    }
    credentials = { accessToken: token.access_token, expiry: clock() + token.expires_in * 1000 };
    return credentials.accessToken;
  }

  function accessToken() {
    if (credentials?.expiry > clock() + 60_000) return credentials.accessToken;
    pending ??= exchangeToken().finally(() => { pending = null; });
    return pending;
  }

  return async function send(device, job) {
    const payload = messageFor(device, job, clock());
    if (!payload) return;
    const auth = await accessToken();
    const response = await request(endpoint, {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + auth, 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      redirect: 'error',
      signal: AbortSignal.timeout(7500)
    });
    if (response.ok) return;
    if (response.status === 401) credentials = null;
    const { error } = await response.json().catch(() => ({}));
    const problem = new Error('FCM delivery failed.');
    if (error?.details?.some(detail => detail.errorCode === 'UNREGISTERED')) problem.statusCode = 410;
    throw problem;
  };
}

export function firebaseFromEnvironment(value) {
  try {
    return createFirebaseSender(value);
  } catch {
    // A Firebase misconfiguration must leave browser chat and Web Push available.
    console.error('WingFactor Firebase configuration is invalid.');
    return null;
  }
}
