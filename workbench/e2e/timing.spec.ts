import { expect, test, type APIRequestContext, type Page, type Playwright } from '@playwright/test'
import { adminApi, configure, login, runKey, sendEvent, until } from './helpers'

/**
 * Workbench timing paths, deliberately separated from the real-link suite.
 *
 * These four cases do not measure a delivery. They control the read transport (and, for the
 * polling case, the clock) so a race can be produced on demand: a response held until after its
 * caller has cancelled, or 180 seconds of polling in a few milliseconds. Login, the session and
 * every write still go to the real application; only GET /api/events/<id> is answered by a stub
 * built from a real event detail. The stub intentionally ignores AbortSignal: native fetch would
 * drop a cancelled request, and the race under test is exactly a late answer that is not dropped.
 *
 * No assertion here says anything about the delivery pipeline. Those are in workflow.spec.ts and
 * recovery.spec.ts.
 */

const RECEIVER = process.env.PW_RECEIVER_URL ?? 'http://127.0.0.1:9009'

interface ControlledRead {
  path: string
  /** One body per request; the last one repeats. */
  bodies: unknown[]
  /** Gate name that requests from `gateFrom` onwards wait on. */
  gate?: string
  gateFrom?: number
  status?: number
}

interface TimingWindow {
  counts: Record<string, number>
  served: Record<string, number>
  gates: Record<string, { promise: Promise<void>; release: () => void }>
}

declare global {
  interface Window {
    __pwTiming?: TimingWindow
  }
}

/** Installs the transport stub before the first document is created. */
async function installControlledReads(page: Page, reads: ControlledRead[], gates: string[] = []) {
  await page.addInitScript(
    (arg: { reads: ControlledRead[]; gates: string[] }) => {
      const state: TimingWindow = { counts: {}, served: {}, gates: {} }
      for (const name of arg.gates) {
        let release = () => {}
        const promise = new Promise<void>((resolve) => {
          release = resolve
        })
        state.gates[name] = { promise, release }
      }
      window.__pwTiming = state

      const native = window.fetch.bind(window)
      window.fetch = ((input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
        const raw = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
        const path = new URL(raw, window.location.origin).pathname
        const rule = arg.reads.find((item) => item.path === path)
        if (!rule) return native(input, init) // login, me, diagnoses and every write stay real

        const index = state.counts[path] ?? 0
        state.counts[path] = index + 1
        const body = rule.bodies[Math.min(index, rule.bodies.length - 1)]
        const held = rule.gate && (rule.gateFrom ?? 1) <= index + 1
        // init.signal is deliberately ignored: a cancelled read must be able to answer late.
        const ready = held ? state.gates[rule.gate!].promise : Promise.resolve()
        return ready.then(() => {
          state.served[path] = (state.served[path] ?? 0) + 1
          return new Response(JSON.stringify(body), {
            status: rule.status ?? 200,
            headers: { 'content-type': 'application/json' },
          })
        })
      }) as typeof fetch
    },
    { reads, gates },
  )
}

function readCount(page: Page, path: string): Promise<number> {
  return page.evaluate((key) => window.__pwTiming?.counts[key] ?? 0, path)
}

function servedCount(page: Page, path: string): Promise<number> {
  return page.evaluate((key) => window.__pwTiming?.served[key] ?? 0, path)
}

function releaseGate(page: Page, name: string): Promise<void> {
  return page.evaluate((key) => window.__pwTiming!.gates[key].release(), name)
}

function hashTo(page: Page, hash: string): Promise<void> {
  // A same-document hash change. A full reload would discard both the stub's gates and the
  // component instance whose stale-response guard we are testing.
  return page.evaluate((next) => { window.location.hash = next }, hash)
}

