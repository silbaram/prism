import type { BrowserConfig, CollectionStatus } from './server.js'
export type { BrowserConfig, CollectionStatus } from './server.js'

export function observePrism(options: {
  view: BrowserConfig | null
  element: Element
  endpoint: string
  consent?: boolean
  onResult?: (type: 'exposure' | 'page_view', status: CollectionStatus | 'DROPPED') => void
}): { setConsent(granted: boolean): void; stop(): void }
