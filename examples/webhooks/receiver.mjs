import { createHmac, timingSafeEqual } from 'node:crypto';
import { createServer } from 'node:http';
import { pathToFileURL } from 'node:url';

export function verify(timestamp, signature, raw, secret, now = Date.now() / 1000) {
  if (!secret || !/^[0-9]+$/.test(timestamp) || !/^[a-f0-9]{64}$/.test(signature) || Math.abs(now - Number(timestamp)) > 300) return false;
  const expected = createHmac('sha256', secret).update(timestamp + '.').update(raw).digest();
  return timingSafeEqual(Buffer.from(signature, 'hex'), expected);
}
export function handler(secret) {
  if (!secret) throw new Error('Set HCSYNC_WEBHOOK_SECRET');
  return async (req, res) => {
    if (req.method !== 'POST' || req.url !== '/hcsync') { res.writeHead(404).end(); return; }
    const chunks = []; let size = 0;
    for await (const chunk of req) {
      size += chunk.length;
      if (size > 1_000_000) { res.writeHead(413).end(); return; }
      chunks.push(chunk);
    }
    const raw = Buffer.concat(chunks);
    if (!verify(req.headers['x-hcsync-timestamp'] || '', req.headers['x-hcsync-signature'] || '', raw, secret)) { res.writeHead(401).end(); return; }
    try { JSON.parse(raw.toString('utf8')); } catch { res.writeHead(400).end(); return; }
    // Durably enqueue here before acknowledging in production; dedupe event.id.
    res.writeHead(204).end();
  };
}
export const receiver = secret => createServer(handler(secret));
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) receiver(process.env.HCSYNC_WEBHOOK_SECRET).listen(3000, '127.0.0.1');
