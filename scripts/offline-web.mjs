#!/usr/bin/env node
// Serve only the just-built SPA to isolated browser contexts. No control-plane proxy and no live suite.
import { createServer } from 'node:http';
import { readFile, realpath } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { extname, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const web = fileURLToPath(new URL('../web/', import.meta.url));
const built = await realpath(resolve(web, 'dist'));
await readFile(resolve(built, 'index.html'));
const browserPath = [
  process.env.PLAYWRIGHT_CHROMIUM_PATH,
  '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser',
].find((file) => file && existsSync(file));
const contentTypes = {
  '.css': 'text/css', '.html': 'text/html', '.js': 'application/javascript', '.svg': 'image/svg+xml',
  '.png': 'image/png', '.ico': 'image/x-icon', '.woff2': 'font/woff2', '.json': 'application/json',
};
let unexpected = 0;
const server = createServer(async (request, response) => {
  try {
    const pathname = decodeURIComponent(new URL(request.url, 'http://127.0.0.1').pathname);
    if (!['GET', 'HEAD'].includes(request.method) || /^\/(?:sim|manual|api)(?:\/|$)/i.test(pathname)) {
      unexpected++;
      response.writeHead(403).end();
      return;
    }
    const asset = extname(pathname) ? '.' + pathname : 'index.html';
    const file = await realpath(resolve(built, asset));
    if (!file.startsWith(built + sep)) throw new Error('Outside build');
    const data = await readFile(file);
    response.writeHead(200, {
      'Content-Type': contentTypes[extname(file)] ?? 'application/octet-stream',
      'Content-Security-Policy': "connect-src 'self'; frame-src 'self'; media-src 'self' blob: data:",
      'Cache-Control': 'no-store',
    });
    response.end(data);
  } catch {
    response.writeHead(404).end();
  }
});
server.listen(0, '127.0.0.1');
await once(server, 'listening');
const selected = ['tests/e2e/ds2-vben.spec.ts'];
try {
  const child = spawn(process.execPath, [resolve(web, 'node_modules/@playwright/test/cli.js'),
    'test', ...selected, '--workers=1', '--retries=0'], {
    cwd: web, stdio: 'inherit', env: {
      ...process.env,
      DS_WEB_BASE_URL: 'http://127.0.0.1:' + server.address().port,
      ...(browserPath ? { PLAYWRIGHT_CHROMIUM_PATH: browserPath } : {}),
    },
  });
  const [code] = await once(child, 'exit');
  if (unexpected) console.error('Unexpected control-plane requests blocked:', unexpected);
  process.exitCode = unexpected ? 1 : (code ?? 1);
} finally {
  server.close();
  server.closeAllConnections();
}
