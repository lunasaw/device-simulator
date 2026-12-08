#!/usr/bin/env node
// Only for a dedicated, ephemeral Linux loopback lab. Browser owns every mutation.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import { performance } from 'node:perf_hooks';

const main = 'http://127.0.0.1:18090';
const peers = [18081, 18082, 18083, 18084];
const out = resolve(process.env.SIP_BROWSER_ARTIFACTS || 'artifacts/browser-20k');
const pilot = process.env.SIP_BROWSER_20K === 'pilot';
const count = pilot ? 8 : 20000;
const rate = pilot ? 8 : 500;
const firstHold = pilot ? 20 : 1800;
const secondHold = 20;
const perShard = count / peers.length;
const startConfig = hold => ({ gb: String(count), onvif: '0', rate: String(rate), steady: String(hold + 30) });
const shardIds = Array.from({ length: count }, (_, i) => i + 1).reduce((rows, n) => {
  rows[n % peers.length].push('3402000000132' + String(n).padStart(7, '0'));
  return rows;
}, peers.map(() => []));
const digest = rows => createHash('sha256').update(rows.map(id => id + '\n').join('')).digest('hex');
const expected = shardIds.map(digest);
const text = n => new Intl.NumberFormat('zh-CN').format(n);
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const emit = (phase, data = {}) => console.log(JSON.stringify({ phase, utc: new Date().toISOString(), ...data }));

async function json(url) {
  const response = await fetch(url, { signal: AbortSignal.timeout(3500), redirect: 'error', cache: 'no-store' });
  assert.ok(response.ok, url + ' HTTP ' + response.status);
  return response.json();
}
const status = () => json(main + '/api/status');
const peerState = () => Promise.all(peers.map(port => json(`http://127.0.0.1:${port}/api/evidence`)));
function exactShards(rows) {
  assert.equal(rows.length, peers.length);
  for (const [shard, row] of rows.entries()) {
    assert.equal(row.protocol, 'GB28181', 'unexpected independent peer protocol');
    assert.equal(row.online, perShard, 'shard ' + shard + ' online (independent heartbeat freshness window)');
    assert.equal(row.activeRegistrations, perShard, 'shard ' + shard + ' active REGISTER');
    assert.equal(row.onlineIdsSha256, expected[shard], 'shard ' + shard + ' exact fresh ID set');
  }
}
function zeroShards(rows) {
  assert.equal(rows.length, peers.length);
  for (const [shard, row] of rows.entries()) {
    assert.equal(row.online, 0, 'peer ' + shard + ' online');
    assert.equal(row.activeRegistrations, 0, 'peer ' + shard + ' active registrations');
    assert.equal(row.onlineIdsSha256, digest([]), 'peer ' + shard + ' empty set digest');
  }
}
async function until(read, expected, label, timeout) {
  const end = performance.now() + timeout;
  let last;
  do {
    last = await read();
    if (expected(last)) return last;
    await sleep(250);
  } while (performance.now() < end);
  throw new Error(label + ': ' + JSON.stringify(last));
}

