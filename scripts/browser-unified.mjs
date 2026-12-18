#!/usr/bin/env node
// Exercise a disposable unified container only. Never targets a remote SIP service.
import assert from 'node:assert/strict';
import { mkdir } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';
const { chromium } = await import(
  process.env.NATIVE_PLAYWRIGHT_MODULE
    ? pathToFileURL(process.env.NATIVE_PLAYWRIGHT_MODULE).href
    : 'playwright'
);
const port = Number(process.env.DS_HTTP_PORT || 18092);
assert.ok(Number.isInteger(port) && port >= 1024 && port <= 65535);
const base = 'http://127.0.0.1:' + port;
const out = process.env.UNIFIED_SCREENSHOTS;
if (out) await mkdir(out, { recursive: true });
async function read(path) {
  const response = await fetch(base + path);
  assert.equal(response.status, 200, path);
  return response.json();
}
const manual = () => read('/manual/api/status');
const native = () => read('/api/native/status');
assert.equal((await native()).configured, true, 'native runner is required');
assert.equal((await native()).state, 'IDLE');
assert.equal((await manual()).demo, true, 'requires the loopback demo peer');
assert.equal((await manual()).registration, 'unregistered');
assert.deepEqual((await read('/api/native/config')).profiles.map((p) => p.id).sort(), [
  'tcp-pair',
  'tcp-single',
]);
const browser = await chromium.launch({
  executablePath: process.env.SIP_CHROMIUM_PATH,
  chromiumSandbox: true,
});
const page = await browser.newPage({ viewport: { width: 1440, height: 950 }, locale: 'zh-CN' });
page.setDefaultTimeout(10000);
const errors = [];
page.on('pageerror', (e) => errors.push(e.message));
const click = (selector) => page.locator(selector).click();
const shot = async (name) => {
  if (out) await page.screenshot({ path: out + '/' + name + '.png', fullPage: true });
};
const playing = () =>
  page.waitForFunction(() => {
    const v = document.querySelector('video');
    return v && v.currentTime > 0.1 && !v.paused && v.videoWidth > 0;
  });
const logout = async () => {
  await click('[data-action=unregister]');
  await page.locator('#state').filter({ hasText: '未注册' }).waitFor();
  assert.equal((await manual()).media, 'offline');
};
try {
  await page.goto(base);
  await click('#manual-link');
  await click('[data-action=register]');
  await playing();
  const start = (await manual()).stream.bytesSent;
  await click('a[href="/#new-task"]');
  await page.locator('#manual-summary').filter({ hasText: '正在推流' }).waitFor();
  await click('#native-single');
  await shot('task');
  await click('#native-start');
  await page.waitForURL('**/#native');
  await page.waitForFunction(() => document.querySelector('#native-state').textContent === '稳态运行', null, {
    timeout: 35000,
  });
  await shot('native');
  await click('#manual-link');
  await playing();
  assert.ok((await manual()).stream.bytesSent > start);
  assert.ok((await manual()).demoPackets > 0);
  await page.locator('#native-summary').filter({ hasText: '运行中' }).waitFor();
  console.log('Live preview and TCP task are both active');
  await page.waitForFunction(() => document.querySelectorAll('#trend circle').length >= 2, null, {
    timeout: 30000,
  });
  await shot('playing');
  await logout();
  await click('[data-action=register]');
  await playing();
  await logout();
  await click('a[href="/#native"]');
  await page.waitForFunction(
    () =>
      ['信令达标', '本轮失败', '结果待复核'].includes(document.querySelector('#native-state').textContent),
    null,
    { timeout: 145000 },
  );
  const result = await native();
  console.log(result);
  assert.equal(result.state, 'COMPLETE');
  assert.equal(result.reportReady, true);
  for (const key of ['signal', 'pointplay', 'cleanup']) assert.equal(result.verdicts[key], 'PASS');
  const report = await fetch(base + '/api/native/report');
  assert.ok(report.ok && (await report.text()).includes('<html'));
  await page.locator('#native-memory-chart').waitFor();
  await shot('complete');
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
