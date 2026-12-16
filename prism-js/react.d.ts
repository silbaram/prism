import type { RefCallback } from 'react'

export function usePrismExposure<T extends Element = HTMLElement>(
  viewId: string | null, onVisible: (viewId: string) => void
): RefCallback<T>
