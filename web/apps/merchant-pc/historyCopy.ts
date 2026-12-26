import type { Locale } from '../../shared/language'

const zh = {
  title: '邀请记录', loading: '正在核对邀请…', empty: '本页暂无可见邀请。', expires: '有效期至',
  PENDING: '待接受', EXPIRED: '已过期', REVOKED: '已撤销', ACCEPTED: '已接受',
  resend: '重发邀请', cancel: '撤销邀请', reference: '邀请编号',
  resendNote: '重发整份邀请后，旧凭据立即失效。新凭据有效期为 24 小时。',
  cancelNote: '撤销后，收件人将无法通过这份邀请加入下列任何店铺。此操作无法撤回。',
  receipt: '已收到操作回执，请核对当前邀请状态。',
  conflict: '邀请或角色已变更。请核对最新记录和角色版本，必要时重新邀请。',
}

export const historyCopy: Record<Locale, typeof zh> = {
  'zh-CN': zh,
  ja: {
    title: '招待履歴', loading: '招待を確認しています…', empty: 'このページに表示できる招待はありません。', expires: '有効期限',
    PENDING: '承諾待ち', EXPIRED: '期限切れ', REVOKED: '取消済み', ACCEPTED: '承諾済み',
    resend: '招待を再送', cancel: '招待を取り消す', reference: '招待番号',
    resendNote: '全店舗分の招待を再送します。以前のコードは直ちに無効になり、新しいコードは24時間有効です。',
    cancelNote: 'この招待を取り消すと、受信者はこの招待で次のどの店舗にも参加できなくなります。元には戻せません。',
    receipt: '操作を受け付けました。招待の最新状態をご確認ください。',
    conflict: '招待またはロールが変更されました。最新の履歴とロールのバージョンを確認し、必要に応じて新しく招待してください。',
  },
  en: {
    title: 'Invitation history', loading: 'Checking invitations…', empty: 'No invitations to show on this page.', expires: 'Valid until',
    PENDING: 'Pending', EXPIRED: 'Expired', REVOKED: 'Revoked', ACCEPTED: 'Accepted',
    resend: 'Resend invitation', cancel: 'Revoke invitation', reference: 'Invitation ID',
    resendNote: 'Resending covers all stores listed here. The old credential stops working immediately. The new one lasts 24 hours.',
    cancelNote: 'The recipient will no longer be able to join any of these stores with this invitation. This cannot be undone.',
    receipt: 'Request acknowledged. Check the current invitation status.',
    conflict: 'The invitation or a role changed. Check the latest records and role versions before creating a new invitation.',
  },
}
