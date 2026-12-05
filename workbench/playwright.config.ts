import { defineConfig, devices } from '@playwright/test'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { tmpdir } from 'node:os'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))

// Credentials live only in the gitignored local env file. Loading them here means the test command
// is one command and no secret ever appears in the repository or in a test file.
const envFile = process.env.PW_ENV_FILE ?? resolve(here, '../.env')
try {
  for (const line of readFileSync(envFile, 'utf8').split('\n')) {
    const match = /^([A-Z0-9_]+)=(.*)$/.exec(line.trim())
    if (match && process.env[match[1]] === undefined) process.env[match[1]] = match[2]
  }
} catch {
  // The config also works when credentials are passed as environment variables.
}

// The HTML report is acceptance evidence, so it belongs in a persistent directory, not the OS
// temp folder. PW_REPORT_DIR points a run at the archive location; the default is the local
// gitignored evidence folder. Failure traces and screenshots stay in the temp folder on purpose.
const reportDir = process.env.PW_REPORT_DIR ?? resolve(here, '../test-results/html-report')

export default defineConfig({
  testDir: './e2e',
  timeout: 90_000,
  expect: { timeout: 15_000 },
  workers: 1,
  retries: 0,
  // Each test gets its own browser context; nothing is shared between cases.
  fullyParallel: false,
  reporter: [['list'], ['html', { outputFolder: reportDir, open: 'never' }]],
  outputDir: resolve(tmpdir(), 'eventflow-pw-test-results'),
  use: {
    baseURL: process.env.PW_BASE_URL ?? 'http://127.0.0.1:3192',
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    video: 'off',
    actionTimeout: 20_000,
  },
  projects: [
    {
      name: 'desktop-chromium',
      testIgnore: /mobile\.spec\.ts/,
      use: { ...devices['Desktop Chrome'], viewport: { width: 1440, height: 900 } },
    },
    {
      name: 'mobile-chromium',
      testMatch: /mobile\.spec\.ts/,
      use: { ...devices['Pixel 7'] },
    },
  ],
})
