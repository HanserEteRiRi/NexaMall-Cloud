import type { Locale } from './language'

// Keep the source currency and its fraction digits. No FX or floating point rescaling.
export function amount(minor: bigint, currency: string, locale: Locale): string {
  const format = new Intl.NumberFormat(locale, { style: 'currency', currency })
  const digits = format.resolvedOptions().maximumFractionDigits ?? 0
  const sign = minor < 0n ? '-' : ''
  const raw = (minor < 0n ? -minor : minor).toString().padStart(digits + 1, '0')
  const value = digits ? raw.slice(0, -digits) + '.' + raw.slice(-digits) : raw
  return format.format((sign + value) as `${number}`)
}
