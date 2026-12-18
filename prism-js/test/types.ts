import { newAnonymousId, createPrism, exposure, conversion, type Decision } from '@silbaram/prism'
import { usePrismExposure } from '@silbaram/prism/react'
import type { RefCallback } from 'react'

const prism = createPrism({ baseUrl: 'https://prism.example', apiKey: 'server-only' })
const result = await prism.evaluate({
  userId: 'user-1', featureKey: 'checkout.summary',
  defaults: { layout: 'standard', quantity: 1, enabled: false } as const
})
const decision: Decision | null = result.decision
if (result.source === 'EXPERIMENT') result.decision.experimentKey.toUpperCase()
const layout: string = result.values.layout
const enabled: boolean = result.values.enabled
const quantity: number = result.values.quantity
// @ts-expect-error an override need not match the default literal
const literal: 'standard' = result.values.layout
// @ts-expect-error unknown setting
result.values.missing
await prism.send(exposure(decision))
await prism.send(conversion(decision, { eventName: 'purchase', revenue: { amountMinor: 3250, currency: 'USD', itemCount: 3 } }))
// @ts-expect-error a conversion requires a named event
conversion(decision, {})
const ref: RefCallback<HTMLDivElement> = usePrismExposure('page-1', id => id.toUpperCase())

const identity = await prism.resolveIdentity({ accountId: 'customer-1', anonymousId: newAnonymousId() })
if (identity.status === 'RESOLVED') identity.userId.toUpperCase()
// @ts-expect-error conflict or unavailable must not be used to assign a visitor
identity.userId

import { observePrism } from '@silbaram/prism/browser'
const browserView = prism.browserView(decision, { routes: ['/checkout', '/orders/:id'] })
const tracker = observePrism({ view: browserView?.config ?? null, element: document.body, endpoint: '/events' })
tracker.setConsent(true)
tracker.stop()
if (browserView) {
  await browserView.collect({}, true)
  // @ts-expect-error server consent is mandatory
  await browserView.collect({})
  // @ts-expect-error public configuration must never contain the assignment
  browserView.config.decision
}
