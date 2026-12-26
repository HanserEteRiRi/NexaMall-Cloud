import { mountPc } from '../../shared/pc'

mountPc({
  area: 'platform',
  client: 'platform-pc',
  origin: 'http://127.0.0.1:9103',
  audience: 'platform-api',
  scope: 'openid platform.read platform.review',
})
