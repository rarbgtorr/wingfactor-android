import {
  HttpError, database, failure, interviewFilter, periodFrom, response, sessionFrom, sessionHash
} from '../counts-common.mjs';

const CERTIFICATION_URL = 'https://aexcqqxnpgjnegmolkjt.supabase.co/functions/v1/wingfactor-certification-counts';

export function handler(db, request = fetch, now = () => new Date()) {
  return async req => {
    try {
      if (req.method !== 'GET') return response(405, { error: 'Method not allowed.' });
      const token = sessionFrom(req);
      const hash = await sessionHash(token);
      const [session] = await db('wc_sessions', new URLSearchParams({
        select: 'user_id', token_hash: 'eq.' + hash, limit: '1'
      }));
      if (!session) throw new HttpError(401, 'Sign in to continue.');
      if (!session.user_id) throw new HttpError(403, 'Administrator access required.');
      const [user] = await db('wc_users', new URLSearchParams({
        select: 'role,disabled', id: 'eq.' + session.user_id, limit: '1'
      }));
      if (!user || user.disabled) throw new HttpError(401, 'Sign in to continue.');
      if (user.role !== 'admin') throw new HttpError(403, 'Administrator access required.');

      const url = new URL(req.url);
      if (url.pathname.endsWith('/authorize')) return response(200, { ok: true });
      const period = periodFrom(url);
      const measuredAt = now();
      const certificationUrl = new URL(CERTIFICATION_URL);
      certificationUrl.searchParams.set('period', period);
      // The certification project repeats the role check against this project's authorize route.
      const certificationCount = async () => {
        const result = await request(certificationUrl, {
          headers: { Cookie: 'wf_session=' + token },
          redirect: 'error',
          signal: AbortSignal.timeout(12_000)
        });
        if ([401, 403].includes(result.status)) throw new HttpError(result.status, 'Administrator access required.');
        if (!result.ok) throw new Error('Certification count is unavailable.');
        const { total } = await result.json();
        if (!Number.isSafeInteger(total) || total < 0) throw new Error('Invalid certification count.');
        return total;
      };
      const totals = await Promise.allSettled([
        db('testing_support_appointments', interviewFilter(period, measuredAt), true),
        certificationCount()
      ]);
      if (totals[1].status === 'rejected' && totals[1].reason instanceof HttpError) {
        throw totals[1].reason;
      }
      if (totals.every(total => total.status === 'rejected')) throw new Error('Booking counts are unavailable.');
      return response(200, {
        period,
        timezone: 'Asia/Kolkata',
        interview: totals[0].status === 'fulfilled' ? totals[0].value : null,
        certification: totals[1].status === 'fulfilled' ? totals[1].value : null
      });
    } catch (error) {
      return failure(error);
    }
  };
}

if (typeof Deno !== 'undefined') {
  const key = JSON.parse(Deno.env.get('SUPABASE_SECRET_KEYS') ?? '{}').default
    ?? Deno.env.get('SUPABASE_SERVICE_ROLE_KEY');
  Deno.serve(handler(database(Deno.env.get('SUPABASE_URL'), key)));
}
