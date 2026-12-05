import { expect, test } from '@playwright/test'
import { apiFor, configure, login, runKey, sendEvent, until } from './helpers'

test.use({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true })

test('mobile Chromium can sign in, query, expand a timeline and open recovery', async ({ page, playwright }) => {
  await login(page, 'admin')
  const api = await apiFor(page, playwright)
  const prefix = `${runKey}-mobile`
  const fx = await configure(api, prefix)
  const seeded = await sendEvent(api, { source: fx.source, secret: fx.secret, type: fx.eventType, key: `${prefix}-key-1` })
  // Routing is asynchronous; the replay affordance only exists once a decision has been recorded.
  await until(async () => api.get(`/api/events/${seeded}`).then((r) => r.json()), (d) => (d.decisions?.length ?? 0) > 0)
  await page.goto('/#/events')
  await expect(page.getByRole('heading', { name: 'Inbox' }).or(page.locator('.page-title').first())).toBeVisible()

  // The narrow viewport renders cards, not the desktop table; that distinction is part of what
  // this test checks.
  const cards = page.locator('.event-cards .event-card')
  await expect(cards.first()).toBeVisible({ timeout: 20_000 })
  // The inbox has older events from earlier cases; open the one this test just routed.
  await page.goto(`/#/events/${seeded}`)
  await expect(page.getByRole('heading', { name: 'Payload', exact: true })).toBeVisible()

  // The timeline and the recovery affordances have to be reachable on a narrow viewport.
  await expect(page.getByRole('button', { name: 'Replay…' })).toBeVisible()
  const retry = page.getByRole('button', { name: 'Retry' }).first()
  if (await retry.count()) {
    await expect(retry).toBeVisible()
  }
  await expect(page.getByRole('button', { name: 'Copy link' }).first()).toBeVisible()

  // A dialog opened on the narrow viewport must remain operable.
  await page.getByRole('button', { name: 'Replay…' }).click()
  await expect(page.getByRole('dialog')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Close' }).last()).toBeVisible()

  // Supplementary assertion 3: confirming a replay on the narrow viewport really creates a batch,
  // and the dialog reports it. It is not enough that the button is reachable on a phone.
  const confirm = page.getByRole('button', { name: /Confirm replay/ })
  await expect(confirm).toBeEnabled()
  const created = page.waitForResponse(
    (r) => r.url().includes(`/api/events/${seeded}/replay`) && r.request().method() === 'POST' && r.status() === 200,
  )
  await confirm.click()
  const batch = await (await created).json()
  expect(batch.batchId).toBeTruthy()
  expect(batch.deliveryCount).toBe(1)
  await expect(page.getByRole('button', { name: 'Replay created' })).toBeVisible()
  await expect(page.getByText(new RegExp(`Batch ${String(batch.batchId).slice(0, 8)}`))).toBeVisible()
  const detail = await api.get(`/api/events/${seeded}`).then((r) => r.json())
  expect(detail.replays.length).toBeGreaterThanOrEqual(1)
  expect(detail.replays[0].batchId).toBe(batch.batchId)

  await page.getByRole('button', { name: 'Close' }).last().click()
})
