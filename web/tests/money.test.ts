import { expect, it } from 'vitest'
import { amount } from '../shared/money'

it.each(['zh-CN','ja','en'] as const)('formats the original currency in %s', lang => {
  const yen = amount(19500n, 'JPY', lang)
  expect(yen).toMatch(/[¥￥]19,500$/)
  expect(amount(7500n, 'JPY', lang)).toContain('7,500')
  expect(amount(-5n, 'USD', lang)).toMatch(/-.*0\.05$/)
  expect(amount(1234567890123456789n, 'USD', lang)).toContain('12,345,678,901,234,567.89')
})
