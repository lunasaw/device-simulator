#!/usr/bin/env node
// Drive the packaged console against private loopback SIP and RTP peers.
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { randomUUID } from 'node:crypto';
import udp from 'node:dgram';
import fs from 'node:fs';
import net from 'node:net';
import assert from 'node:assert/strict';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL, fileURLToPath } from 'node:url';
const { chromium } = await import(
  process.env.NATIVE_PLAYWRIGHT_MODULE
    ? pathToFileURL(process.env.NATIVE_PLAYWRIGHT_MODULE).href
    : 'playwright'
);
const scratch = fs.mkdtempSync(join(tmpdir(), 'gb-browser-'));
const jar = fileURLToPath(new URL('../target/device-simulator-0.1.0-SNAPSHOT.jar', import.meta.url));
const out = process.env.SINGLE_UI_DIR ? resolve(process.env.SINGLE_UI_DIR) : null;
if (out) fs.mkdirSync(out, { recursive: true });
process.chdir(scratch);
const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
const host = '127.0.0.1',
  dev = '34020000001320000001',
  chan = '34020000001310000001',
  up = '34020000002000000001';
let java,
  browser,
  who,
  currentCall,
  calls = 0,
  inviteAcks = 0,
  byeOk = 0,
  mediaN = 0,
  regN = 0,
  logoutN = 0,
  positionN = 0,
  denyRenewal = false;
const sockets = [],
  errors = [];