/** A copy of a real event detail, with only the fields a timing case needs changed. */
function retype(detail: unknown, eventType: string, deliveryStatus?: string): Record<string, unknown> {
  const copy = JSON.parse(JSON.stringify(detail)) as Record<string, any>
  copy.event.eventType = eventType
  if (deliveryStatus && copy.deliveries?.[0]) copy.deliveries[0].status = deliveryStatus
  return copy
}

async function control(request: APIRequestContext, fail: boolean) {
  const response = await request.post(`${RECEIVER}/control?fail=${fail ? 1 : 0}`)
  expect(response.status()).toBe(200)
}

/** One real event with one real, settled delivery; the fixture for the polling and conflict cases. */
async function realDelivery(playwright: Playwright, prefix: string) {
  const api = await adminApi(playwright)
  await control(api, false)
  const fx = await configure(api, prefix)
  const id = await sendEvent(api, {
    source: fx.source, secret: fx.secret, type: fx.eventType, key: `${prefix}-key-1`,
  })
  const detail = await until(
    async () => api.get(`/api/events/${id}`).then((r) => r.json()),
    (d: any) => d.deliveries?.some((item: { status: string }) => item.status === 'SUCCEEDED'),
  )
  return { api, id, detail: detail as any, deliveryId: detail.deliveries[0].id as string }
}

