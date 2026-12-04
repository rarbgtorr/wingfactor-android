import {
  HttpError, certificationFilter, database, failure, periodFrom, response, sessionFrom
} from '../counts-common.mjs';

const CHECK_ADMIN = 'https://nmgjkexfgytjivxudsmo.supabase.co/functions/v1/wingfactor-mobile-counts/authorize';

export function handler(db, request = fetch, now = () => new Date()) {
  return async req => {
    try {
      if (req.method !== 'GET') return response(405, { error: 'Method not allowed.' });
      const token = sessionFrom(req);
      const period = periodFrom(new URL(req.url));
      const admin = await request(CHECK_ADMIN, {
        headers: { Cookie: 'wf_session=' + token },
        redirect: 'error',
        signal: AbortSignal.timeout(4_000)
      });
      if ([401, 403].includes(admin.status)) throw new HttpError(admin.status, 'Administrator access required.');
      if (!admin.ok || (await admin.json()).ok !== true) throw new Error('Authorization service unavailable.');
      const total = await db('bookings', certificationFilter(period, now()), true);
      return response(200, { total });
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
