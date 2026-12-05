import { createHmac } from 'node:crypto'
import { expect, type APIRequestContext, type Page, type Playwright } from '@playwright/test'

export const BASE = process.env.PW_BASE_URL ?? 'http://127.0.0.1:3192'

/** A prefix unique to this test process, so two runs never share configured rows. */
export const runKey = `pw${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`

export function credentials(role: 'admin' | 'viewer') {
  const prefix = role === 'admin' ? 'EVENTFLOW_ADMIN' : 'EVENTFLOW_VIEWER'
  return {
    username: process.env[`${prefix}_USER`] ?? role,
    password: process.env[`${prefix}_PASSWORD`] ?? '',
  }
}

/** Sign in through the real login form, not through a stored token. */
export async function login(page: Page, role: 'admin' | 'viewer') {
  const { username, password } = credentials(role)
  // A fresh document resets the module-level token; clearing storage alone would leave the SPA
  // believing it is still signed in when the second role logs in.
  await page.goto(`/?fresh=${Date.now()}#/events`)
  await expect(page.getByRole('heading', { name: 'EventFlow' })).toBeVisible()
  await page.getByLabel('Username').fill(username)
  await page.getByLabel('Password').fill(password)
  await page.getByRole('button', { name: 'Sign in' }).click()
  await expect(page.getByLabel('Username')).toHaveCount(0)
}

/** An API context carrying the token the UI just obtained. */
export async function apiFor(page: Page, playwright: Playwright): Promise<APIRequestContext> {
  const token = await page.evaluate(() => sessionStorage.getItem('eventflow.token'))
  if (!token) throw new Error('no token in sessionStorage after login')
  return playwright.request.newContext({ baseURL: BASE, extraHTTPHeaders: { Authorization: `Bearer ${token}` } })
}

/**
 * An ADMIN context obtained without a page, so a test can prepare its rows before installing
 * network stubs and opening the browser. Nothing here touches the workbench's session state.
 */
export async function adminApi(playwright: Playwright): Promise<APIRequestContext> {
  const auth = await playwright.request.newContext({ baseURL: BASE })
  const response = await auth.post('/api/auth/login', { data: credentials('admin') })
  expect(response.status(), await response.text()).toBe(200)
  const token = (await response.json()).token as string
  expect(token).toBeTruthy()
  await auth.dispose()
  return playwright.request.newContext({ baseURL: BASE, extraHTTPHeaders: { Authorization: `Bearer ${token}` } })
}

/** The signature is the timestamped HMAC the ingest endpoint verifies. */
export function sign(secret: string, timestamp: string, body: Buffer): string {
  return createHmac('sha256', secret).update(timestamp).update('.').update(body).digest('hex')
}

/** Send one real signed event, and return the accepted event id. */
export async function sendEvent(
  request: APIRequestContext,
  opts: { source: string; secret: string; type: string; key: string; body?: object; expect?: number },
): Promise<string> {
  const body = Buffer.from(JSON.stringify(opts.body ?? { hello: 'world', seq: Date.now() }))
  const timestamp = String(Math.floor(Date.now() / 1000))
  const response = await request.post(`/api/v1/ingest/${opts.source}`, {
    data: body,
    headers: {
      'content-type': 'application/json',
      'X-EventFlow-Signature': `t=${timestamp},v1=${sign(opts.secret, timestamp, body)}`,
      'X-EventFlow-Idempotency-Key': opts.key,
      'X-EventFlow-Event-Type': opts.type,
    },
  })
  expect(response.status(), await response.text()).toBe(opts.expect ?? 202)
  const result = await response.json()
  return result.eventId ?? result.id
}

/** Poll the API until a condition holds; deliveries are asynchronous by design. */
export async function until<T>(read: () => Promise<T>, ok: (value: T) => boolean, tries = 40): Promise<T> {
  let last!: T
  for (let i = 0; i < tries; i++) {
    last = await read()
    if (ok(last)) return last
    await new Promise((resolve) => setTimeout(resolve, 250))
  }
  throw new Error(`condition did not hold after ${tries} reads: ${JSON.stringify(last).slice(0, 400)}`)
}

/** Navigate to an event's detail page and wait for the page shell. */
export async function openEvent(page: Page, id: string) {
  await page.goto(`/#/events/${id}`)
  await expect(page.locator('main, .page').first()).toBeVisible()
}

/** Configure one source, target and rule through the authenticated API. */
export async function configure(api: APIRequestContext, prefix: string, eventType = `${prefix}.event`) {
  const source = `${prefix}-src`
  const target = `${prefix}-tgt`
  const created = await api.post('/api/sources', {
    data: { sourceKey: source, name: `${prefix} source`, adapter: 'GENERIC' },
  })
  expect([200, 201]).toContain(created.status())
  const secret = (await created.json()).secret as string
  expect(secret).toBeTruthy()
  expect([200, 201]).toContain((await api.post('/api/targets', {
    data: { targetKey: target, name: `${prefix} receiver`, url: 'http://pw-receiver:9000/hook',
            maxAttempts: 3, timeoutMs: 5000, maxConcurrency: 4, bodyMode: 'PAYLOAD' },
  })).status())
  expect([200, 201]).toContain((await api.post('/api/rules', {
    data: { name: `${prefix} rule`, priority: 10, matchEventType: eventType, targetKey: target },
  })).status())
  return { source, secret, target, eventType }
}
