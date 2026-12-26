import { once } from 'node:events'
import { lstatSync } from 'node:fs'
import { lstat, readFile, readdir } from 'node:fs/promises'
import { createServer } from 'node:http'
import { extname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { gatewayOrigin } from './ports.mjs'

const host = '127.0.0.1'
const ports = new Map([['buyer', 9101], ['merchant', 9102], ['platform', 9103]])
const types = new Map([
  ['.js', 'text/javascript'], ['.css', 'text/css'], ['.woff2', 'font/woff2'],
  ['.png', 'image/png'], ['.svg', 'image/svg+xml'], ['.ico', 'image/x-icon'],
  ['.jpg', 'image/jpeg'], ['.webp', 'image/webp'], ['.avif', 'image/avif'],
])
const headers = {
  'Cache-Control': 'no-store',
  'Referrer-Policy': 'no-referrer',
  'X-Content-Type-Options': 'nosniff',
  'Content-Security-Policy': [
    "default-src 'none'", "base-uri 'none'", "frame-ancestors 'none'", "form-action 'none'",
    "script-src 'self'", "style-src 'self'", "img-src 'self'", "font-src 'self'",
    "connect-src 'self' " + gatewayOrigin + " http://127.0.0.1:9081; script-src-elem 'self' 'sha256-J5gdPAhPPbxTJ7uDXwM7N/cfIkgX2H2F+BaV7udymKk='",
  ].join('; '),
}

// Snapshot Vite's flat assets once. Request paths never reach the filesystem.
async function bundle(dist) {
  const marker = join(dist, '.gateway-origin')
  if (!lstatSync(marker, { throwIfNoEntry: false })?.isFile() || await readFile(marker, 'utf8') !== gatewayOrigin) {
    throw new Error(`Rebuild ${dist} with the selected PC_GATEWAY_PORT`)
  }
  const files = new Map()
  for (const dir of ['', 'assets']) {
    const path = join(dist, dir)
    if (!(await lstat(path)).isDirectory()) throw new Error(`Invalid build directory: ${path}`)
    for (const entry of await readdir(path, { withFileTypes: true })) {
      if (!entry.isFile() || !/^[\w-][\w.-]*$/.test(entry.name)) continue
      const url = dir ? '/assets/' + entry.name : '/' + entry.name
      const type = types.get(extname(entry.name))
      if (url === '/index.html' || (dir ? type : type?.startsWith('image/'))) {
        files.set(url, { type: type ?? 'text/html; charset=utf-8', body: await readFile(join(path, entry.name)) })
      }
    }
  }
  if (!files.has('/index.html')) throw new Error(`Missing index.html in ${dist}`)
  return files
}

function site(files) {
  return createServer((req, res) => {
    // The identity service shares this host. Never forward or log headers or callback parameters.
    delete req.headers.cookie
    delete req.headers.authorization
    const path = req.url.split('?', 1)[0]
    req.url = path
    const reject = status => res.writeHead(status, headers).end()
    if (req.headers.host !== `${host}:${req.socket.localPort}`) return reject(400)
    if (!['GET', 'HEAD'].includes(req.method)) return reject(405)
    const route = /^\/(?:[\w-]+\/)*[\w-]*$/.test(path) && !/^\/assets(?:\/|$)/.test(path)
    const file = files.get(route ? '/index.html' : path)
    if (!file) return reject(404)
    res.writeHead(200, { ...headers, 'Content-Type': file.type, 'Content-Length': file.body.length })
    res.end(file.body)
  })
}

// Tests use ephemeral loopback ports and temporary builds without touching the registered clients.
export async function startSites(sites) {
  const servers = []
  const origins = {}
  async function close() {
    await Promise.all(servers.splice(0).map(server => {
      const closed = once(server, 'close')
      server.close()
      server.closeAllConnections()
      return closed
    }))
  }
  try {
    const prepared = []
    for (const { area, port, dist } of sites) {
      prepared.push({ area, port, server: site(await bundle(dist)) })
    }
    for (const { area, port, server } of prepared) {
      server.listen({ host, port, exclusive: true })
      await once(server, 'listening')
      servers.push(server)
      origins[area] = `http://${host}:${server.address().port}`
    }
    return { origins, close }
  } catch (error) {
    await close()
    throw error
  }
}

export async function start(area) {
  if (area !== undefined && !ports.has(area)) throw new Error('Expected buyer, merchant or platform')
  const areas = area === undefined ? [...ports.keys()] : [area]
  return startSites(areas.map(name => ({
    area: name,
    port: ports.get(name),
    dist: fileURLToPath(new URL(`../apps/${name}-pc/dist/`, import.meta.url)),
  })))
}

if (import.meta.main) {
  try {
    if (process.argv.length > 3) throw new Error('Expected at most one client')
    const { origins, close } = await start(process.argv[2])
    process.once('SIGINT', close)
    process.once('SIGTERM', close)
    for (const [name, url] of Object.entries(origins)) console.log(name, url)
  } catch (error) {
    console.error(error.code === 'EADDRINUSE' ? `Port ${error.port} already in use` : error.message)
    process.exitCode = 1
  }
}
