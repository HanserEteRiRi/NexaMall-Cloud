const zh = {
  deviceTitle: '设备与登录', deviceCurrent: '当前设备', deviceOthers: '其他在线设备',
  deviceEmpty: '没有其他在线设备。', deviceHistory: '登录历史（最近 100 次）',
  deviceLabel: '设备名称', deviceHint: '请输入 1 至 32 个英文字母、数字、空格、下划线或短横线，不能全为空格。',
  deviceInvalid: '请按要求填写设备名称。', deviceRename: '保存名称', deviceRenamed: '设备名称已保存。',
  deviceLogout: '退出当前设备', deviceRevoke: '注销此设备', deviceRevoked: '已注销', deviceRemoved: '已注销所选设备。',
  deviceLogin: '重新登录', deviceReturn: '返回账号首页', deviceInvite: '邀请平台管理员',
  deviceSecurity: '前往登录页管理两步验证', deviceRefresh: '刷新列表', deviceBusy: '正在处理…',
  deviceCreated: '登录于', deviceSeen: '最近使用', devicePwd: '密码', deviceMail: '邮箱验证码', deviceTotp: '动态口令',
  deviceExpired: '会话已失效，请重新登录。', deviceForbidden: '无法授权本次操作，请刷新后重试。',
  deviceLimited: '请求过于频繁，请稍后重试。', deviceOffline: '暂时无法确认最新状态，请稍后刷新列表。',
  deviceChanged: '设备状态已变化，请刷新列表。',
}
type Text = typeof zh
const ja: Text = {
  deviceTitle: '端末とログイン', deviceCurrent: 'この端末', deviceOthers: 'ログイン中の他の端末',
  deviceEmpty: '他にログイン中の端末はありません。', deviceHistory: 'ログイン履歴（直近100件）',
  deviceLabel: '端末名', deviceHint: '半角英数字、スペース、アンダースコア、ハイフンを1〜32文字で入力してください。スペースのみは使えません。',
  deviceInvalid: '端末名の入力条件を確認してください。', deviceRename: '名前を保存', deviceRenamed: '端末名を保存しました。',
  deviceLogout: 'この端末からログアウト', deviceRevoke: 'この端末をログアウト', deviceRevoked: 'ログアウト済み', deviceRemoved: '選択した端末をログアウトしました。',
  deviceLogin: '再ログイン', deviceReturn: 'アカウントに戻る', deviceInvite: '管理者を招待',
  deviceSecurity: 'ログイン画面で2段階認証を管理', deviceRefresh: '一覧を更新', deviceBusy: '処理中…',
  deviceCreated: 'ログイン日時', deviceSeen: '最終利用', devicePwd: 'パスワード', deviceMail: 'メール認証コード', deviceTotp: '認証アプリ',
  deviceExpired: 'セッションが切れました。再度ログインしてください。', deviceForbidden: '操作が許可されませんでした。一覧を更新してください。',
  deviceLimited: 'リクエストが多すぎます。しばらくしてからお試しください。', deviceOffline: '最新の状態を確認できません。しばらくしてから一覧を更新してください。',
  deviceChanged: '端末の状態が変わりました。一覧を更新してください。',
}
const en: Text = {
  deviceTitle: 'Devices & sign-ins', deviceCurrent: 'This device', deviceOthers: 'Other active devices',
  deviceEmpty: 'No other devices are signed in.', deviceHistory: 'Sign-in history (last 100)',
  deviceLabel: 'Device name', deviceHint: 'Use 1–32 letters (A–Z, a–z), digits, spaces, underscores or hyphens. Include at least one non-space character.',
  deviceInvalid: 'Check the device name requirements.', deviceRename: 'Save name', deviceRenamed: 'Device name saved.',
  deviceLogout: 'Sign out of this device', deviceRevoke: 'Sign out device', deviceRevoked: 'Signed out', deviceRemoved: 'Selected device signed out.',
  deviceLogin: 'Sign in again', deviceReturn: 'Back to account', deviceInvite: 'Invite a platform admin',
  deviceSecurity: 'Manage two-step verification on the sign-in page', deviceRefresh: 'Refresh list', deviceBusy: 'Working…',
  deviceCreated: 'Signed in', deviceSeen: 'Last used', devicePwd: 'Password', deviceMail: 'Email code', deviceTotp: 'Authenticator',
  deviceExpired: 'Session expired. Sign in again.', deviceForbidden: 'Action denied. Refresh the list and try again.',
  deviceLimited: 'Too many requests. Try again later.', deviceOffline: 'Unable to confirm the latest status. Refresh the list in a moment.',
  deviceChanged: 'Device status changed. Refresh the list.',
}
export const deviceText = { 'zh-CN': zh, ja, en }
