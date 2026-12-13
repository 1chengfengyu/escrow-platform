import { defineConfig, devices } from '@playwright/test'

/**
 * 浏览器验收的三条主流程跑在真实后端上，不是 mock。
 *
 * 前置：后端可达（默认 http://localhost:8080，可用 E2E_BASE_URL 覆盖），
 * 前端 dev / preview 服务已起（默认 5173，vite 把 /api 与 /actuator 反代到后端）。
 */
export default defineConfig({
  testDir: './e2e',
  timeout: 30_000,
  expect: { timeout: 10_000 },
  retries: 0,
  workers: 1,
  reporter: [['list']],
  use: {
    baseURL: process.env.E2E_BASE_URL ?? 'http://localhost:5173',
    trace: 'off',
    screenshot: 'only-on-failure',
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
})
