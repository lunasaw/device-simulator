import { existsSync } from 'node:fs';
import { defineConfig } from '@playwright/test';

const systemChrome = ['/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser'].find((p) =>
  existsSync(p),
);

export default defineConfig({
  testDir: './tests/e2e',
  timeout: 45_000,
  expect: { timeout: 10_000 },
  retries: 0,
  reporter: [['list']],
  use: {
    baseURL: process.env.DS_WEB_BASE_URL || 'http://127.0.0.1:4173',
    trace: 'off',
    screenshot: 'off',
    launchOptions:
      process.env.PLAYWRIGHT_CHROMIUM_PATH || systemChrome
        ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_PATH || systemChrome }
        : undefined,
  },
  projects: [
    {
      name: 'desktop',
      use: { viewport: { width: 1440, height: 900 } },
    },
    {
      name: 'narrow',
      use: { viewport: { width: 390, height: 844 } },
    },
  ],
});
