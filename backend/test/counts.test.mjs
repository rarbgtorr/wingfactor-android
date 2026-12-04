import assert from 'node:assert/strict';
import { test } from 'node:test';
import { certificationFilter, database, interviewFilter, istDay } from '../counts-common.mjs';
import { handler as mobile } from '../mobile-counts/index.mjs';
import { handler as certification } from '../certification-counts/index.mjs';

const measuredAt = new Date('2026-12-04T18:41:00.000Z');
const token = 'z'.repeat(43);
const cookie = { Cookie: 'wf_session=' + token };
const req = (path = '', headers = cookie) => new Request('https://sample.test/functions/v1/counts' + path, { headers });
const db = role => async (table, query) => {
  if (table === 'wc_sessions') {
    assert.match(query.get('token_hash'), /^eq\.[a-f0-9]{64}$/);
    return role ? [{ user_id: 'staff' }] : [];
  }
  if (table === 'wc_users') return [{ role, disabled: role === 'disabled' }];
  if (table === 'testing_support_appointments') {
    assert.equal(query.get('booking_type'), 'eq.interview');
    return 8;
  }
  throw new Error('Unexpected table');
};

test('today and upcoming use the actual start in IST at the date boundary', () => {
  assert.equal(istDay(measuredAt).date, '2026-12-05');
  assert.deepEqual(interviewFilter('today', measuredAt).getAll('starts_at'),
    ['gte.2026-12-05T00:00:00+05:30', 'lt.2026-12-06T00:00:00+05:30']);
  assert.equal(interviewFilter('upcoming', measuredAt).get('starts_at'), 'gte.2026-12-04T18:41:00.000Z');
  assert.match(certificationFilter('upcoming', measuredAt).get('or'), /booking_date.eq.2026-12-05,start_time.gte.00:11:00.000/);
  assert.equal(certificationFilter('all', measuredAt).has('booking_date'), false);
});

test('missing, revoked, disabled and non-admin sessions cannot query totals', async () => {
  const rejectFetch = async () => { assert.fail('Unauthorized requests must not reach certification.'); };
  const adminHandler = mobile(db('admin'), rejectFetch);
  assert.equal((await adminHandler(req('', {}))).status, 401);
  assert.equal((await adminHandler(req('', { Cookie: cookie.Cookie + '; ' + cookie.Cookie }))).status, 401);
  assert.equal((await mobile(db(''), rejectFetch)(req())).status, 401);
  assert.equal((await mobile(db('disabled'), rejectFetch)(req())).status, 401);
  assert.equal((await mobile(db('agent'), rejectFetch)(req())).status, 403);
  assert.equal((await mobile(async () => [{ user_id: null }], rejectFetch)(req())).status, 403);
});

test('admin gets counts, including zero, with no personal data', async () => {
  const authorize = mobile(db('admin'), () => assert.fail('Authorization must not query counts.'));
  const cert = certification(async (table, query) => {
    assert.equal(table, 'bookings');
    assert.equal(query.get('booking_date'), 'eq.2026-12-05');
    return 0;
  }, (url, options) => authorize(new Request(url, options)), () => measuredAt);
  const fetchCert = (url, options) => cert(new Request(url, options));
  const reply = await mobile(db('admin'), fetchCert, () => measuredAt)(req());
  assert.equal(reply.headers.get('Cache-Control'), 'no-store');
  assert.deepEqual(await reply.json(), { period: 'today', timezone: 'Asia/Kolkata', interview: 8, certification: 0 });
});

test('failed count is unavailable while other count remains visible', async () => {
  const reply = await mobile(db('admin'), async () => new Response(null, { status: 502 }))(req('?period=all'));
  assert.deepEqual(await reply.json(), { period: 'all', timezone: 'Asia/Kolkata', interview: 8, certification: null });
});

test('certification route denies unauthorized requests on its own', async () => {
  const handler = certification(() => assert.fail('Authorization should precede DB access.'),
    async () => new Response(null, { status: 403 }));
  assert.equal((await handler(req())).status, 403);
});

test('exact counts use HEAD and require a valid range', async () => {
  const db = database('https://db.test', 'sb_secret_fixture', async (path, options) => {
    assert.equal(path.pathname, '/rest/v1/bookings');
    assert.equal(options.method, 'HEAD');
    assert.equal(options.headers.Prefer, 'count=exact');
    assert.equal(options.headers.Authorization, undefined);
    return new Response(null, { status: 200, headers: { 'Content-Range': '0-999/5678' } });
  });
  assert.equal(await db('bookings', new URLSearchParams(), true), 5678);
});
