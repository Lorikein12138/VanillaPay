export function successRate(paid: number, expired: number): number | null {
  return paid + expired === 0 ? null : paid / (paid + expired)
}

export function amountChange(currentCents: number, previousCents: number): number | null {
  return previousCents === 0 ? null : (currentCents - previousCents) / previousCents
}

export function relativeTime(timestamp: string, now: Date, language: string) {
  const seconds = Math.min(0, Math.round((Date.parse(timestamp) - now.getTime()) / 1000))
  const formatter = new Intl.RelativeTimeFormat(language, { numeric: 'auto' })
  for (const [unit, size] of [['day', 86400], ['hour', 3600], ['minute', 60], ['second', 1]] as const) {
    if (Math.abs(seconds) >= size || unit === 'second') return formatter.format(Math.round(seconds / size), unit)
  }
}
