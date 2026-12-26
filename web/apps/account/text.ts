const zh = {
  byPassword: '密码登录', byMail: '邮箱验证码', mailCode: '8 位邮箱验证码', show: '显示密码', hide: '隐藏密码',
  mailHint: '如账号可用，验证码将发送到你的邮箱。', sendCode: '获取验证码', forgot: '忘记密码？',
  factorSettings: '动态口令设置', bind: '绑定验证器', disable: '停用动态口令', formatEmail: '请输入有效的邮箱地址。',
  formatCode: '请按指定的位数输入数字。', wrongCode: '验证码不正确或已失效，请重新验证。',
  email: '邮箱地址', password: '密码', busy: '正在验证…', otp: '动态口令', verify: '验证',
  denied: '登录未完成，请检查填写的信息后重试。', offline: '服务暂时不可用，请稍后重试。',
  expired: '登录已过期，请重新登录。', limited: '请求过于频繁，请稍后重试。',
  invalid: '请完整填写邮箱和密码。', continue: '继续', back: '返回',
}
type Text = typeof zh
const ja: Text = {
  byPassword: 'パスワード', byMail: 'メール認証', mailCode: 'メールの確認コード（8桁）', show: 'パスワードを表示', hide: 'パスワードを隠す',
  mailHint: 'アカウントが利用可能な場合、確認コードをメールでお送りします。', sendCode: '確認コードを送信', forgot: 'パスワードをお忘れですか？',
  factorSettings: '認証アプリの設定', bind: '認証アプリを登録', disable: '認証アプリを解除', formatEmail: '有効なメールアドレスを入力してください。',
  formatCode: '指定の桁数の数字を入力してください。', wrongCode: 'コードが正しくないか、期限切れです。もう一度確認してください。',
  email: 'メールアドレス', password: 'パスワード', busy: '確認中…', otp: '認証アプリのコード', verify: '確認',
  denied: 'ログインできませんでした。入力内容を確認してください。', offline: '現在利用できません。しばらくしてからお試しください。',
  expired: 'セッションが切れました。再度ログインしてください。', limited: 'リクエストが多すぎます。しばらくお待ちください。',
  invalid: 'メールアドレスとパスワードを入力してください。', continue: '続ける', back: '戻る',
}
const en: Text = {
  byPassword: 'Password', byMail: 'Email code', mailCode: '8-digit email code', show: 'Show password', hide: 'Hide password',
  mailHint: 'If the account is available, a code will arrive by email.', sendCode: 'Send code', forgot: 'Forgot password?',
  factorSettings: 'Authenticator settings', bind: 'Set up authenticator', disable: 'Turn off authenticator', formatEmail: 'Enter a valid email address.',
  formatCode: 'Enter the required number of digits.', wrongCode: 'This code is incorrect or expired. Please verify again.',
  email: 'Email address', password: 'Password', busy: 'Verifying…', otp: 'Authenticator code', verify: 'Verify',
  denied: 'Sign-in failed. Check your details and try again.', offline: 'Service unavailable. Please try again later.',
  expired: 'Session expired. Please sign in again.', limited: 'Too many requests. Please try again later.',
  invalid: 'Enter your email and password.', continue: 'Continue', back: 'Back',
}
export const accountText = { 'zh-CN': zh, ja, en }
