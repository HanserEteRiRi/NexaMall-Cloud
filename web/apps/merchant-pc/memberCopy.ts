import type { Locale } from '../../shared/language'

const zh = {
  members: '商户成员', subject: '账号', employment: '任职编号', generation: '任职次数',
  select: '选择一名成员，查看和管理其在本店的权限。', empty: '当前没有在职成员。', end: '本页没有更多记录。',
  mine: '我的权限来源', sources: '本店权限来源', available: '可授予的角色', disabled: '已停用',
  union: '本店权限取所有生效角色的并集。停用的角色不提供权限。', loading: '正在读取…',
  none: '本店没有生效的角色。', missing: '该成员已不在当前页，请刷新核对任职。', noRoles: '本页没有可授予的角色。',
  shared: '商户共享', exclusive: '本店专属', template: '预置', grant: '授予角色', remove: '撤销角色', leave: '解除任职',
  grantNote: '仅在本店授予下列角色，保留其他授权。',
  removeNote: '仅撤销本店的这个角色。其他角色提供的权限仍有效。发给此人且包含这项授权的待接受邀请将整份失效。',
  leaveNote: '撤销此人在该商户全部店铺的授权，并取消其发出和收到的待接受邀请。重新任职需再次邀请。',
  confirm: '确认操作', result: '已收到回执，请核对最新任职和授权。',
}

export const memberCopy: Record<Locale, typeof zh> = {
  'zh-CN': zh,
  ja: {
    members: '事業者のスタッフ', subject: 'アカウント', employment: '所属ID', generation: '所属回数',
    select: 'スタッフを選択して、この店舗での権限を確認・変更できます。', empty: '在籍中のスタッフはいません。', end: 'このページに記録はありません。',
    mine: '自分の権限とロール', sources: 'この店舗での権限とロール', available: '付与可能なロール', disabled: '無効',
    union: 'この店舗の有効なロールの権限をすべて利用できます。無効なロールは対象外です。', loading: '読み込み中…',
    none: 'この店舗に有効なロールはありません。', missing: 'このページに該当者がいません。更新して所属を確認してください。', noRoles: 'このページに付与可能なロールはありません。',
    shared: '事業者共通', exclusive: 'この店舗専用', template: '標準', grant: 'ロールを付与', remove: 'ロールを解除', leave: '所属を解除',
    grantNote: 'この店舗でのみ次のロールを追加します。他の権限は変わりません。',
    removeNote: 'この店舗の該当ロールのみ解除します。他のロールによる権限は残ります。この権限を含む本人宛ての未承諾の招待は全体が無効になります。',
    leaveNote: 'この事業者の全店舗で権限を取り消し、本人が送受信した未承諾の招待も取り消します。再登録には新たな招待が必要です。',
    confirm: '確定する', result: '操作を受け付けました。最新の所属と権限を確認してください。',
  },
  en: {
    members: 'Merchant staff', subject: 'Account', employment: 'Employment ID', generation: 'Employment period',
    select: 'Select a member to manage their access to this store.', empty: 'No current staff.', end: 'No more records on this page.',
    mine: 'My access by role', sources: 'Store access by role', available: 'Roles you can grant', disabled: 'Disabled',
    union: 'Permissions combine across all active roles at this store. Disabled roles give no access.', loading: 'Loading…',
    none: 'No active roles at this store.', missing: 'This member is no longer on this page. Refresh to check their employment.', noRoles: 'No roles to grant on this page.',
    shared: 'Merchant-wide definition', exclusive: 'Store-specific', template: 'Preset', grant: 'Grant role', remove: 'Remove role', leave: 'End employment',
    grantNote: 'Grant this role at this store only. Other grants stay in place.',
    removeNote: 'Remove this role at this store only. Other roles still apply. Pending invitations to this person that include this grant will be cancelled in full.',
    leaveNote: 'Revoke access to every store of this merchant and cancel pending invitations sent or received by this member. Rejoining requires a new invitation.',
    confirm: 'Confirm', result: 'Request acknowledged. Check the latest staff and role records.',
  },
}
