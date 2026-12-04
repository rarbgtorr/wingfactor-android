export const response = (status, body) => Response.json(body, {
  status,
  headers: { 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' }
});

export class HttpError extends Error {
  constructor(status, message) {
    super(message);
    this.status = status;
  }
}

export function periodFrom(url) {
  const period = url.searchParams.get('period') ?? 'today';
  if (!['today', 'upcoming', 'all'].includes(period)) throw new HttpError(400, 'Invalid period.');
  return period;
}

export function sessionFrom(req) {
  const cookies = (req.headers.get('cookie') ?? '').split(';').map(cookie => cookie.trim());
  const sessions = cookies.filter(cookie => cookie.startsWith('wf_session='));
  const token = sessions.length === 1 ? sessions[0].slice('wf_session='.length) : '';
  if (!/^[A-Za-z0-9_-]{43}$/.test(token)) throw new HttpError(401, 'Sign in to continue.');
  return token;
}

export async function sessionHash(token) {
  const bytes = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(token));
  return Array.from(new Uint8Array(bytes), byte => byte.toString(16).padStart(2, '0')).join('');
}

export function istDay(now) {
  const local = new Date(now.getTime() + (5 * 60 + 30) * 60_000).toISOString();
  const date = local.slice(0, 10);
  const time = local.slice(11, 23);
  const tomorrow = new Date(Date.parse(date) + 86_400_000).toISOString().slice(0, 10);
  return { date, time, nextMidnight: tomorrow + 'T00:00:00+05:30' };
}

export function interviewFilter(period, now) {
  const { date, nextMidnight } = istDay(now);
  const params = new URLSearchParams({ select: 'id', booking_type: 'eq.interview', status: 'neq.cancelled' });
  if (period === 'today') {
    params.append('starts_at', 'gte.' + date + 'T00:00:00+05:30');
    params.append('starts_at', 'lt.' + nextMidnight);
  }
  if (period === 'upcoming') {
    params.set('status', 'eq.booked');
    params.set('starts_at', 'gte.' + now.toISOString());
  }
  return params;
}

export function certificationFilter(period, now) {
  const { date, time } = istDay(now);
  const params = new URLSearchParams({ select: 'id', status: 'eq.booked' });
  if (period === 'today') params.set('booking_date', 'eq.' + date);
  if (period === 'upcoming') {
    params.set('or', `(booking_date.gt.${date},and(booking_date.eq.${date},start_time.gte.${time}))`);
  }
  return params;
}

export function database(url, key, request = fetch) {
  if (!url || !key) throw new Error('Database access is unavailable.');
  return async (table, params, count = false) => {
    const path = new URL('/rest/v1/' + table, url);
    path.search = params.toString();
    const headers = { apikey: key };
    if (!key.startsWith('sb_secret_')) headers.Authorization = 'Bearer ' + key;
    if (count) headers.Prefer = 'count=exact';
    const result = await request(path, {
      method: count ? 'HEAD' : 'GET',
      headers,
      redirect: 'error',
      signal: AbortSignal.timeout(7000)
    });
    if (!result.ok) throw new Error('Database request failed.');
    if (!count) return result.json();
    const total = /\/(\d+)$/.exec(result.headers.get('content-range') ?? '');
    const value = total ? Number(total[1]) : NaN;
    if (!Number.isSafeInteger(value)) throw new Error('Invalid database count.');
    return value;
  };
}

export function failure(error) {
  if (error instanceof HttpError) return response(error.status, { error: error.message });
  return response(503, { error: 'Booking totals are temporarily unavailable.' });
}
