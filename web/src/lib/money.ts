// Parse the decimal string directly: avoid floating point rounding of yuan.
export function yuanToCents(value: string): number | null {
  if (!/^\d+(\.\d{1,2})?$/.test(value)) return null
  const [yuan = '', fraction = ''] = value.split('.')
  const cents = Number(yuan) * 100 + Number(fraction.padEnd(2, '0'))
  return Number.isSafeInteger(cents) ? cents : null
}
export function centsToYuan(value: number) { return (value / 100).toFixed(2) }

export function money(cents: number, language: string) {
  return new Intl.NumberFormat(language, { style: 'currency', currency: 'CNY', currencyDisplay: 'narrowSymbol' }).format(cents / 100)
}
