import { createPrism, exposure, conversion, type Decision } from '@silbaram/prism'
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
await prism.send(conversion(decision, { eventName: 'purchase', revenue: { amountMinor: 3250, currency: 'USD' } }))
// @ts-expect-error a conversion requires a named event
conversion(decision, {})
const ref: RefCallback<HTMLDivElement> = usePrismExposure('page-1', id => id.toUpperCase())
