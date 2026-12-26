import { mountPc } from '../../shared/pc'

import Workspace from './Workspace.vue'

mountPc({
  area: 'merchant',
  client: 'merchant-pc',
  origin: 'http://127.0.0.1:9102',
  audience: 'merchant-api',
  scope: 'openid merchant.read merchant.write',
}, { path: '/business', view: Workspace, label: { 'zh-CN': '商家工作台', ja: '出店管理', en: 'Merchant workspace' } })
