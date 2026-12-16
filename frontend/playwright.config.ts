import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: './e2e',
  fullyParallel: false,
  workers: 1,
  timeout: 30_000,
  reporter: 'list',
  use: {
    browserName: 'chromium',
    baseURL: process.env.APARTA_E2E_ORIGIN || 'http://127.0.0.1:8080',
    viewport: { width: 1366, height: 900 },
    launchOptions: { executablePath: process.env.APARTA_BROWSER_PATH },
    screenshot: 'only-on-failure',
  },
})
