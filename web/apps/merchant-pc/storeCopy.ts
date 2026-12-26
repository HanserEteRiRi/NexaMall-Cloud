import type { Locale } from '../../shared/language'

const zh = {
  stores: '我的店铺', refresh: '刷新', loading: '正在读取店铺…', empty: '当前没有可查看的店铺。',
  previous: '上一页', next: '下一页', page: '页码', retry: '重试', end: '本页没有更多店铺。',
  merchant: '商户', store: '店铺', rights: '我的权限', OWNER: '负责人', STAFF: '员工',
  VIEW: '查看', PAUSE: '暂停营业', RESUME: '恢复营业', INVITE: '邀请员工', CLOSE: '永久关店',
  show: '查看详情', hide: '收起', categories: '经营类目', COMPUTER: '电脑', DIGITAL: '数码', FOOD: '食品',
  intent: '商户设置', restriction: '平台限制', version: '版本', OPEN: '营业', PAUSED: '已暂停',
  NONE: '无', BUSINESS: '经营冻结', RISK: '风险冻结', CLOSED: '已永久关闭',
  newStore: '开设店铺', name: '店铺名称', authorized: '已获批类目', review: '核对开店信息',
  help: '仅使用演练名称。新增类目需单独申请。', noAccess: '只有入驻获批的负责人可以开店。',
  invalid: '请填写 1–60 个字符的店名，不含首尾空白或控制字符。', choose: '请选择 1–3 个已获批类目。',
  destination: '新店将归属你负责的商户。', cancel: '返回修改', confirm: '确认开店',
  receipt: '已收到开店回执', check: '请先刷新列表核对。原样重试将沿用同一请求。', sending: '提交中…',
}

export const storeCopy: Record<Locale, typeof zh> = {
  'zh-CN': zh,
  ja: {
    stores: '店舗一覧', refresh: '更新', loading: '店舗を読み込んでいます…', empty: '閲覧できる店舗がありません。',
    previous: '前へ', next: '次へ', page: 'ページ', retry: '再試行', end: 'このページに店舗はありません。',
    merchant: '事業者', store: '店舗', rights: '自分の権限', OWNER: '責任者', STAFF: 'スタッフ',
    VIEW: '閲覧', PAUSE: '営業を休止', RESUME: '営業を再開', INVITE: 'スタッフを招待', CLOSE: '永久閉店',
    show: '詳細を見る', hide: '閉じる', categories: '取扱カテゴリー', COMPUTER: 'パソコン', DIGITAL: 'デジタル機器', FOOD: '食品',
    intent: '営業設定', restriction: '運営側の制限', version: 'バージョン', OPEN: '営業', PAUSED: '休止中',
    NONE: 'なし', BUSINESS: '営業制限', RISK: 'リスクによる凍結', CLOSED: '閉店済み',
    newStore: '新規出店', name: '店舗名', authorized: '承認済みカテゴリー', review: '出店内容を確認',
    help: 'テスト用の名前を使用してください。カテゴリーの追加には別途申請が必要です。', noAccess: '出店できるのは承認済みの責任者のみです。',
    invalid: '店舗名は1〜60文字で入力し、前後の空白や制御文字を除いてください。', choose: '承認済みのカテゴリーを1〜3件選択してください。',
    destination: 'ご自身が責任者を務める事業者の店舗として登録します。', cancel: '修正する', confirm: '出店を確定',
    receipt: '出店受付済み', check: '一覧を更新してご確認ください。入力内容を変えずに再試行すると同じリクエストを使用します。', sending: '送信中…',
  },
  en: {
    stores: 'My stores', refresh: 'Refresh', loading: 'Loading stores…', empty: 'No stores are visible to you yet.',
    previous: 'Previous', next: 'Next', page: 'Page', retry: 'Retry', end: 'No more stores on this page.',
    merchant: 'Merchant', store: 'Store', rights: 'My permissions', OWNER: 'Owner', STAFF: 'Staff',
    VIEW: 'View', PAUSE: 'Pause sales', RESUME: 'Resume sales', INVITE: 'Invite staff', CLOSE: 'Close permanently',
    show: 'View details', hide: 'Hide details', categories: 'Store categories', COMPUTER: 'Computers', DIGITAL: 'Electronics', FOOD: 'Food',
    intent: 'Merchant setting', restriction: 'Platform restriction', version: 'Version', OPEN: 'Open', PAUSED: 'Paused',
    NONE: 'None', BUSINESS: 'Business freeze', RISK: 'Risk freeze', CLOSED: 'Permanently closed',
    newStore: 'Open a store', name: 'Store name', authorized: 'Approved categories', review: 'Review store',
    help: 'Use a test name. Apply separately for new categories.', noAccess: 'Only approved merchant owners can open stores.',
    invalid: 'Enter 1–60 characters without control characters or surrounding spaces.', choose: 'Select 1–3 approved categories.',
    destination: 'The new store will belong to the merchant account you own.', cancel: 'Edit details', confirm: 'Open store',
    receipt: 'Store opening receipt', check: 'Refresh the list to check. Retrying without edits reuses the same request.', sending: 'Submitting…',
  },
}
