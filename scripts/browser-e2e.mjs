#!/usr/bin/env node
// Dedicated idle Compose lab only. Two GB devices per cycle; never use alongside another run.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';

const base = 'http://127.0.0.1:18090';
const peerBase = 'http://127.0.0.1:18081';
const out = resolve(process.env.SIP_BROWSER_ARTIFACTS || 'artifacts/browser-e2e');
const smokeQuery = { gb: '2', onvif: '0', rate: '2', steady: '60' };
const expectedIds = createHash('sha256').update('34020000001320000001\n34020000001320000002\n').digest('hex');
const emit = (phase, evidence) => console.log(JSON.stringify({ phase, ...evidence }));
const sleep = ms => new Promise(r => setTimeout(r, ms));

async function json(url) {
  const r = await fetch(url, { signal: AbortSignal.timeout(2000), redirect: 'error', cache: 'no-store' });
  assert.ok(r.ok, `GET ${url}: HTTP ${r.status}`);
  return r.json();
}
const status = () => json(base + '/api/status');
const peer = () => json(peerBase + '/api/evidence');
function noPeerDevices(p) {
  assert.equal(p.online, 0, 'independent peer confirms zero online');
  assert.equal(p.activeRegistrations, 0, 'independent peer confirms zero active registrations');
}
async function until(read, check, reason, timeout = 20000) {
  const end = Date.now() + timeout;
  let last;
  do {
    last = await read();
    if (check(last)) return last;
    await sleep(150);
  } while (Date.now() < end);
  throw new Error(reason + ': ' + JSON.stringify(last));
}

