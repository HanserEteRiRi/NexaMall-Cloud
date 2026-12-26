import { mountPc } from '../../shared/pc'

mountPc({
  area: 'buyer',
  client: 'buyer-pc',
  origin: 'http://127.0.0.1:9101',
  audience: 'buyer-api',
  scope: 'openid buyer.read',
})
