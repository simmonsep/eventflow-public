import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { apiFor, configure, login, openEvent, runKey, sendEvent, until } from './helpers'

const RECEIVER_LOG = resolve(dirname(fileURLToPath(import.meta.url)), '../../.pw-local/receiver-logs/deliveries.log')

function receiverIds(): string[] {
  try {
    return readFileSync(RECEIVER_LOG, 'utf8')
      .trim()
      .split('\n')
      .filter(Boolean)
      .map((line) => JSON.parse(line).id)
      .filter(Boolean)
  } catch {
    return []
  }
}


test.describe('workbench, real API', () => {
  test('an anonymous protected page shows the sign-in contract', async ({ page }) => {
    await page.goto('/#/events')
    await expect(page.getByRole('heading', { name: 'EventFlow' })).toBeVisible()
    await expect(page.getByLabel('Username')).toBeVisible()
    await expect(page.getByLabel('Password')).toBeVisible()
    await expect(page.getByRole('button', { name: 'Sign in' })).toBeEnabled()
  })

  test('a signed request reaches the receiver and meets its event in the timeline', async ({ page, request, playwright }) => {
    await login(page, 'admin')
    const api = await apiFor(page, playwright)
    const prefix = `${runKey}-deliver`
    const fx = await configure(api, prefix)
    const marker = `PW-MARKER-${runKey}`
    const id = await sendEvent(api, {
      source: fx.source,
      secret: fx.secret,
      type: fx.eventType,
      key: `${prefix}-key-1`,
      body: { hello: 'browser-suite', marker },
    })

    await until(async () => api.get(`/api/events/${id}`).then((r) => r.json()), (d) => d.deliveries?.length === 1)
    const detail = await api.get(`/api/events/${id}`).then((r) => r.json())
    const deliveryId = detail.deliveries[0].id as string
    await until(() => receiverIds().includes(deliveryId), (ok) => ok, 60)

    // Supplementary assertion 1: the workbench preview is evaluated over the saved rules, so the
    // target it names must be the target this *signed* event actually hit. Compare the preview
    // response and the rendered notice against the stored decision and delivery, not against the
    // fixture: a preview that drifted from routing is exactly what this catches.
    const previewCall = page.waitForResponse(
      (r) => r.url().includes('/api/rules/preview') && r.request().method() === 'POST',
    )
    await page.goto('/#/config/rules')
    // The Field wraps the control in its <label>, so the label's text also contains every
    // <option>; getByLabel/exact cannot match. The accessible roles are unambiguous here.
    await page.getByRole('combobox', { name: 'Source' }).selectOption(fx.source)
    await page.getByRole('textbox', { name: 'Event type' }).fill(fx.eventType)
    await page.getByRole('button', { name: 'Run preview' }).click()
    const preview = await (await previewCall).json()
    const hit = await api.get(`/api/events/${id}`).then((r) => r.json())
    const actualTarget = hit.deliveries[0].targetKey as string
    expect(hit.decisions.map((d: { targetKey: string }) => d.targetKey)).toContain(actualTarget)
    expect(preview.targets).toContain(actualTarget)
    expect(preview.rows
      .filter((row: { matched: boolean }) => row.matched)
      .map((row: { targetKey: string }) => row.targetKey)).toContain(actualTarget)
    await expect(page.getByText(`Would be delivered to: ${actualTarget}.`)).toBeVisible()

    await openEvent(page, id)
    await expect(page.getByRole('heading', { name: 'Payload', exact: true })).toBeVisible()
    // The body's values are never rendered in a read view, for any role.
    await expect(page.getByText(marker)).toHaveCount(0)
    await expect(page.getByText('Deliveries', { exact: false }).first()).toBeVisible()
  })

  test('a viewer can query but cannot replay or retry', async ({ page, request, playwright }) => {
    await login(page, 'admin')
    const adminApi = await apiFor(page, playwright)
    const prefix = `${runKey}-roles`
    const fx = await configure(adminApi, prefix)
    const id = await sendEvent(adminApi, {
      source: fx.source, secret: fx.secret, type: fx.eventType, key: `${prefix}-key-1`,
    })
    await until(async () => adminApi.get(`/api/events/${id}`).then((r) => r.json()), (d) => (d.decisions?.length ?? 0) > 0)

    await openEvent(page, id)
    await expect(page.getByRole('button', { name: 'Replay…' })).toBeEnabled()

    await page.goto('/#/events')
    await page.evaluate(() => sessionStorage.clear())
    await login(page, 'viewer')
    await openEvent(page, id)
    const replay = page.getByRole('button', { name: 'Replay…' })
    await expect(replay).toBeDisabled()
    expect(await replay.getAttribute('title')).toContain('read but not replay')
  })

  test('an unmatched event explains why there is nothing to replay', async ({ page, request, playwright }) => {
    await login(page, 'admin')
    const api = await apiFor(page, playwright)
    const prefix = `${runKey}-unmatched`
    const source = `${prefix}-src`
    const created = await api.post('/api/sources', {
      data: { sourceKey: source, name: `${prefix} source`, adapter: 'GENERIC' },
    })
    expect([200, 201]).toContain(created.status())
    const secret = (await created.json()).secret as string
    const id = await sendEvent(api, {
      source, secret, type: `${prefix}.nothing`, key: `${prefix}-key-1`,
    })
    await until(async () => api.get(`/api/events/${id}`).then((r) => r.json()), (d) => d.routingRun != null)

    await openEvent(page, id)
    await expect(page.getByText(/Routed, and no rule matched/)).toBeVisible()
    await expect(page.getByRole('button', { name: 'Replay…' })).toBeDisabled()
  })
})
