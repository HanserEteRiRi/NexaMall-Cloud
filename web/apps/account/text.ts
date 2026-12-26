const zh = {
  email: '邮箱地址', password: '密码', busy: '正在验证…', otp: '动态口令', verify: '验证',
  denied: '登录未完成，请检查填写的信息后重试。', offline: '服务暂时不可用，请稍后重试。',
  expired: '登录已过期，请重新登录。', limited: '请求过于频繁，请稍后重试。',
  invalid: '请完整填写邮箱和密码。', continue: '继续', back: '返回',
}
type Text = typeof zh
const ja: Text = {
  email: 'メールアドレス', password: 'パスワード', busy: '確認中…', otp: '認証アプリのコード', verify: '確認',
  denied: 'ログインできませんでした。入力内容を確認してください。', offline: '現在利用できません。しばらくしてからお試しください。',
  expired: 'セッションが切れました。再度ログインしてください。', limited: 'リクエストが多すぎます。しばらくお待ちください。',
  invalid: 'メールアドレスとパスワードを入力してください。', continue: '続ける', back: '戻る',
}
const en: Text = {
  email: 'Email address', password: 'Password', busy: 'Verifying…', otp: 'Authenticator code', verify: 'Verify',
  denied: 'Sign-in failed. Check your details and try again.', offline: 'Service unavailable. Please try again later.',
  expired: 'Session expired. Please sign in again.', limited: 'Too many requests. Please try again later.',
  invalid: 'Enter your email and password.', continue: 'Continue', back: 'Back',
}
export const accountText = { 'zh-CN': zh, ja, en }