async function main() {
  assert.ok(process.env.SIP_BROWSER_E2E === '1',
    'Set SIP_BROWSER_E2E=1 only for a dedicated idle Compose lab. No network request was sent.');
  let phase = 'preflight', browser, page, ownedRun;
  const pageErrors = [];
  try {
    const before = await until(() => status().catch(e => ({ unavailable: e.message })), s => !s.unavailable, 'API startup', 30000);
    assert.ok(before.state === 'IDLE' || (before.state === 'DESTROYED'
      && before.gb === 2 && before.onvif === 0 && before.remoteUnconfirmed === 0),
      'refusing to mutate busy, failed, or non-smoke lab: ' + JSON.stringify(before));
    noPeerDevices(await peer());

    phase = 'launch';
    const { chromium } = await import('playwright');
    browser = await chromium.launch(process.env.SIP_CHROMIUM_PATH ? { executablePath: process.env.SIP_CHROMIUM_PATH } : {});
    page = await browser.newPage({ viewport: { width: 390, height: 844 } });
    page.setDefaultTimeout(15000);
    page.on('pageerror', e => pageErrors.push(e.message));
    // Real requests: allow only the local simulator origin, with no responses mocked.
    await page.route('**/*', route => {
      const req = route.request(), url = new URL(req.url());
      if (url.origin !== base) return route.abort();
      if (req.method() === 'GET') return route.continue();
      if (req.method() === 'POST') {
        if (url.pathname === '/api/init' && [...url.searchParams].length === 4
          && Object.entries(smokeQuery).every(([k, v]) => url.searchParams.get(k) === v)) return route.continue();
        if (['/api/start', '/api/stop'].includes(url.pathname) && !url.search) return route.continue();
      }
      pageErrors.push('blocked non-smoke request: ' + req.method() + ' ' + url.pathname);
      return route.abort();
    });
    await mkdir(out, { recursive: true });
    const button = name => page.getByRole('button', { name, exact: true });
    const exact = (id, text) => page.waitForFunction(([i, t]) => document.getElementById(i)?.textContent === t, [id, text]);
    const fill = (id, value) => page.locator('#' + id).fill(value);
    async function act(name, path) {
      const [r] = await Promise.all([
        page.waitForResponse(x => x.request().method() === 'POST' && new URL(x.url()).pathname === path),
        button(name).click(),
      ]);
      const body = await r.json();
      assert.equal(r.status(), 202, path + ': ' + JSON.stringify(body));
      return { body, query: Object.fromEntries(new URL(r.url()).searchParams) };
    }

    phase = 'render';
    assert.ok((await page.goto(base + '/'))?.ok(), 'candidate HTML cannot load');
    assert.equal(await page.title(), 'Device Simulator');
    await page.getByRole('tab', { name: '模拟器基线' }).click();
    await page.getByRole('heading', { name: '配置设备规模' }).waitFor();
    await exact('connectivity', '状态已同步');
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), '390px view overflows');

    const runIds = new Set();
    for (const mode of ['quantity', 'ratio']) {
      phase = mode + '/configuration';
      assert.ok(await button('启动压测').isDisabled());
      if (mode === 'quantity') {
        await page.locator('#mode-count').check();
        await fill('gb', '2');
        await fill('onvif', '0');
      } else {
        await page.locator('#mode-ratio').check();
        await fill('total', '3');
        await fill('gb-weight', '1');
        await fill('onvif-weight', '1');
        await exact('gb-preview', '2'); // Deterministic GB tie.
        await exact('onvif-preview', '1');
        await fill('total', '2');
        await fill('onvif-weight', '0');
      }
      await exact('gb-preview', '2');
      await exact('onvif-preview', '0');
      await fill('rate', '2');
      await fill('steady', '60');
      const prior = await peer();
      noPeerDevices(prior);

      phase = mode + '/initialize';
      const init = await act('初始化设备', '/api/init');
      ownedRun = init.body.runId;
      assert.ok(ownedRun, 'missing run ID after initialize');
      assert.ok(!runIds.has(ownedRun), 'reinitialization reused an old run ID');
      runIds.add(ownedRun);
      assert.deepEqual(init.query, smokeQuery);
      await exact('state-label', '就绪');
      await exact('metric-initialized', '2');
      await exact('metric-registered', '0');
      noPeerDevices(await peer());
      emit(phase, { runId: ownedRun, peerOnline: 0 });

      phase = mode + '/registration';
      await act('启动压测', '/api/start');
      await exact('state-label', '稳态维持');
      await exact('metric-registered', '2');
      await exact('metric-failed', '0');
      const running = await until(peer, p => p.online === 2 && p.activeRegistrations === 2
        && p.registerAccepted - prior.registerAccepted >= 2
        && p.heartbeatAccepted - prior.heartbeatAccepted >= 2, 'independent REGISTER and heartbeat evidence');
      assert.equal(running.onlineIdsSha256, expectedIds, 'wrong peer device identities');
      assert.equal((await status()).runId, ownedRun);
      emit(phase, { runId: ownedRun, peerOnline: running.online,
        registrations: running.registerAccepted - prior.registerAccepted, heartbeats: running.heartbeatAccepted - prior.heartbeatAccepted });
      await page.screenshot({ path: resolve(out, mode + '-steady.png'), fullPage: true });

      phase = mode + '/cleanup';
      await act('停止并销毁', '/api/stop');
      await exact('state-label', '已销毁');
      for (const [field, text] of Object.entries({ 'metric-released': '2', 'metric-remoteUnconfirmed': '0',
        'metric-allocated': '0', 'metric-inFlight': '0', localCleanup: '已完成', remoteCleanup: '无待确认' })) {
        await exact(field, text);
      }
      const s = await status(), stopped = await peer();
      assert.equal(s.runId, ownedRun);
      assert.equal(s.localCleanup, 'COMPLETE');
      assert.equal(s.remoteCleanup, 'NO_PENDING_ACK');
      noPeerDevices(stopped);
      const unregisters = stopped.unregisterAccepted - prior.unregisterAccepted;
      assert.ok(unregisters >= 2, 'independent peer has no two accepted unregisters');
      emit(phase, { runId: ownedRun, peerOnline: stopped.online, unregisters, released: s.released });
      await page.screenshot({ path: resolve(out, mode + '-destroyed.png'), fullPage: true });
      ownedRun = undefined;
    }
    phase = 'browser-errors';
    assert.deepEqual(pageErrors, []);
    emit('pass', { scope: 'two browser lifecycle cycles, 2 real GB devices each; no ONVIF or capacity claim', screenshots: out });
  } catch (e) {
    const s = await status().catch(e => ({ unavailable: e.message }));
    const p = await peer().catch(e => ({ unavailable: e.message }));
    emit('failure', { failedAt: phase, reason: e.message, status: s, peer: p, pageErrors });
    if (page && ownedRun && s.runId === ownedRun && ['INITIALIZING', 'READY', 'RAMPING', 'STEADY'].includes(s.state)) {
      try {
        await page.locator('#stop:enabled').click({ timeout: 3000 });
        const cleaned = await until(status, x => x.runId === ownedRun && x.state === 'DESTROYED', 'owned-run cleanup');
        assert.equal(cleaned.remoteUnconfirmed, 0);
        noPeerDevices(await peer());
        emit('failure-cleanup-confirmed', { runId: ownedRun });
      } catch (cleanup) {
        emit('failure-cleanup-unconfirmed', { runId: ownedRun, reason: cleanup.message });
      }
    }
    process.exitCode = 1;
  } finally {
    await browser?.close();
  }
}

main().catch(e => {
  emit('failure', { failedAt: 'guard', reason: e.message });
  process.exitCode = 1;
});
