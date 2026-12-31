import type { ReceiptFilters } from '@/app/portal-filters'
import { yuanToCents } from '@/lib/money'
import { readRFC3339 } from '@/lib/date-time'
import type { QueryClient } from '@tanstack/react-query'
import type { components } from '@/api/schema'

export type Schema = components['schemas']
export function receiptSearch(search: Record<string, unknown>): ReceiptFilters {
  const result: ReceiptFilters = {}
  for (const key of ['start', 'end', 'channel', 'match_state'] as const) {
    const value = search[key]
    const parsed = typeof value === 'string' ? value.trim() : ''
    const valid = key === 'start' || key === 'end' ? readRFC3339(parsed) : parsed
    if (valid) result[key] = valid
  }
  return result
}

export function collectionInput(ttl: string, amount: string, direction: string, bounds: Schema['SettingsCollectionSettings']['bounds']): Omit<Schema['SettingsSaveCollectionRequest'], 'expected_version'> | null {
  const seconds = ttl === '' ? null : Number(ttl)
  const cents = amount === '' ? null : yuanToCents(amount)
  if (seconds !== null && (!/^\d+$/.test(ttl) || !Number.isSafeInteger(seconds) || seconds < 60 || seconds > Math.min(86400, bounds.ttl_max_seconds))) return null
  if (amount !== '' && (cents === null || cents < Math.max(0, bounds.float_min_cents) || cents > Math.min(999, bounds.float_max_cents))) return null
  if (direction !== '' && direction !== 'up' && direction !== 'down') return null
  return { order_ttl_seconds: seconds, float_limit_cents: cents, float_direction: direction || null }
}
export function uploadError(file: File) {
  if (!['image/png', 'image/jpeg'].includes(file.type)) return 'polish.onlyPngAndJpegImagesAreSupported'
  if (!file.size || file.size > 5 * 1024 * 1024) return 'polish.theImageMustBeNonemptyAndNo'
  return null
}

export async function invalidateCollection(client: QueryClient, name: string) {
  await Promise.all(['collection', 'codes', 'device', 'receipts', 'orders', 'order', 'integration', 'stats'].map((part) => client.invalidateQueries({ queryKey: ['merchant', name, part] })))
}
export const unmatchedReasons: Record<string, 'polish.noMatchingOrderFound' | 'polish.merchantSuspended' | 'polish.orderExpired'> = { no_matching_order: 'polish.noMatchingOrderFound', merchant_banned: 'polish.merchantSuspended', expired: 'polish.orderExpired' }

export function validWhitelist(entries: string[], enabled: boolean) {
  if (entries.length > 100 || (enabled && !entries.length)) return false
  return entries.every((entry) => {
    const [address = '', prefix, extra] = entry.split('/')
    if (extra !== undefined) return false
    const ipv4 = /^(\d{1,3}\.){3}\d{1,3}$/.test(address) && address.split('.').every((part) => Number(part) <= 255)
    // A basic IPv6 shape check; the server performs complete netip validation.
    const ipv6 = address.includes(':') && /^[\da-f:.]+$/i.test(address)
    return (ipv4 || ipv6) && (prefix === undefined || (/^\d+$/.test(prefix) && Number(prefix) <= (ipv4 ? 32 : 128)))
  })
}
