import type { BusinessApi } from '../../shared/business'
import { result } from '../../shared/requests'
import type { Shop, Role } from './team'

export const credential = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}\.[A-Za-z0-9_-]{43}$/
export function acceptance(api: BusinessApi) {
  let prior: { digest: string, key: string } | undefined
  return async (secret: string) => {
    if (!credential.test(secret)) throw new Error('Invalid credential')
    const bytes = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(secret))
    const digest = new Uint8Array(bytes).join(',')
    if (prior?.digest !== digest) prior = { digest, key: crypto.randomUUID() }
    const info = await result<{generation:number}>(await api('/invitations/' + secret.slice(0,36) + '/accept',
      { body: { token: secret }, key: prior.key }))
    prior = undefined
    return info
  }
}
export type Choice = { shop: Shop, role: Role }
export const target = ({ shop, role }: Choice) => ({ shop: shop.id, role: role.id, version: role.version })
export const messages = {
  'zh-CN': { remove:'移除', title:'邀请员工', join:'加入团队', address:'员工邮箱', hint:'仅使用演练邮箱。邀请有效期 24 小时。', store:'选择店铺', role:'分配角色', send:'核对并发送', confirm:'确认邀请', back:'返回', sent:'已创建邀请。请让收件人查收模拟邮件。', code:'邀请凭据', explain:'使用已验证的收件账号登录，在这里粘贴模拟邮件中的完整凭据。', accept:'接受邀请', success:'已加入，请到团队权限核对授权。任职次数', invalid:'请检查完整的邀请凭据。', conflict:'已接受、过期、撤销或角色已变更。请先核对团队权限。', wrong:'请核对收件账号，并使用最新一封邀请。', empty:'当前没有可以邀请员工的店铺。', next:'下一页', prev:'上一页', retry:'刷新', shared:'共享', READER:'查看员', OPERATOR:'运营员', ADMIN:'管理员', VIEW:'查看', PAUSE:'暂停', RESUME:'恢复', INVITE:'邀请' },
  ja: { remove:'削除', title:'スタッフを招待', join:'チームに参加', address:'スタッフのメールアドレス', hint:'演習用アドレスのみ使用してください。招待は24時間有効です。', store:'店舗を選択', role:'ロールを選択', send:'確認して送信', confirm:'招待する', back:'戻る', sent:'招待を作成しました。テスト用メールを確認してください。', code:'招待コード', explain:'確認済みの受信者アカウントでログインし、テスト用メールのコードをすべて貼り付けてください。', accept:'招待を承諾', success:'参加しました。チームの権限を確認してください。所属回数', invalid:'招待コード全体を確認してください。', conflict:'承諾済み、期限切れ、取消済み、またはロールが変更されました。権限を確認してください。', wrong:'宛先と最新の招待を確認してください。', empty:'招待可能な店舗はありません。', next:'次へ', prev:'前へ', retry:'更新', shared:'共通', READER:'閲覧者', OPERATOR:'運営者', ADMIN:'管理者', VIEW:'閲覧', PAUSE:'休止', RESUME:'再開', INVITE:'招待' },
  en: { remove:'Remove', title:'Invite staff', join:'Join a team', address:'Staff email', hint:'Use a demo address only. Invitations are valid for 24 hours.', store:'Select a store', role:'Assign role', send:'Review & send', confirm:'Send invitation', back:'Back', sent:'Invitation created. Check the simulated mailbox.', code:'Invitation credential', explain:'Sign in as the verified recipient and paste the complete credential from the simulated message.', accept:'Accept invitation', success:'Joined. Check Team access. Membership number', invalid:'Check the complete invitation credential.', conflict:'Already accepted, expired, revoked or roles changed. Check Team access first.', wrong:'Check your recipient account and use the latest invitation.', empty:'No stores available for invitations.', next:'Next', prev:'Previous', retry:'Refresh', shared:'Shared', READER:'Reader', OPERATOR:'Operator', ADMIN:'Administrator', VIEW:'View', PAUSE:'Pause', RESUME:'Resume', INVITE:'Invite' },
}