test.describe('workbench, controlled timing', () => {
  test('two concurrent reads of one event share one request and one answer', async ({ page, playwright }) => {
    const prefix = `${runKey}-merge`
    const { id, detail } = await realDelivery(playwright, prefix)
    const path = `/api/events/${id}`
    const first = retype(detail, `PW-MERGE-OLD-${prefix}`, 'PENDING')
    const shared = retype(detail, `PW-MERGE-SHARED-${prefix}`, 'SUCCEEDED')

    // Request 1 = the page's own load; request 2 = the live poll, held so the read stays in flight.
    await installControlledReads(page, [{ path, bodies: [first, shared], gate: 'merge', gateFrom: 2 }], ['merge'])
    await login(page, 'admin')
    await hashTo(page, `#/events/${id}`)
    await expect(page.getByRole('heading', { level: 1 })).toContainText('PW-MERGE-OLD')

    await expect.poll(() => readCount(page, path), { timeout: 15_000 }).toBeGreaterThanOrEqual(2)
    // A manual refresh asks the same question while the poll is still waiting. sharedGet must
    // attach to the in-flight read rather than issue a third network request.
    await page.getByRole('button', { name: 'Refresh' }).click()
    await page.waitForTimeout(250)
    expect(await readCount(page, path)).toBe(2)

    await releaseGate(page, 'merge')
    await expect(page.getByRole('heading', { level: 1 })).toContainText('PW-MERGE-SHARED')
    expect(await servedCount(page, path)).toBe(2)
    expect(await readCount(page, path)).toBe(2)
    await expect(page.getByRole('heading', { level: 1 })).not.toContainText('PW-MERGE-OLD')
  })

  test('a late answer for the previous event does not repaint the current one', async ({ page, playwright }) => {
    const prefix = `${runKey}-stale`
    const api = await adminApi(playwright)
    const source = `${prefix}-src`
    const created = await api.post('/api/sources', {
      data: { sourceKey: source, name: `${prefix} source`, adapter: 'GENERIC' },
    })
    expect([200, 201]).toContain(created.status())
    const secret = (await created.json()).secret as string
    const idA = await sendEvent(api, { source, secret, type: `${prefix}.a`, key: `${prefix}-a` })
    const idB = await sendEvent(api, { source, secret, type: `${prefix}.b`, key: `${prefix}-b` })
    const detailA = await api.get(`/api/events/${idA}`).then((r) => r.json())
    const detailB = await api.get(`/api/events/${idB}`).then((r) => r.json())
    const pathA = `/api/events/${idA}`
    const pathB = `/api/events/${idB}`

    await installControlledReads(page, [
      { path: pathA, bodies: [retype(detailA, `PW-STALE-${prefix}`)], gate: 'stale' },
      { path: pathB, bodies: [retype(detailB, `PW-FRESH-${prefix}`)] },
    ], ['stale'])
    await login(page, 'admin')
    await hashTo(page, `#/events/${idA}`)
    await expect.poll(() => readCount(page, pathA), { timeout: 15_000 }).toBe(1)

    // Navigate away before A has any answer, then let B's real load paint the page.
    await hashTo(page, `#/events/${idB}`)
    await expect(page.getByRole('heading', { level: 1 })).toContainText('PW-FRESH')

    await releaseGate(page, 'stale')
    await expect.poll(() => servedCount(page, pathA), { timeout: 15_000 }).toBe(1)
    await page.waitForTimeout(200)
    expect(await page.evaluate(() => window.location.hash)).toBe(`#/events/${idB}`)
    await expect(page.getByRole('heading', { level: 1 })).toContainText('PW-FRESH')
    await expect(page.getByText(`PW-STALE-${prefix}`)).toHaveCount(0)
  })

  test('a live page stops asking at the polling deadline but keeps its manual refresh', async ({ page, playwright }) => {
    const prefix = `${runKey}-poll`
    const { id, detail } = await realDelivery(playwright, prefix)
    const path = `/api/events/${id}`
    const marker = `PW-POLL-${prefix}`

    await page.clock.install()
    await installControlledReads(page, [{ path, bodies: [retype(detail, marker, 'PENDING')] }])
    await login(page, 'admin')
    await hashTo(page, `#/events/${id}`)
    await expect(page.getByRole('heading', { level: 1 })).toContainText(marker)

    // The next tick is scheduled from inside an async continuation, so one long runFor() only
    // fires the timer that was already due. Step the clock instead: each 3 s step lets the page
    // flush its microtasks and reschedule, which is what proves the loop is really repeating.
    for (let step = 0; step < 5; step++) await page.clock.runFor(3_000)
    expect(await readCount(page, path)).toBeGreaterThanOrEqual(4)

    // Jump past the 180 s bound. The next tick must give up instead of rescheduling forever.
    await page.clock.fastForward(180_000)
    const settled = await readCount(page, path)
    await page.clock.runFor(60_000)
    expect(await readCount(page, path)).toBe(settled)

    // The page still shows what it last read and the operator can still ask once, by hand.
    await expect(page.getByRole('heading', { level: 1 })).toContainText(marker)
    await page.getByRole('button', { name: 'Refresh' }).click()
    await expect.poll(() => readCount(page, path), { timeout: 15_000 }).toBe(settled + 1)
  })

  test('a refused retry is shown as a conflict, not swallowed or treated as a 401', async ({ page, playwright }) => {
    const prefix = `${runKey}-conflict`
    const { id, detail, deliveryId } = await realDelivery(playwright, prefix)
    const path = `/api/events/${id}`

    // The stub makes the row look retryable. The server knows the delivery is already SUCCEEDED,
    // so the operator's press produces a genuine 409 from DeliveryController, not a stubbed write.
    await installControlledReads(page, [{ path, bodies: [retype(detail, `PW-CONFLICT-${prefix}`, 'FAILED')] }])
    await login(page, 'admin')
    await hashTo(page, `#/events/${id}`)
    await expect(page.getByRole('button', { name: 'Retry' }).first()).toBeEnabled()

    await page.getByRole('button', { name: 'Retry' }).first().click()
    const refused = page.waitForResponse(
      (response) => response.url().includes(`/api/deliveries/${deliveryId}/retry`) && response.status() === 409,
    )
    await page.getByRole('button', { name: 'Retry now' }).click()
    await refused

    const alert = page.getByRole('alert')
    await expect(alert).toContainText('That was refused by the server')
    await expect(page.getByText(/Requeued as round/)).toHaveCount(0)
    // A conflict is a fact about the delivery, not an expired session: the sign-in form stays away.
    await expect(page.getByLabel('Username')).toHaveCount(0)
  })
})
