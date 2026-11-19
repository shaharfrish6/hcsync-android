import { createHmac } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';

export function signFixture(raw, secret, timestamp = String(Math.floor(Date.now() / 1000))) {
  if (!secret) throw new Error('Set HCSYNC_WEBHOOK_SECRET');
  return { 'content-type': 'application/json', 'x-hcsync-timestamp': timestamp,
    'x-hcsync-signature': createHmac('sha256', secret).update(timestamp + '.').update(raw).digest('hex') };
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const raw = await readFile(new URL('./fixture.json', import.meta.url));
    const response = await fetch(process.argv[2] || 'http://127.0.0.1:3000/hcsync', {
      method: 'POST', headers: signFixture(raw, process.env.HCSYNC_WEBHOOK_SECRET), body: raw, redirect: 'error'
    });
    if (!response.ok) throw new Error(`Receiver rejected fixture: HTTP ${response.status}`);
    console.log(`Fixture accepted: HTTP ${response.status}`);
  } catch (error) { console.error(error.message); process.exitCode = 1; }
}
