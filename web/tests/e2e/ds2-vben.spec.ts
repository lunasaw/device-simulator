import { expect, test, type Page } from '@playwright/test';

async function navTo(page: Page, label: string) {
  const isNarrow = (page.viewportSize()?.width ?? 1440) < 768;
  if (isNarrow) {
    await page.getByRole('button', { name: '打开导航菜单' }).click();
    await page.locator('[aria-label="移动端导航"]').getByRole('button', { name: label, exact: true }).click();
  } else {
    await page.locator('[aria-label="主导航"]').getByRole('button', { name: label, exact: true }).click();
  }
}

test.describe('Device Simulator Vben Web Functional Replay (Offline Frozen Contract)', () => {
  test('renders 8 nav modules with zero login wall, adaptive workbench, and cross-scene port conflict jump', async ({
    page,
  }) => {
    const errors: string[] = [];
    page.on('pageerror', (err) => errors.push(err.message));

    await page.goto('/workbench?mock=1');
    await expect(page).toHaveTitle('Device Simulator');
    await expect(page.getByRole('heading', { name: '工作台' })).toBeVisible();

    // No login / account / role UI
    await expect(page.getByText('登录')).toHaveCount(0);
    await expect(page.getByTestId('workbench-card-view')).toBeVisible();

    // AC-70: Filter workbench, jump to Runtime Center port conflict, then return with filter intact
    await page.getByTestId('workbench-search-input').fill('IPC-001');
    await page.getByTestId('jump-port-conflict-btn').click();
    await expect(page).toHaveURL(/\/runtime/);
    await expect(page.getByTestId('runtime-ports-panel')).toBeVisible();
    await expect(page.getByTestId('runtime-port-filter')).toHaveValue('5061');

    await page.getByRole('button', { name: '返回原工作台视图' }).click();
    await expect(page).toHaveURL(/\/workbench/);
    await expect(page.getByTestId('workbench-search-input')).toHaveValue('IPC-001');
    expect(errors).toEqual([]);
  });

  test('enforces NVR 4-split pagination and out-of-page channel selection guard (Page Decision 18 / AC-75, AC-76)', async ({
    page,
  }) => {
    const errors: string[] = [];
    page.on('pageerror', (err) => errors.push(err.message));

    await page.goto('/devices?mock=1');
    await expect(page.getByRole('heading', { name: '模拟设备' })).toBeVisible();

    // Select 16-channel NVR
    await page.getByRole('button', { name: /NVR-003/ }).click();
    await expect(page.getByTestId('nvr-split-switcher')).toBeVisible();
    await page.getByTestId('nvr-split-switcher').getByText('四分屏').click();
    await expect(page.getByTestId('nvr-page-indicator')).toHaveText('1 / 4');

    // Flip to page 2: previously selected ch-01 is off-page -> guard alert appears & channel alarm disabled
    await page.getByTestId('nvr-next-page').click();
    await expect(page.getByTestId('nvr-page-indicator')).toHaveText('2 / 4');
    await expect(page.getByTestId('nvr-select-channel-guard')).toBeVisible();
    await expect(page.getByTestId('trigger-alarm-btn')).toBeDisabled();

    // Select ch-05 tile on page 2 -> guard clears & channel alarm re-enabled
    await page.getByTestId('nvr-tile-ch-dev-nvr-003-05').click();
    await expect(page.getByTestId('nvr-select-channel-guard')).toHaveCount(0);
    await expect(page.getByTestId('trigger-alarm-btn')).toBeEnabled();
    expect(errors).toEqual([]);
  });

  test('verifies Peers external restrictions, Protocol Lab honest timeout evidence & extract, Test Center, Scenes & Settings', async ({
    page,
  }) => {
    const errors: string[] = [];
    page.on('pageerror', (err) => errors.push(err.message));

    await page.goto('/peers?mock=1');
    await expect(page.getByRole('heading', { name: '测试端' })).toBeVisible();
    // External peer card has no local start/stop button
    const externalCard = page.locator('[data-peer-source="EXTERNAL"]').first();
    await expect(externalCard).toBeVisible();
    await expect(externalCard.getByRole('button', { name: '启动' })).toHaveCount(0);
    await expect(externalCard.getByRole('button', { name: '停止' })).toHaveCount(0);

    // Switch to relation graph
    await page.getByText('连接关系图').click();
    await expect(page.getByTestId('peer-relation-graph')).toBeVisible();

    // Protocol Lab: switch to specialty, trigger first-packet timeout, verify honest receiver state & readonly extract
    await navTo(page, '协议实验室');
    await expect(page.getByText('尚未打开调试标签')).toBeVisible();
    await page.getByTestId('lab-new-tab-btn').click();
    const pairing = page.getByRole('dialog', { name: '新建或快速配对调试会话' });
    const select = async (placeholder: string, option: string) => {
      await pairing.locator('.ant-select-selector').filter({ hasText: placeholder }).click();
      await page.locator('.ant-select-item-option-content:visible').filter({ hasText: option }).click();
    };
    await pairing.getByText('GB28181', { exact: true }).click();
    await select('选择设备或下级', 'NVR-003');
    await select('选择主控端', '本地测试上级甲');
    await expect(pairing.getByText('当前绑定 · REGISTERED')).toBeVisible();
    await select('暂不选择，仅观察或查询设备', 'ch-dev-nvr-003-05');
    await pairing.getByRole('button', { name: '进入调试' }).click();
    await expect(pairing).toBeHidden();
    await expect(page.getByTestId('lab-left-pane')).toContainText('ch-dev-nvr-003-05');
    await expect(page.getByTestId('lab-timeline-panel')).toBeVisible();
    await page.getByTestId('lab-mode-switcher').getByText('专项调试').click();
    await expect(page.getByTestId('lab-specialty-bar')).toBeVisible();
    // Leave the duplicate LIVE shortcut so the action below is the controller's own button.
    await page.getByTestId('lab-specialty-bar').getByRole('button', { name: '目录查询' }).click();
    if ((page.viewportSize()?.width ?? 1440) < 768) {
      await page.getByText(/测试端侧/).click();
    }
    await page.getByRole('button', { name: '验证首包超时' }).click();
    await expect(page.locator('[data-preview-mode="RECEIVER"]')).toContainText('接收首包超时');
    await expect(page.getByTestId('lab-right-pane')).toContainText('首包超时');
    await page.getByTestId('timeline-extract-btn').click();
    await expect(page.getByText('纯只读提取')).toBeVisible();
    await page.getByRole('dialog', { name: /只读历史提取/ }).getByRole('button', { name: 'Close' }).click();
    await expect(page.getByText('纯只读提取')).toBeHidden();

    // Test Center: verify Temporary + Fixed defaults (OpenAPI DS2Pressure enum)
    await navTo(page, '测试中心');
    await expect(page.getByRole('heading', { name: '测试中心' })).toBeVisible();
    await expect(page.getByTestId('pressure-source-radio').locator('input[value="TEMPORARY"]')).toBeChecked();
    await expect(page.getByTestId('pressure-identity-radio').locator('input[value="FIXED"]')).toBeChecked();

    // Scenes: Page Decision 11 (no scene export button)
    await navTo(page, '场景管理');
    await expect(page.getByRole('heading', { name: '场景管理' })).toBeVisible();
    await expect(page.getByRole('button', { name: /导出场景/ })).toHaveCount(0);

    // Settings: Page Decision 08 saved vs active
    await navTo(page, '系统设置');
    await expect(page.getByRole('heading', { name: '系统设置' })).toBeVisible();
    await expect(page.getByText('实例级本地备份与原子覆盖恢复')).toBeVisible();

    // No horizontal overflow on narrow viewport
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth + 2);
    expect(overflow).toBe(false);
    expect(errors).toEqual([]);
  });
});

