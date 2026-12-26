import type { Component } from 'vue'
import type { Locale } from './language'

export type BusinessApi = (path: string, write?: { key: string, body: object }) => Promise<Response>
export type Workspace = { path: string, view: Component, label: Record<Locale, string> }

export function destination(path: unknown, base: string) {
  return typeof path === 'string' && base && (path === base ||
    (base === '/orders' && /^\/orders\/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(path)))
    ? path : '/session'
}
