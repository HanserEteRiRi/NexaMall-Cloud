import { gatewayOrigin } from '../scripts/ports.mjs'

const issuer = 'http://127.0.0.1:9081'
const scopes = {
  buyer: 'openid buyer.read',
  merchant: 'openid merchant.read merchant.write',
  platform: 'openid platform.read platform.review',
}
const areas = Object.keys(scopes)
const operations = ['authorize', 'token', 'jwks', 'status']

// Observe the application's fetch options in Chromium. Never export headers, bodies
// or storage values to the runner, and leave the native request and response intact.
function observe({ origins, gateway, issuer }) {
  const area = Object.keys(origins).find(key => origins[key] === location.origin)
  if (!area) return
  const nativeFetch = window.fetch
  window.fetch = function (input, init) {
    const url = input instanceof Request ? input.url : new URL(input, location.href).href
    const options = init ?? input
    const headers = new Headers(options.headers)
    const clean = options.credentials === 'omit' && !headers.has('cookie')
    const method = (options.method ?? 'GET').toUpperCase()
    let operation
    if (url === issuer + '/oauth2/token' && method === 'POST' && !headers.has('authorization')) {
      operation = 'token'
    } else if (url === issuer + '/oauth2/jwks' && method === 'GET' && !headers.has('authorization')) {
      operation = 'jwks'
    } else if (url === gateway + '/api/' + area + '/status' && method === 'GET' &&
      /^Bearer [A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/.test(headers.get('authorization'))) {
      operation = 'status'
    }
    void window.reportPrivacy(area, clean && operation ? operation : 'invalid')
    return Reflect.apply(nativeFetch, this, arguments)
  }
}

function cleanPage(marker) {
  const sensitive = new RegExp(marker, 'i')
  const entries = navigation.entries()
  const clean = url => !new URL(url).search && !sensitive.test(url)
  const safeState = value => !sensitive.test(JSON.stringify(value))
  const ok = clean(location.href) && safeState(history.state) &&
    entries.every(entry => (entry.url === null || clean(entry.url)) && safeState(entry.getState())) &&
    // Vue Router creates a scroll cache even with no scroll restoration configured.
    Object.keys(sessionStorage).every(key => key === 'vue-router:scroll' &&
      ['[]', '{}'].includes(sessionStorage.getItem(key))) &&
    Object.keys(localStorage).every(key =>
      /^nexamall\.language\.(buyer|merchant|platform)$/.test(key) &&
      ['zh-CN', 'ja', 'en'].includes(localStorage.getItem(key)))
  return ok ? entries.length : 0
}

export async function watch(context, origins) {
  const marker = /eyJ[\w-]+\.[\w-]+\.[\w-]+|bearer\s|(?:access|id|refresh)_token|code_verifier|client_secret|otpauth:|(?:code|password|state|nonce|secret|otp|cookie|token)["']?\s*[:=]|@example\.invalid/i
  const counts = { 'privacy-pages': 0, 'privacy-history': 0, 'privacy-console': 0, 'privacy-errors': 0 }
  for (const area of areas) {
    for (const op of operations) counts[area + '-' + op] = 0
  }
  const fail = () => { counts['privacy-errors']++ }
  await context.exposeBinding('reportPrivacy', (_, area, operation) => {
    if (areas.includes(area) && ['token', 'jwks', 'status'].includes(operation)) counts[area + '-' + operation]++
    else fail()
  })
  await context.addInitScript(observe, { origins, gateway: gatewayOrigin, issuer })
  context.on('console', message => {
    counts['privacy-console']++
    if (marker.test(message.text())) fail()
  })
  context.on('weberror', fail)
  context.on('request', request => {
    if (!request.isNavigationRequest() || !request.url().startsWith(issuer + '/oauth2/authorize')) return
    const { pathname, searchParams: params } = new URL(request.url())
    const area = areas.find(key => params.get('client_id') === key + '-pc')
    if (!area || request.method() !== 'GET' || pathname !== '/oauth2/authorize' ||
      params.size !== 8 || params.get('response_type') !== 'code' ||
      params.get('redirect_uri') !== origins[area] + '/callback' || params.get('scope') !== scopes[area] ||
      params.get('code_challenge_method') !== 'S256' ||
      !['code_challenge', 'state', 'nonce'].every(key => /^[A-Za-z0-9_-]{43}$/.test(params.get(key)))) fail()
    else counts[area + '-authorize']++
  })
  return {
    stats: () => ({ ...counts }),
    async check() {
      counts['privacy-pages'] = counts['privacy-history'] = 0
      for (const page of context.pages()) {
        // no-referrer hides older cross-document URLs from the Navigation API.
        // Check the Chromium tab history as well, keeping only the count.
        const inspector = await context.newCDPSession(page)
        try {
          const { entries } = await inspector.send('Page.getNavigationHistory')
          for (const { url } of entries) {
            if (new URL(url).search || marker.test(url)) fail()
          }
          counts['privacy-history'] += entries.length
        } finally {
          await inspector.detach()
        }
        const total = await page.evaluate(cleanPage, marker.source).catch(() => 0)
        if (!total) fail()
        counts['privacy-pages']++
      }
      if (counts['privacy-errors'] || counts['privacy-pages'] < areas.length ||
        areas.some(area => operations.some(op => !counts[area + '-' + op]))) {
        throw new Error('Browser privacy assertion failed')
      }
    },
  }
}
