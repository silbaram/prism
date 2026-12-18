export interface BrowserConfig {
  readonly viewId: string
  readonly routes: readonly string[]
}

export type CollectionStatus = 'ACCEPTED' | 'DUPLICATE' | 'QUEUED' | 'REJECTED' | 'RETRY'

export interface BrowserView {
  readonly config: BrowserConfig
  collect(signal: unknown, consent: boolean): Promise<CollectionStatus>
}

export type Settings = Record<string, string | boolean | number>
type Value<V> = V extends string ? string : V extends number ? number : boolean
type Values<T extends Settings> = { [K in keyof T]: Value<T[K]> }

export interface Decision {
  readonly userId: string
  readonly experimentKey: string
  readonly variant: string
  readonly configVersion: string
  readonly exposureEventId: string
}

export type Evaluation<T extends Settings> = { values: Values<T> } & (
  | { source: 'EXPERIMENT'; reason: 'ASSIGNED'; decision: Decision }
  | { source: 'LIVE' | 'DEFAULT'; reason: 'NO_ACTIVE_EXPERIMENT' | 'NOT_ELIGIBLE' | 'SETTINGS_MISMATCH'; decision: null }
  | { source: 'DEFAULT'; reason: 'UNAVAILABLE' | 'INVALID_RESPONSE'; decision: null; httpStatus: number | null }
)

export interface Revenue {
  amountMinor: number
  currency: string
  purchaseEventId?: string
  itemCount?: number
}

export interface Exposure {
  readonly decision: Decision
  readonly timestamp: string
}

export interface Conversion extends Exposure {
  readonly eventId: string
  readonly eventName: string
  readonly revenue?: Revenue
}

export type EventResult =
  | { status: 'SKIPPED'; eventId: null }
  | { status: 'ACCEPTED' | 'DUPLICATE' | 'QUEUED' | 'REJECTED' | 'RETRY'; eventId: string;
      message?: string | null; httpStatus?: number | null }

export type IdentityResolution =
  | { status: 'RESOLVED'; userId: string }
  | { status: 'CONFLICT' }
  | { status: 'UNAVAILABLE'; httpStatus: number | null }

export function newAnonymousId(): string

export interface Prism {
  resolveIdentity(input: { accountId: string; anonymousId?: string }): Promise<IdentityResolution>
  evaluate<T extends Settings>(request: {
    userId: string
    featureKey: string
    defaults: T
    attributes?: Record<string, unknown>
  }): Promise<Evaluation<T>>
  browserView(decision: Decision | null, options: { routes: readonly string[] }): BrowserView | null
  send(event: Exposure | Conversion | null): Promise<EventResult>
}

export function createPrism(options: { baseUrl: string; apiKey: string; timeoutMs?: number }): Prism
export function exposure(decision: Decision | null, timestamp?: string): Exposure | null
export function conversion(decision: Decision | null, options: {
  eventName: string
  eventId?: string
  timestamp?: string
  revenue?: Revenue
}): Conversion | null
