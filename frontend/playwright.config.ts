import { defineConfig } from '@playwright/test'

// Runs against a server that is already up, with the demo accounts: E2E_URL=http://localhost:10000 npm run e2e
export default defineConfig({
  testDir: 'e2e',
  workers: 1, // the tests share three demo accounts and one database
  forbidOnly: Boolean(process.env.CI),
  reporter: 'list',
  use: { baseURL: process.env.E2E_URL ?? 'http://localhost:10000' },
})