async function run() {
  assert.ok(process.env.SIP_BROWSER_20K === 'formal' || pilot,
    'Set SIP_BROWSER_20K=formal (or pilot) only on a dedicated idle ephemeral runner. No requests sent.');
  let phase = 'preflight', browser, page, ownedRun;
  const pageErrors = [], postRequests = [];
  try {
    await mkdir(out, { recursive: true });
    const before = await status();
    assert.equal(before.state, 'IDLE', 'refusing to mutate a non-fresh lab');
    zeroShards(await peerState());
    const { chromium } = await import('playwright');
    browser = await chromium.launch(process.env.SIP_CHROMIUM_PATH ? { executablePath: process.env.SIP_CHROMIUM_PATH } : {});
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 920 }, serviceWorkers: 'block' });
    page = await ctx.newPage();
    page.setDefaultTimeout(15000);
    page.on('pageerror', error => pageErrors.push(error.message));
    let allowedInit;
    const click = id => page.locator('#' + id).click();
    const fill = (id, value) => page.locator('#' + id).fill(String(value));
    const isDisabled = id => page.locator('#' + id).isDisabled();
    const exact = (id, value, timeout = 15000) =>
      page.waitForFunction(([id, value]) => document.getElementById(id)?.textContent === value, [id, String(value)], { timeout });
    await page.route('**/*', route => {
      const r = route.request(), u = new URL(r.url());
      if (u.origin === main && r.method() === 'GET') return route.continue();
      if (u.origin === main && r.method() === 'POST' && !r.postData()) {
        postRequests.push(u.pathname + u.search);
        if (u.pathname === '/api/init' && allowedInit &&
            [...u.searchParams].length === 4 && Object.entries(allowedInit).every(([k, v]) => u.searchParams.get(k) === v)) return route.continue();
        if (['/api/start', '/api/stop'].includes(u.pathname) && !u.search) return route.continue();
      }
      pageErrors.push('blocked ' + r.method() + ' ' + u.pathname);
      return route.abort();
    });
    async function act(id, pathname) {
      const [response] = await Promise.all([
        page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === pathname),
        click(id),
      ]);
      const body = await response.json();
      assert.equal(response.status(), 202, pathname + ': ' + JSON.stringify(body));
      return body;
    }
    async function destroyed(runId, prior) {
      const clean = await until(status, s => s.runId === runId && s.state === 'DESTROYED',
        'wait for the browser-owned run to be destroyed', 120000);
      for (const name of ['allocated', 'inFlight', 'remoteUnconfirmed'])
        assert.equal(clean[name], 0, 'local ' + name);
      assert.equal(clean.released, count);
      assert.equal(clean.localCleanup, 'COMPLETE');
      assert.equal(clean.remoteCleanup, 'NO_PENDING_ACK');
      const wire = await peerState();
      zeroShards(wire);
      if (prior) for (const [i, row] of wire.entries())
        assert.ok(row.unregisterAccepted - prior[i].unregisterAccepted >= perShard, 'wire unregister ACKs, shard ' + i);
      return { status: clean, shards: wire };
    }

    phase = 'invalid-controls';
    assert.ok((await page.goto(main + '/'))?.ok());
    await exact('connectivity', '状态已同步');
    await exact('state-label', '待初始化');
    assert.ok(await isDisabled('start'), 'start before initialization');
    assert.ok(await isDisabled('stop'), 'stop before initialization');
    await page.locator('#mode-ratio').check();
    await fill('gb-weight', 0);
    await fill('onvif-weight', 0);
    await exact('gb-preview', '—');
    await click('init');
    await exact('action-error', '请填写有效的整数路数、权重、速率和时长。');
    await page.locator('#mode-count').check();
    await fill('rate', 1001);
    assert.equal(await page.locator('#rate').evaluate(el => el.validity.rangeOverflow), true);
    await click('init');
    assert.equal(postRequests.length, 0, 'invalid controls attempted a mutation');
    assert.equal((await status()).state, 'IDLE');
    zeroShards(await peerState());
    emit(phase, { invalidPostCount: 0, startBeforeInit: 'disabled', stopBeforeInit: 'disabled' });

    const seen = new Set();
    for (const [cycle, hold] of [[1, firstHold], [2, secondHold]]) {
      phase = `cycle-${cycle}/init`;
      if (cycle === 1) {
        await page.locator('#mode-count').check();
        await fill('gb', count);
        await fill('onvif', 0);
      } else {
        await page.locator('#mode-ratio').check();
        await fill('total', count);
        await fill('gb-weight', 1);
        await fill('onvif-weight', 0);
      }
      await fill('rate', rate);
      await fill('steady', hold + 30);
      await exact('gb-preview', text(count));
      await exact('onvif-preview', '0');
      assert.ok(await isDisabled('start'));
      const prior = await peerState();
      zeroShards(prior);
      allowedInit = startConfig(hold);
      const init = await act('init', '/api/init');
      allowedInit = undefined;
      assert.ok(init.runId && !seen.has(init.runId), 'run ID missing or reused');
      ownedRun = init.runId;
      seen.add(ownedRun);
      await exact('state-label', '就绪', 30000);
      await exact('run-id', ownedRun);
      await exact('metric-initialized', text(count));
      await exact('metric-registered', '0');
      assert.ok(await isDisabled('init'), 'reinitialize while ready is available');
      zeroShards(await peerState());
      emit(phase, { cycle, runId: ownedRun, count, peerOnline: 0 });
      await page.screenshot({ path: resolve(out, `cycle-${cycle}-ready.png`) });

      phase = `cycle-${cycle}/register`;
      await act('start', '/api/start');
      await exact('state-label', '稳态维持', Math.ceil(count / rate + 45) * 1000);
      await exact('metric-registered', text(count));
      const firstPeers = await until(peerState, rows => rows.every((row, i) =>
        row.online === perShard && row.activeRegistrations === perShard && row.onlineIdsSha256 === expected[i]),
        'online identity set never stabilized', 20000);
      exactShards(firstPeers);
      for (const [i, row] of firstPeers.entries()) {
        assert.ok(row.registerAccepted - prior[i].registerAccepted >= perShard, 'accepted REGISTER, shard ' + i);
        assert.ok(row.heartbeatAccepted - prior[i].heartbeatAccepted >= perShard, 'accepted heartbeat, shard ' + i);
      }
      const first = performance.now();
      let lastSample = first, sample = 0, wire = firstPeers;
      while (true) {
        phase = `cycle-${cycle}/steady`;
        const s = await status();
        assert.equal(s.runId, ownedRun);
        assert.equal(s.state, 'STEADY');
        assert.equal(s.failed, 0);
        assert.equal(s.registered, count);
        wire = await peerState();
        exactShards(wire);
        const now = performance.now();
        assert.ok(now - lastSample < 10000, 'steady observation gap exceeded 10s');
        lastSample = now;
        emit('steady', { cycle, runId: ownedRun, sample, durationMs: Math.floor(now - first), status: s, shards: wire });
        if (sample === 0) {
          phase = `cycle-${cycle}/refresh`;
          assert.ok((await page.reload())?.ok());
          await exact('connectivity', '状态已同步');
          await exact('state-label', '稳态维持');
          await exact('run-id', ownedRun);
          await exact('metric-initialized', text(count));
          await exact('metric-registered', text(count));
          await exact('metric-failed', '0');
          assert.ok(await isDisabled('init'));
          assert.ok(await isDisabled('start'));
          assert.ok(!(await isDisabled('stop')));
          await page.screenshot({ path: resolve(out, `cycle-${cycle}-steady-refresh.png`) });
          emit('refresh', { cycle, runId: ownedRun, browserRegistered: count });
        }
        if (now - first >= hold * 1000) break;
        sample++;
        await sleep(Math.max(0, first + sample * 5000 - performance.now()));
      }
      for (const [i, row] of wire.entries()) {
        assert.ok(row.heartbeatAccepted - firstPeers[i].heartbeatAccepted >= perShard, 'fresh wire heartbeats over hold, shard ' + i);
        assert.equal(row.expired, prior[i].expired, 'SIP registration expiry, shard ' + i);
      }
      await exact('metric-observed', text(count));
      phase = `cycle-${cycle}/destroy`;
      await act('stop', '/api/stop');
      const clean = await destroyed(ownedRun, prior);
      await exact('state-label', '已销毁');
      for (const [id, value] of Object.entries({ 'metric-released': text(count), 'metric-allocated': '0',
        'metric-inFlight': '0', 'metric-remoteUnconfirmed': '0', localCleanup: '已完成', remoteCleanup: '无待确认' }))
        await exact(id, value);
      assert.ok(!(await isDisabled('init')));
      assert.ok(await isDisabled('start'));
      assert.ok(await isDisabled('stop'));
      await page.screenshot({ path: resolve(out, `cycle-${cycle}-destroyed.png`) });
      emit('destroyed', { cycle, runId: ownedRun, ...clean });
      ownedRun = undefined;
    }
    assert.deepEqual(postRequests.map(path => path.split('?')[0]), [
      '/api/init', '/api/start', '/api/stop', '/api/init', '/api/start', '/api/stop',
    ]);
    assert.deepEqual(pageErrors, []);
    emit('pass', { profile: pilot ? 'pilot' : 'formal', count, holdsSeconds: [firstHold, secondHold], mutations: postRequests,
      scope: 'browser count + ratio, real four-peer GB REGISTER/heartbeat/unregister, reload and validation; no ONVIF/media/perturbation claim' });
  } catch (error) {
    const s = await status().catch(e => ({ unavailable: e.message }));
    const shards = await peerState().catch(e => ({ unavailable: e.message }));
    emit('failure', { failedAt: phase, reason: error.stack, status: s, shards, pageErrors });
    if (page && ownedRun && s.runId === ownedRun && ['INITIALIZING', 'READY', 'RAMPING', 'STEADY', 'DRAINING', 'DESTROYING'].includes(s.state)) {
      try {
        if (!['DRAINING', 'DESTROYING'].includes(s.state)) await page.locator('#stop:enabled').click({ timeout: 3000 });
        const clean = await until(status, x => x.runId === ownedRun && x.state === 'DESTROYED', 'failure cleanup', 120000);
        assert.equal(clean.remoteUnconfirmed, 0);
        zeroShards(await peerState());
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
run().catch(error => {
  emit('failure', { failedAt: 'guard', reason: error.message });
  process.exitCode = 1;
});