test('opens the selected local registration without a default channel and saves an advertised address offline', async ({ page }) => {
  const errors: string[] = [];
  page.on('pageerror', err => errors.push(err.message));
  await page.goto('/peers?mock=1');
  await page.getByTestId('peer-details-peer-gb-upper-local').click();
  await expect(page.getByTestId('registration-lab-bind-ipc-1')).toBeEnabled();
  await page.getByTestId('registration-lab-bind-dev-ptz-002-1').click();
  await expect(page.getByTestId('lab-left-pane')).toContainText('PTZ-002');
  await expect(page.getByTestId('lab-left-pane')).toContainText('通道: -');
  if ((page.viewportSize()?.width ?? 1440) < 768) await page.getByText(/测试端侧/).click();
  await expect(page.getByTestId('lab-right-pane')).toContainText('本地测试上级甲');
  await expect(page.getByTestId('lab-play-btn')).toBeDisabled();
  await expect(page.locator('[data-preview-mode]')).toHaveCount(0);

  await navTo(page, '系统设置');
  const address = page.getByTestId('settings-advertised-ip').locator('input');
  await address.fill('127.0.0.6');
  await address.press('Tab');
  await page.getByTestId('settings-save-btn').click();
  await expect(page.getByText(/saved v2 \/ active v2/)).toBeVisible();
  await navTo(page, '测试端');
  await navTo(page, '系统设置');
  await expect(address).toHaveValue('127.0.0.6');
  expect(errors).toEqual([]);
});
