import { defineConfig } from '@playwright/test';

export default defineConfig({
  testDir: './tests/e2e',
  timeout: 180_000,
  expect: { timeout: 60_000 },
  workers: 1,
  use: {
    headless: true,
    actionTimeout: 60_000,
    navigationTimeout: 120_000,
    // Real local accounts and documents must not leak through test artifacts.
    trace: 'off',
    screenshot: 'off',
    video: 'off'
  }
});
