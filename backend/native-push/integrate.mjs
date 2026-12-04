import { readFile, writeFile, mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

function change(source, before, after) {
  const first = source.indexOf(before);
  if (first < 0 || source.indexOf(before, first + before.length) >= 0) {
    throw new Error('Support source has changed. Review the integration before deploying.');
  }
  return source.slice(0, first) + after + source.slice(first + before.length);
}

export function prepareCore(source) {
  let core = "import { parseRegistration } from './firebase.mjs';\n" + source.replaceAll('\r\n', '\n');
  core = change(core, "cookieName='wf_session'", "nativePush=null,cookieName='wf_session'");
  const send = 'await webpush.sendNotification(sub.subscription,';
  core = change(core, send,
    `if(sub.subscription?.transport==='fcm'){if(!nativePush)throw new Error('FCM is unavailable');await nativePush(sub.subscription,job);}else ${send}`);
  core = change(core, "   if(path==='/push'&&method==='POST'){", `   if(path==='/native-push'&&method==='POST'){
    check(nativePush,503,'Android notifications are being configured.');
    await limit('native-push:'+a.sessionHash,30);
    const registration=parseRegistration(await json(req));
    check(registration,400,'Invalid Android push registration.');
    const endpoint='fcm:'+hash(registration.token+':'+registration.binding);
    await result(table('subscriptions').upsert({endpoint,subscription:registration,session_hash:a.sessionHash,created_at:clock()}));
    // Removing previous bindings also removes their queued jobs via the existing foreign key.
    await result(table('subscriptions').delete().neq('endpoint',endpoint).contains('subscription',{transport:'fcm',token:registration.token}));
    await result(table('subscriptions').delete().eq('session_hash',a.sessionHash).neq('endpoint',endpoint)
      .contains('subscription',{transport:'fcm',binding:registration.binding}));
    return reply({ok:true});
   }
   if(path==='/native-push/test'&&method==='POST'){
    check(nativePush,503,'Android notifications are being configured.');
    await limit('native-push-test:'+a.sessionHash,5);
    const registration=parseRegistration(await json(req));
    check(registration,400,'Invalid Android push registration.');
    const endpoint='fcm:'+hash(registration.token+':'+registration.binding);
    const subscription=await one('subscriptions','endpoint',endpoint);
    check(subscription?.session_hash===a.sessionHash,400,'Enable notifications on this device first.');
    await put('push_jobs',[{endpoint,kind:'test',payload:{},next_at:clock(),expires_at:clock()+60000}]);
    waitUntil(worker(config,true));
    return reply({ok:true});
   }
   if(path==='/push'&&method==='POST'){`);
  return change(core, 'sub=>endpoint===undefined||sub.endpoint===endpoint',
    "sub=>sub.subscription?.transport!=='fcm'&&(endpoint===undefined||sub.endpoint===endpoint)");
}

export function prepareEntry(source) {
  const text = "import { firebaseFromEnvironment } from './firebase.mjs';\n" + source.replaceAll('\r\n', '\n');
  return change(text, 'createHandler({db,webpush,supabaseUrl:',
    "createHandler({db,webpush,nativePush:firebaseFromEnvironment(Deno.env.get('WINGFACTOR_FIREBASE_SERVICE_ACCOUNT')),supabaseUrl:");
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [src, dst] = process.argv.slice(2);
  if (!src || !dst || resolve(src) === resolve(dst)) {
    throw new Error('Usage: node integrate.mjs <existing-support-function> <output-directory>');
  }
  const [core, index, firebase] = await Promise.all([
    readFile(resolve(src, 'core.js'), 'utf8'),
    readFile(resolve(src, 'index.ts'), 'utf8'),
    readFile(new URL('./firebase.mjs', import.meta.url), 'utf8')
  ]);
  await mkdir(dst, { recursive: true });
  await Promise.all([
    writeFile(resolve(dst, 'core.js'), prepareCore(core)),
    writeFile(resolve(dst, 'index.ts'), prepareEntry(index)),
    writeFile(resolve(dst, 'firebase.mjs'), firebase)
  ]);
}
