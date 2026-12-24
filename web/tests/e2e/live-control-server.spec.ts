import { expect, test } from '@playwright/test';

const liveBase = process.env.DS_LIVE_BASE_URL;

test.describe('Real Java ControlServer Same-Origin /sim/v2 Smoke', () => {
  test.skip(!liveBase, 'Set DS_LIVE_BASE_URL to run against a live ControlServer process');

  test('injects pageToken, authenticates same-origin /sim/v2 calls, and navigates all 8 modules with zero errors', async ({
    page,
  }) => {
    const pageErrors: string[] = [];
    const failedApi: string[] = [];
    page.on('pageerror', (e) => pageErrors.push(e.message));
    page.on('response', (res) => {
      if (res.url().includes('/sim/v2/') && res.status() >= 400) {
        failedApi.push(`${res.status()} ${res.url()}`);
      }
    });

    await page.goto(`${liveBase}/workbench`, { waitUntil: 'networkidle' });
    await expect(page).toHaveTitle('Device Simulator');

    const tokenMeta = await page.locator('meta[name="ds-page-token"]').getAttribute('content');
    expect(tokenMeta).toBeTruthy();
    expect(tokenMeta).not.toBe('PAGE_ACCESS');
    expect(await page.locator('meta[name="ds-entry-mode"]').getAttribute('content')).toBe('v2');

    await expect(page.getByRole('heading', { name: '工作台' })).toBeVisible();
    await expect(page.locator('.ant-alert-error')).toHaveCount(0);

    const isNarrow = (page.viewportSize()?.width ?? 1440) < 768;
    for (const nav of ['模拟设备', '测试端', '协议实验室', '测试中心', '场景管理', '运行中心', '系统设置']) {
      if (isNarrow) {
        await page.getByRole('button', { name: '打开导航菜单' }).click();
        await page.locator('[aria-label="移动端导航"]').getByRole('button', { name: nav, exact: true }).click();
      } else {
        await page.locator('[aria-label="主导航"]').getByRole('button', { name: nav, exact: true }).click();
      }
      await page.waitForTimeout(200);
    }

    expect(failedApi).toEqual([]);
    expect(pageErrors).toEqual([]);
  });
});
