import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createFirebaseSender, messageFor, parseRegistration } from '../native-push/firebase.mjs';

const token = 'fcm_' + 'x'.repeat(140);
const binding = '12345678-1234-1234-1234-123456789012';
const device = parseRegistration({ token, binding });
const job = { kind: 'message', room_id: 'sample-room-1234', expires_at: 9_000_000,
  payload: { body: 'Private chat text', title: 'Member name' } };

test('registration accepts only an FCM token and an installation binding', () => {
  assert.deepEqual(device, { transport: 'fcm', token, binding });
  assert.equal(parseRegistration({ token: '../../fake', binding }), null);
  assert.equal(parseRegistration({ token, binding: token }), null);
});

test('FCM carries only routing data with bounded expiry', () => {
  assert.deepEqual(messageFor(device, job, 1000).message, {
    token,
    data: { 'push.binding': binding, kind: 'message', room: 'sample-room-1234', expiresAt: '301000' },
    android: { priority: 'high', ttl: '300s' }
  });
  assert.equal(messageFor(device, { ...job, kind: 'call', expires_at: 999 }, 1000), null);
  assert.equal(messageFor(device, { ...job, kind: 'other' }, 1000), null);
});

test('test alerts have no conversation routing or personal data', () => {
  const test = { kind: 'test', room_id: null, expires_at: 61_000 };
  assert.deepEqual(messageFor(device, test, 1000).message.data,
    { 'push.binding': binding, kind: 'test', room: '', expiresAt: '61000' });
  assert.equal(messageFor(device, test, 61_000), null);
  assert.equal(messageFor(device, { ...test, kind: 'reply' }, 1000), null);
  assert.equal(messageFor(device, { ...test, expires_at: undefined }, 1000), null);
});

test('FCM sender caches scoped OAuth credentials and prunes an unregistered device', async () => {
  const { privateKey } = await crypto.subtle.generateKey(
    { name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' },
    true, ['sign', 'verify']);
  const key = Buffer.from(await crypto.subtle.exportKey('pkcs8', privateKey)).toString('base64');
  const service = { project_id: 'wingfactor-testing', client_email: 'test@example.org',
    private_key: '-----BEGIN PRIVATE KEY-----\n' + key + '\n-----END PRIVATE KEY-----' };
  let oauthCalls = 0;
  let deliveries = 0;
  const send = createFirebaseSender(JSON.stringify(service), async (url, request) => {
    if (url === 'https://oauth2.googleapis.com/token') {
      oauthCalls++;
      const claims = JSON.parse(Buffer.from(request.body.get('assertion').split('.')[1], 'base64url').toString());
      assert.equal(claims.scope, 'https://www.googleapis.com/auth/firebase.messaging');
      return Response.json({ access_token: 'access', expires_in: 3600 });
    }
    deliveries++;
    assert.equal(request.headers.Authorization, 'Bearer access');
    assert.equal(JSON.parse(request.body).message.token, token);
    return Response.json({ error: { details: [{ errorCode: 'UNREGISTERED' }] } }, { status: 404 });
  }, () => 1000);
  await assert.rejects(() => send(device, job), { statusCode: 410 });
  await assert.rejects(() => send(device, job), { statusCode: 410 });
  assert.equal(oauthCalls, 1);
  assert.equal(deliveries, 2);
});
