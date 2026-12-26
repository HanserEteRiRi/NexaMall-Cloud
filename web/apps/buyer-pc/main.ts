import { mountPc } from '../../shared/pc'

import Orders from './Orders.vue'

mountPc({
  area: 'buyer',
  client: 'buyer-pc',
  origin: 'http://127.0.0.1:9101',
  audience: 'buyer-api',
  scope: 'openid buyer.read',
}, { path: '/orders', view: Orders, label: { 'zh-CN': '我的订单', ja: '注文履歴', en: 'My orders' } })
