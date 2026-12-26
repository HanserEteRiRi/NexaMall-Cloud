import { mountPc } from '../../shared/pc'
import Workspace from './Workspace.vue'

mountPc({
  area: 'platform',
  client: 'platform-pc',
  origin: 'http://127.0.0.1:9103',
  audience: 'platform-api',
  scope: 'openid platform.read platform.review',
}, { path: '/review', view: Workspace, label: { 'zh-CN': '平台审核', ja: '審査センター', en: 'Review center' } })
