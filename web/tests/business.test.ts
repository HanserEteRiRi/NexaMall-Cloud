import { expect, it } from 'vitest'
import { destination } from '../shared/business'

it('resumes only this registered workspace or a canonical order detail', () => {
  const order = '/orders/7c5389c1-7495-4560-8485-9b5fbab4d727'
  expect(destination(order, '/orders')).toBe(order)
  expect(destination('/orders', '/orders')).toBe('/orders')
  for (const value of [order + '?token', order + '#fragment', '/orders//other', '/orders/..',
    'https://example.com', '//example.com', '/connect', undefined, {}, '']) {
    expect(destination(value, '/orders')).toBe('/session')
  }
  expect(destination(order, '/merchant')).toBe('/session')
  expect(destination(order, '')).toBe('/session')
})
