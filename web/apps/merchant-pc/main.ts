import { mountPc } from '../../shared/pc'

mountPc({
  area: 'merchant',
  client: 'merchant-pc',
  origin: 'http://127.0.0.1:9102',
  audience: 'merchant-api',
  scope: 'openid merchant.read merchant.write',
})
