import { expect, test } from '@playwright/test'

/**
 * 三条主流程，都跑在真实后端上（vite 把 /api 反代到 Spring Boot）。
 *
 * 选这三条的理由：它们分别钉住路由守卫、失败提示、注册落库三件事，
 * 且不需要预置业务数据（不依赖已有任务/合同），换台机器也能跑。
 */

/** 每次跑用不同账号，避免把上一轮的失败计数带到这一轮（5 次失败会锁 15 分钟）。 */
function uniqueSuffix(): string {
  return `${Date.now()}${Math.floor(Math.random() * 1000)}`
}

test('访客访问受保护页会被挡回登录，并带上 redirect', async ({ page }) => {
  await page.goto('/worker')

  await expect(page).toHaveURL(/\/login/)
  const url = new URL(page.url())
  expect(url.searchParams.get('redirect')).toBe('/worker')

  // 登录页自身要渲染出来，不能只是地址变了
  await expect(page.locator('#login-account')).toBeVisible()
  await expect(page.getByRole('button', { name: '登录' }).first()).toBeVisible()
})

test('登录失败显示统一错误码，不泄露账号是否存在', async ({ page }) => {
  const account = `e2e-missing-${uniqueSuffix()}`

  await page.goto('/login')
  await page.locator('#login-account').fill(account)
  await page.locator('input[type="password"]').fill('wrong-password-2026')
  await page.getByRole('button', { name: '登录' }).first().click()

  // 提示文案对「账号不存在」与「口令错误」必须一致
  await expect(page.locator('.notice__title')).toHaveText('账号或口令不正确')
  await expect(page.locator('.notice .mono')).toHaveText('UNAUTHENTICATED')
})

test('注册劳动者账号后提示用该手机号登录', async ({ page }) => {
  const suffix = uniqueSuffix()
  const phone = `139${suffix.slice(-8)}`
  const password = 'E2e#Passw0rd'

  await page.goto('/register')
  await page.getByRole('button', { name: /我是劳动者/ }).click()

  await page.locator('#reg-phone').fill(phone)
  await page.locator('#reg-email').fill(`e2e-${suffix}@example.com`)
  await page.locator('#reg-nickname').fill(`E2E 劳动者 ${suffix.slice(-4)}`)
  await page.locator('#reg-password').fill(password)
  await page.locator('#reg-confirm').fill(password)
  await page.getByRole('button', { name: '创建账号' }).click()

  await expect(page.getByText(`手机号 ${phone}`)).toBeVisible()
  await expect(page.getByRole('link', { name: '去登录' })).toBeVisible()
})
