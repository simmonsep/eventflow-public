import { expect, test, type APIRequestContext } from '@playwright/test'
import { apiFor, configure, login, openEvent, runKey, sendEvent, until } from './helpers'

const RECEIVER = process.env.PW_RECEIVER_URL ?? 'http://127.0.0.1:9009'

async function control(request: APIRequestContext, fail: boolean) {
  const response = await request.post(`${RECEIVER}/control?fail=${fail ? 1 : 0}`)
  expect(response.status()).toBe(200)
}

test.describe('failure, retry and replay', () => {
  test('a failed delivery keeps its id across a retry; a replay creates a new one', async ({ page, request, playwright }) => {
    await login(page, 'admin')
    const api = await apiFor(page, playwright)
    const prefix = `${runKey}-recover`
    const fx = await configure(api, prefix)
    // Fail first, then let the operator recover it from the UI.
    await control(request, true)
    const id = await sendEvent(api, { source: fx.source, secret: fx.secret, type: fx.eventType, key: `${prefix}-key-1` })
    await until(async () => api.get(`/api/events/${id}`).then((r) => r.json()),
      (d) => d.deliveries?.some((x: { status: string }) => x.status === 'FAILED'))
    const failed = await api.get(`/api/events/${id}`).then((r) => r.json())
    const deliveryId = failed.deliveries[0].id as string

    await control(request, false)
    await openEvent(page, id)
    await page.getByRole('button', { name: 'Retry' }).first().click()
    await page.getByRole('button', { name: 'Retry now' }).click()
    await until(async () => api.get(`/api/events/${id}`).then((r) => r.json()),
      (d) => d.deliveries?.some((x: { id: string; status: string }) => x.id === deliveryId && x.status === 'SUCCEEDED'))

    // The retry kept the delivery id; the replay deliberately makes a new one.
    const before = await api.get(`/api/events/${id}`).then((r) => r.json())
    expect(before.deliveries.map((d: { id: string }) => d.id)).toContain(deliveryId)

    await page.getByRole('button', { name: 'Replay…' }).click()
    const confirm = page.getByRole('button', { name: /Replay|Confirm|Create/ }).last()
    const replayCall = page.waitForRequest(
      (r) => r.url().includes(`/api/events/${id}/replay`) && r.method() === 'POST',
    )
    const replayAnswer = page.waitForResponse(
      (r) => r.url().includes(`/api/events/${id}/replay`) && r.request().method() === 'POST',
    )
    await confirm.click()
    const submitted = (await replayCall).postDataJSON() as { reason: string; idempotencyKey: string }
    const created = await (await replayAnswer).json()
    expect(submitted.idempotencyKey).toBeTruthy()
    await until(async () => api.get(`/api/events/${id}`).then((r) => r.json()),
      (d) => (d.replays?.length ?? 0) >= 1)
    const after = await api.get(`/api/events/${id}`).then((r) => r.json())
    expect(after.deliveries.length).toBeGreaterThan(before.deliveries.length)
    expect(after.deliveries.some((d: { id: string; replayBatchId?: string }) => d.replayBatchId)).toBeTruthy()

    // Supplementary assertion 2: the same idempotency key returns the same batch and creates no
    // second delivery. The workbench disables Confirm once a result is shown, so the second
    // submission goes through the authenticated API using the exact key the dialog just sent.
    // The server's field is `existingBatch` (ReplayService.ReplayResult), not `reused`.
    const duplicate = await api.post(`/api/events/${id}/replay`, {
      data: { reason: submitted.reason, idempotencyKey: submitted.idempotencyKey },
    })
    const duplicateBody = await duplicate.text()
    expect(duplicate.status(), duplicateBody).toBe(200)
    const reused = JSON.parse(duplicateBody)
    expect(reused.batchId).toBe(created.batchId)
    expect(reused.existingBatch).toBe(true)
    expect(reused.deliveryCount).toBe(created.deliveryCount)
    const afterDuplicate = await api.get(`/api/events/${id}`).then((r) => r.json())
    expect(afterDuplicate.deliveries.length).toBe(after.deliveries.length)
    expect(afterDuplicate.replays.length).toBe(after.replays.length)
    expect(afterDuplicate.deliveries.filter((d: { replayBatchId?: string }) => d.replayBatchId)).toHaveLength(1)
  })

  test('the same idempotency key never creates a second event or replay batch', async ({ playwright }) => {
    const context = await playwright.request.newContext({ baseURL: 'http://127.0.0.1:3192' })
    const loginResponse = await context.post('/api/auth/login', { data: { username: process.env.EVENTFLOW_ADMIN_USER ?? 'admin', password: process.env.EVENTFLOW_ADMIN_PASSWORD ?? '' } })
    expect(loginResponse.status()).toBe(200)
    const token = (await loginResponse.json()).token
    const api = await playwright.request.newContext({ baseURL: 'http://127.0.0.1:3192', extraHTTPHeaders: { Authorization: `Bearer ${token}` } })

    const prefix = `${runKey}-dup`
    const source = `${prefix}-src`
    const created = await api.post('/api/sources', {
      data: { sourceKey: source, name: `${prefix} source`, adapter: 'GENERIC' },
    })
    expect([200, 201]).toContain(created.status())
    const secret = (await created.json()).secret as string
    const key = `${prefix}-same-key`
    const body = { hello: 'same-payload', seq: 7 }
    const first = await sendEvent(api, { source, secret, type: `${prefix}.event`, key, body })
    // A true duplicate (same body, same key) is acknowledged without a second event.
    const duplicate = await sendEvent(api, { source, secret, type: `${prefix}.event`, key, body, expect: 200 })
    expect(duplicate).toBe(first)
    // Both acceptances name the same stored event, so no second event was created.
    const stored = await api.get(`/api/events/${first}`)
    expect(stored.status()).toBe(200)
  })
})
