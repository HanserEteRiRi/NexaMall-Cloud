import { createI18n } from 'vue-i18n'
import type { Area } from './types'

export const languages = { 'zh-CN': '简体中文', ja: '日本語', en: 'English' } as const
export type Locale = keyof typeof languages
export const isLocale = (s: string | null): s is Locale => s !== null && Object.hasOwn(languages, s)

const zh = {
  devices: '管理登录设备', checking: '正在确认登录状态…', online: '已登录，当前会话有效', check: '检查登录状态', existing: '继续已有会话',
  checkFailed: '暂时无法确认登录状态', denied: '请重新登录', unavailable: '服务暂时不可用，请稍后重试。', limited: '请求频繁，请稍后重试。',
  buyer: '买家中心', merchant: '商家中心', platform: '平台管理',
  buyerTitle: '我的账号', merchantTitle: '商家账号', platformTitle: '管理员账号',
  buyerText: '登录后，查看个人账号并管理已登录的设备。',
  merchantText: '使用商家账号登录，管理你的登录设备和安全设置。',
  platformText: '仅限获得邀请的管理员访问。登录时需验证动态口令。',
  language: '切换语言', home: '返回首页', missing: '找不到这个页面',
  missingText: '请检查地址，或返回当前入口。', interrupted: '登录未完成',
  retry: '请从当前入口重新发起登录。', info: '账号说明', access: '登录与设备',
  privacy: '账号安全', signIn: '登录', create: '创建账号', accept: '接受邀请',
}
export type Copy = typeof zh
const ja: Copy = {
  devices: '端末を管理', checking: 'ログイン状態を確認中…', online: 'ログイン中です', check: 'ログイン状態を確認', existing: 'ログイン済みのアカウントで続ける',
  checkFailed: 'ログイン状態を確認できません', denied: '再度ログインしてください', unavailable: '現在利用できません。後ほどお試しください。', limited: 'リクエストが多すぎます。しばらくお待ちください。',
  buyer: '購入者センター', merchant: '出店者センター', platform: '管理者ポータル',
  buyerTitle: 'マイアカウント', merchantTitle: '出店者アカウント', platformTitle: '管理者アカウント',
  buyerText: 'ログインしてアカウントやログイン中の端末を管理できます。',
  merchantText: '出店者アカウントでログインし、端末とセキュリティ設定を管理できます。',
  platformText: '招待された管理者のみ利用できます。ログインには認証アプリのコードが必要です。',
  language: '言語を変更', home: 'トップに戻る', missing: 'ページが見つかりません',
  missingText: 'アドレスを確認するか、トップに戻ってください。', interrupted: 'ログインが完了していません',
  retry: 'トップからログインし直してください。', info: 'アカウントについて', access: 'ログインと端末',
  privacy: 'セキュリティ', signIn: 'ログイン', create: '新規登録', accept: '招待を受ける',
}
const en: Copy = {
  devices: 'Manage devices', checking: 'Checking your session…', online: 'Signed in · Session active', check: 'Check session', existing: 'Continue existing session',
  checkFailed: 'Unable to check your session', denied: 'Sign in again', unavailable: 'Service unavailable. Please try again later.', limited: 'Too many requests. Please try again later.',
  buyer: 'Buyer center', merchant: 'Merchant center', platform: 'Platform console',
  buyerTitle: 'My account', merchantTitle: 'Merchant account', platformTitle: 'Administrator access',
  buyerText: 'Sign in to view your account and manage your devices.',
  merchantText: 'Sign in with your merchant account to manage devices and security settings.',
  platformText: 'Only invited administrators can sign in. You’ll need a code from your authenticator app.',
  language: 'Change language', home: 'Back to home', missing: 'Page not found',
  missingText: 'Check the address or return to the homepage.', interrupted: 'Sign-in interrupted',
  retry: 'Start again from this portal to sign in.', info: 'About your account', access: 'Sign-in and devices',
  privacy: 'Account security', signIn: 'Sign in', create: 'Create account', accept: 'Accept invitation',
}

export const messages = { 'zh-CN': zh, ja, en }
export function language(area: Area, initial?: Locale) {
  const key = 'nexamall.language.' + area
  let stored: string | null = null
  try { stored = localStorage.getItem(key) } catch { /* A blocked preference store is optional. */ }
  const locale = initial ?? (isLocale(stored) ? stored : 'zh-CN')
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, messages })
  function apply(value: Locale) {
    document.documentElement.lang = value
    document.title = messages[value][area] + ' · NexaMall'
    try { localStorage.setItem(key, value) } catch { /* Keep the in-memory choice. */ }
  }
  apply(locale)
  return { i18n, apply }
}