const bind = async () => {
  const s = udp.createSocket('udp4');
  sockets.push(s);
  s.bind(0, host);
  await once(s, 'listening');
  return s;
};
const until = async (predicate, text, limit = 5000) => {
  let start = Date.now();
  while (!predicate()) {
    if (Date.now() - start > limit) throw Error('Timeout ' + text);
    await sleep(30);
  }
};
function header(wire, k) {
  const v = wire.split('\r\n').find((l) => l.toLowerCase().startsWith(k.toLowerCase() + ':'));
  if (!v) throw Error('no ' + k);
  return v.slice(v.indexOf(':') + 1).trim();
}
async function run() {
  const control = net.createServer();
  control.listen(0, host);
  await once(control, 'listening');
  const port = control.address().port;
  const reg = await bind(),
    cmd = await bind(),
    media = await bind(),
    tmp = await bind();
  const command = cmd.address().port,
    sender = tmp.address().port,
    receiver = media.address().port;
  control.close();
  tmp.close();
  sockets.pop();
  reg.on('message', (bytes, remote) => {
    const w = bytes.toString(),
      method = w.split(' ')[0],
      expires = method === 'REGISTER' ? header(w, 'Expires') : null;
    let status = '200 OK';
    if (method === 'REGISTER') {
      who = remote.port;
      if (expires === '0') logoutN++;
      else {
        regN++;
        if (denyRenewal) {
          status = '503 Service Unavailable';
          denyRenewal = false;
        }
      }
    }
    if (method === 'MESSAGE' && w.includes('MobilePosition')) positionN++;
    const reply = [
      'SIP/2.0 ' + status,
      'Via: ' + header(w, 'Via'),
      'From: ' + header(w, 'From'),
      'To: ' + header(w, 'To') + ';tag=synthetic',
      'Call-ID: ' + header(w, 'Call-ID'),
      'CSeq: ' + header(w, 'CSeq'),
      ...(expires === null ? [] : ['Expires: ' + expires]),
      'Content-Length: 0',
      '',
      '',
    ].join('\r\n');
    console.log(
      'SIP peer',
      method,
      expires ?? (w.includes('MobilePosition') ? 'MobilePosition' : 'Keepalive'),
      status,
    );
    reg.send(reply, remote.port, host);
  });
  function signal(method) {
    const data =
      method === 'INVITE'
        ? [
            'v=0',
            'o=' + up + ' 0 0 IN IP4 ' + host,
            's=Play',
            'c=IN IP4 ' + host,
            't=0 0',
            'm=video ' + receiver + ' RTP/AVP 96',
            'a=recvonly',
            'a=rtpmap:96 PS/90000',
            'y=0010000001',
            '',
          ].join('\r\n')
        : '';
    const to = 'sip:' + chan + '@' + host + ':' + who;
    const wire = [
      method + ' ' + to + ' SIP/2.0',
      'Via: SIP/2.0/UDP ' + host + ':' + command + ';branch=z9hG4bK-' + randomUUID() + ';rport',
      'From: <sip:' + up + '@' + host + ':' + command + '>;tag=peer-' + calls,
      'To: <' + to + '>' + (currentCall.tag ? ';tag=' + currentCall.tag : ''),
      'Call-ID: ' + currentCall.id,
      'CSeq: ' + (method === 'BYE' ? 2 : 1) + ' ' + method,
      'Contact: <sip:' + up + '@' + host + ':' + command + '>',
      'Max-Forwards: 70',
      ...(data ? ['Subject: ' + chan + ':10000001,' + up + ':0', 'Content-Type: application/sdp'] : []),
      'Content-Length: ' + Buffer.byteLength(data),
      '',
      data,
    ].join('\r\n');
    cmd.send(wire, who, host);
  }
  cmd.on('message', (bytes, remote) => {
    const w = bytes.toString(),
      code = Number(w.split(' ')[1]),
      cseq = header(w, 'CSeq');
    console.log('signal', code, cseq);
    assert.equal(header(w, 'Call-ID'), currentCall.id);
    assert.equal(remote.port, who);
    if (code === 200 && cseq === '1 INVITE') {
      currentCall.tag = header(w, 'To').split(';tag=')[1];
      signal('ACK');
      inviteAcks++;
    }
    if (code === 200 && cseq === '2 BYE') byeOk++;
  });
  media.on('message', (data, r) => {
    assert.equal(r.port, sender);
    assert.equal(data[0], 128);
    assert.equal(data[1] & 127, 96);
    assert.equal(data.readUInt32BE(8), 10000001);
    mediaN++;
  });
  const invite = async () => {
    calls++;
    currentCall = { id: 'call-' + calls + '@localhost' };
    const before = mediaN;
    signal('INVITE');
    await until(() => mediaN > before + 6, 'RTP after ACK');
    assert.equal(inviteAcks, calls);
  };
  const stop = async () => {
    const prev = byeOk;
    signal('BYE');
    await until(() => byeOk > prev, 'BYE');
    await silent();
  };
  const silent = async () => {
    await sleep(100);
    const n = mediaN;
    await sleep(550);
    assert.equal(mediaN, n, 'RTP should have stopped');
  };
  fs.writeFileSync(
    'test-sip.properties',
    [
      'host=' + host,
      'port=' + reg.address().port,
      'commandPort=' + command,
      'serverId=' + up,
      'deviceId=' + dev,
      'password=' + randomUUID(),
      'revision=1',
      '',
    ].join('\n'),
    { mode: 0o600 },
  );
  const log = fs.openSync('console.log', 'w');
  java = spawn('java', ['-cp', jar, 'io.github.lunasaw.devicesimulator.web.Main'], {
    stdio: ['ignore', log, log],
    env: {
      HOME: process.env.HOME,
      PATH: process.env.PATH,
      DS_STATE_DIR: process.cwd() + '/state',
      DS_HTTP_PORT: String(port),
      DEVICE_SIMULATOR_SIP_CONFIG_FILE: process.cwd() + '/test-sip.properties',
      DEVICE_SIMULATOR_RTP_RECEIVER_MIN: String(receiver),
      DEVICE_SIMULATOR_RTP_SOURCE_PORT: String(sender),
    },
  });
  fs.closeSync(log);
  const origin = 'http://' + host + ':' + port;
  browser = await chromium.launch({
    executablePath: process.env.SIP_CHROMIUM_PATH,
    headless: true,
    chromiumSandbox: true,
  });
  console.log('Chrome', browser.version());
  for (let i = 0; i < 60; i++) {
    if (java.exitCode !== null) throw Error('JAR exited ' + java.exitCode);
    try {
      if ((await fetch(origin)).ok) break;
    } catch {}
    await sleep(120);
  }
  for (const [view, width, height] of [
    ['desktop', 1440, 900],
    ['mobile', 390, 844],
  ]) {
    const page = await browser.newPage({
      viewport: { width, height },
      locale: 'zh-CN',
      colorScheme: 'light',
    });
    page.on('pageerror', (e) => errors.push(e.message));
    const status = async (id, txt) => {
      await page
        .locator('#' + id)
        .filter({ hasText: txt })
        .waitFor({ timeout: 6500 });
    };
    const act = async (name) => {
      await page.locator('button[data-action=' + name + ']').click({ timeout: 4500 });
    };
    const shot = async (name) => {
      const measure = await page.evaluate(() => ({
        width: innerWidth,
        scroll: document.documentElement.scrollWidth,
        height: document.documentElement.scrollHeight,
        overflow: [...document.querySelectorAll('dd,button,section')]
          .filter((e) => e.scrollWidth > e.clientWidth + 1)
          .map((e) => e.id || e.tagName),
      }));
      assert.equal(measure.width, measure.scroll);
      assert.equal(measure.overflow.length, 0);
      if (out) await page.screenshot({ path: join(out, view + '-' + name + '.png'), fullPage: true });
      console.log(view, name, measure);
    };
    const initial = regN;
    await page.goto(origin);
    await page.locator('#manual-link').click({ timeout: 7000 });
    assert.equal(new URL(page.url()).pathname, '/manual/');
    await status('state', '未注册');
    await status('channel', chan);
    await status('address', host + ':' + reg.address().port);
    assert.equal(await page.locator('#workspace').isVisible(), true);
    assert.equal(await page.locator('#video').isVisible(), false);
    await shot('idle');
    assert.equal(initial, regN);
    await act('register');
    await status('state', '注册已确认');
    await status('media', '等待平台点播');
    await shot('ready');
    assert.equal(regN, initial + 1);
    await invite();
    await status('media', '正在推流');
    await page.waitForFunction(
      () => document.querySelector('video').currentTime > 0.1 && !document.querySelector('video').paused,
      null,
      { timeout: 6000 },
    );
    await status('events', 'INVITE');
    await status('events', 'ACK');
    await page.locator('#toggle').click();
    assert.equal(await page.locator('video').evaluate((v) => v.paused), true);
    const beforePause = mediaN;
    await until(() => mediaN > beforePause + 3, 'preview pause must not stop RTP');
    await page.locator('#toggle').click();
    await page.waitForFunction(() => !document.querySelector('video').paused);
    await status('rate', 'kbps');
    await page.waitForFunction(() => document.querySelectorAll('#trend circle').length >= 2, null, {
      timeout: 25000,
    });
    await shot('playing');
    await act('position');
    await status('receipt', '上报合成位置');
    await status('events', '位置上报');
    assert.equal(positionN, view === 'desktop' ? 1 : 2);
    await page.route('**/manual/api/status', (route) => route.abort());
    await status('sync', '连接中断');
    assert.equal(await page.locator('button[data-action=register]').isDisabled(), true);
    assert.equal(await page.locator('#video').isVisible(), false);
    await page.unroute('**/manual/api/status');
    await status('sync', '本机状态已同步');
    await page.locator('#video').waitFor({ timeout: 5000 });
    await page.reload();
    await status('media', '正在推流');
    await page.locator('#video').waitFor({ timeout: 5000 });
    assert.equal(regN, initial + 1);
    await stop();
    await status('media', '等待平台点播');
    assert.equal(await page.locator('#video').isVisible(), false);
    await status('events', 'BYE');
    await invite();
    await status('media', '正在推流');
    denyRenewal = true;
    await act('register');
    await status('state', '正在重连');
    await silent();
    await shot('reconnecting');
    await status('state', '注册已确认');
    await status('media', '等待平台点播');
    assert.equal(regN, initial + 3);
    await page.selectOption('#filter', 'error');
    await status('events', '503');
    await page.selectOption('#filter', 'all');
    await invite();
    await status('media', '正在推流');
    await act('unregister');
    await status('state', '未注册');
    await status('media', '设备未在线');
    await silent();
    await shot('logout');
    await sleep(600);
    assert.equal(regN, initial + 3);
    await page.getByRole('link', { name: '验收总览' }).click();
    await page.locator('#manual-link').waitFor();
    await page.close();
  }
  assert.deepEqual(errors, []);
  assert.equal(logoutN, 2);
  console.log({ regN, logoutN, calls, inviteAcks, byeOk, mediaN, errors });
}
run()
  .catch((e) => {
    console.error(e);
    process.exitCode = 1;
  })
  .finally(async () => {
    if (browser) await browser.close();
    if (java && java.exitCode === null) {
      const stopped = once(java, 'exit');
      java.kill('SIGTERM');
      const dead = setTimeout(() => java.kill('SIGKILL'), 12000);
      await stopped;
      clearTimeout(dead);
    }
    for (const s of sockets) s.close();
    process.chdir(tmpdir());
    fs.rmSync(scratch, { force: true, recursive: true });
  });
