import { defineConfig } from '@playwright/test'

const browserChannel = process.env.E2E_BROWSER_CHANNEL || undefined
const browserExecutable = process.env.E2E_BROWSER_EXECUTABLE || undefined

const browserBaseUse = {
  browserName: 'chromium' as const,
  ...(browserChannel ? { channel: browserChannel } : {}),
  ...(browserExecutable ? { launchOptions: { executablePath: browserExecutable } } : {}),
  headless: true,
  screenshot: 'only-on-failure' as const,
  trace: 'retain-on-failure' as const
}

export default defineConfig({
  testDir: './tests',
  outputDir: process.env.E2E_OUTPUT_DIR || 'test-results',
  timeout: 120_000,
  retries: 0,
  reporter: [
    ['list'],
    ['json', { outputFile: process.env.E2E_JSON_REPORT || 'reports/playwright-api-results.json' }]
  ],
  projects: [
    {
      name: 'api',
      testMatch: /api-core-flow\.spec\.ts/,
      use: {
        baseURL: process.env.E2E_BASE_URL || 'http://127.0.0.1:8088'
      }
    },
    {
      name: 'mall-web',
      testMatch: /mall-browser\.spec\.ts/,
      use: {
        ...browserBaseUse,
        viewport: { width: 1440, height: 900 },
        baseURL: process.env.E2E_MALL_URL || process.env.E2E_BASE_URL || 'http://127.0.0.1:8088'
      }
    },
    {
      name: 'admin-web',
      testMatch: /admin-browser\.spec\.ts/,
      use: {
        ...browserBaseUse,
        viewport: { width: 1440, height: 900 },
        baseURL: process.env.E2E_ADMIN_URL || 'http://127.0.0.1:8089'
      }
    },
    {
      name: 'mobile-uniapp',
      testMatch: /mobile-browser\.spec\.ts/,
      use: {
        ...browserBaseUse,
        viewport: { width: 375, height: 812 },
        isMobile: true,
        hasTouch: true,
        baseURL: process.env.E2E_MOBILE_URL || 'http://127.0.0.1:8090'
      }
    },
    {
      name: 'ops-screen',
      testMatch: /ops-screen-browser\.spec\.ts/,
      use: {
        ...browserBaseUse,
        viewport: { width: 1440, height: 900 },
        baseURL: process.env.E2E_OPS_URL || 'http://127.0.0.1:8091'
      }
    },
    {
      name: 'master',
      testMatch: /master-cross-merchant\.spec\.ts/,
      use: {
        ...browserBaseUse,
        viewport: { width: 1440, height: 900 },
        baseURL: process.env.E2E_BASE_URL || 'http://127.0.0.1:8088'
      }
    }
  ],
  use: {
    baseURL: process.env.E2E_BASE_URL || 'http://127.0.0.1:8088'
  }
})
