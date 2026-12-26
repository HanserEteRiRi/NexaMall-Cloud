import type { BusinessApi } from './business'
import type { Locale } from './language'

class Failure extends Error {
  constructor(readonly status: number) { super('Request failed') }
}
export async function result<T>(response: Response): Promise<T> {
  if (response.status !== 200) throw new Failure(response.status)
  return response.json() as Promise<T>
}
export async function read<T>(api: BusinessApi, path: string): Promise<T> {
  return result<T>(await api(path))
}

// Each instance belongs to one form in the current session. Keep the key in
// memory across a lost response, but never retry a write automatically.
export function intent(api: BusinessApi) {
  let last: { fingerprint: string, key: string } | undefined
  let sending = false
  return {
    clear() { last = undefined },
    async send<T>(path: string, body: object): Promise<T> {
      if (sending) throw new Failure(409)
      const fingerprint = JSON.stringify([path, body])
      if (last?.fingerprint !== fingerprint) last = { fingerprint, key: crypto.randomUUID() }
      sending = true
      try {
        const payload = await result<T>(await api(path, { body, key: last.key }))
        last = undefined
        return payload
      } finally { sending = false }
    },
  }
}

export const statusOf = (error: unknown) => error instanceof Failure ? error.status : 0
const messages: Record<number, Record<Locale, string>> = {
  400: { 'zh-CN': '资料不符合要求，请检查后再提交。', ja: '入力内容を確認してください。', en: 'Check the submitted details.' },
  401: { 'zh-CN': '会话已失效，请重新登录。', ja: '再度ログインしてください。', en: 'Sign in again.' },
  403: { 'zh-CN': '当前账号没有这项权限，请刷新核对。', ja: 'この操作の権限がありません。更新してください。', en: 'You no longer have permission. Refresh to check access.' },
  404: { 'zh-CN': '记录不存在或已不可见。', ja: '該当する情報を表示できません。', en: 'This record is missing or no longer visible.' },
  409: { 'zh-CN': '状态或版本已变更，请刷新核对后再操作。', ja: '状態が変更されました。更新して確認してください。', en: 'The version or status has changed. Refresh and check the result.' },
  429: { 'zh-CN': '请求过于频繁，请稍后重试。', ja: 'しばらく待ってから再試行してください。', en: 'Too many requests. Try again later.' },
}
const unknown = {
  'zh-CN': '暂时无法确认结果。请刷新核对，或保持内容不变重试。',
  ja: '結果を確認できません。更新して確認するか、同じ内容で再試行してください。',
  en: 'Could not confirm the result. Refresh to check or retry without changing the details.',
}
export const failure = (error: unknown, locale: Locale) => (messages[statusOf(error)] ?? unknown)[locale]
