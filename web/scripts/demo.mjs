import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { createServer } from 'node:net'
import { resolve } from 'node:path'
import { selectGateway } from './ports.mjs'

const root = resolve(import.meta.dirname, '../..')
const win = process.platform === 'win32'

async function checkPorts(gateway) {
  for (const port of [Number(gateway), 9081, 9101, 9102, 9103]) {
    const server = createServer(socket => socket.destroy())
    try {
      server.listen({ host: '127.0.0.1', port, exclusive: true })
      await once(server, 'listening')
    } catch {
      throw new Error('Port ' + port + ' unavailable on 127.0.0.1')
    } finally { if (server.listening) await new Promise(done => server.close(done)) }
  }
}

async function run(name, args, env, cwd = root) {
  // Only hard-coded executables and arguments enter cmd.exe.
  const command = win ? process.env.ComSpec : name
  const parameters = win ? ['/d', '/c', name, ...args] : args
  const child = spawn(command, parameters, { cwd, env, stdio: ['ignore', 'inherit', 'inherit'] })
  const [code] = await once(child, 'exit')
  if (code !== 0) throw new Error(name + ' failed')
}

async function main() {
  const args = new Set(process.argv.slice(2))
  const gateway = [...args].find(arg => arg.startsWith('--gateway='))
  if (gateway) args.delete(gateway)
  if (gateway && process.env.PC_GATEWAY_PORT && gateway.slice(10) !== process.env.PC_GATEWAY_PORT) {
    throw new Error('Gateway option conflicts with PC_GATEWAY_PORT')
  }
  const port = new URL(selectGateway(gateway?.slice(10) ?? process.env.PC_GATEWAY_PORT)).port
  if (args.size + Number(Boolean(gateway)) !== process.argv.length - 2) throw new Error('Duplicate argument')
  const business = args.delete('--business')
  const verify = args.delete('--verify')
  const selfTest = args.delete('--self-test')
  if (args.size || (verify && selfTest)) throw new Error('Expected [--business] [--gateway=9080|9082] [--verify|--self-test]')
  await checkPorts(port)
  if (!verify && !selfTest && !(process.stdin.isTTY && process.stdout.isTTY)) {
    throw new Error('Use an interactive terminal or --verify')
  }
  const env = {
    ...process.env, PC_GATEWAY_PORT: port,
    PLAYWRIGHT_BROWSERS_PATH: resolve(root, 'target/pw'),
    npm_config_registry: 'https://registry.npmjs.org/',
    npm_config_cache: resolve(root, 'target/npm-cache'),
    RAYON_NUM_THREADS: '2', GOMAXPROCS: '2',
    NODE_OPTIONS: '--max-old-space-size=512',
    JAVA_TOOL_OPTIONS: '-XX:ActiveProcessorCount=2 -Xmx320m',
    MAVEN_OPTS: '-XX:ActiveProcessorCount=2 -Xmx380m',
  }
  if (win) env.npm_config_script_shell = process.env.ComSpec
  const npm = (...args) => run('npm', args, env, resolve(root, 'web'))
  await npm('ci', '--ignore-scripts', '--no-audit', '--no-fund', '--prefer-offline')
  await npm('run', 'check')
  const lab = mode => run(win ? 'mvnw.cmd' : './mvnw', [
    '-B', '-ntp', '-pl', business
      ? 'trade-service,merchant-service,gateway-service,identity-service'
      : 'gateway-service,identity-service', '-am',
    '-Dmaven.jar.forceCreation=true', '-Dit.test=BrowserLab',
    '-Dfailsafe.failIfNoSpecifiedTests=false', 'verify',
  ], { ...env, PC_MODE: mode })
  if (verify) {
    await npm('exec', '--', 'playwright', 'install', 'chromium', '--only-shell')
    if (business) {
      for (const scenario of ['orders', 'review', 'staff']) {
        console.log('Business lab ' + scenario)
        await lab(scenario)
        await checkPorts(port)
      }
    } else {
      await npm('run', 'smoke')
      await lab('smoke')
      await lab('full')
    }
  } else {
    const { terminal } = await import('./terminal.mjs')
    await terminal(env, selfTest, () => lab(business ? 'business' : 'manual'))
    if (business && selfTest) console.log('Business lab: combined services stopped')
  }
  await checkPorts(port)
  console.log('Lab stopped. Five loopback ports released.')
}

main().catch(error => {
  console.error(error.message)
  process.exitCode = 1
})
