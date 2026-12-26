import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { mkdtemp, rmdir } from 'node:fs/promises'
import { createConnection, createServer } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'

// Private IPC only. The Maven/Failsafe child has no interactive stdin.
// Never put a delivery on Maven stdout, in a file or behind a web route.
export async function mailbox(input) {
  const socket = createConnection(process.env.PC_PIPE)
  await once(socket, 'connect')
  const lines = createInterface({ input: socket })
  socket.write(process.env.PC_HANDSHAKE + '\n')
  try {
    for await (const command of lines) {
      if (command !== 'mail') break
      console.log('poll-mail')
      socket.write((await input.next()).value + '\n')
    }
  } finally {
    socket.end()
  }
}

const menu = 'm + Enter: next simulated mail   c + Enter: clear   q + Enter: stop'
async function interact(connection, expected, selfTest) {
  const messages = createInterface({ input: connection })[Symbol.asyncIterator]()
  const first = await messages.next()
  if (first.value !== expected) throw new Error('Unexpected lab connection')
  const next = async () => {
    connection.write('mail\n')
    const line = (await messages.next()).value
    try { return JSON.parse(line) } catch { throw new Error('Mailbox unavailable') }
  }
  const sites = [9101, 9102, 9103].map(port => 'http://127.0.0.1:' + port + '/')
  if (selfTest) {
    for (const site of sites) {
      const page = await fetch(site, { redirect: 'error' })
      if (!page.ok || !(await page.text()).includes('id="app"')) throw new Error('Portal unavailable')
    }
    const letter = await next()
    if (letter?.purpose !== 'INVITE' || !letter.token || await next() !== null) {
      throw new Error('Expected one bootstrap invitation')
    }
    console.log('Manual lab: 3 portals, 1 invitation, 0 queued')
    return
  }

  const tty = createInterface({ input: process.stdin, output: process.stdout })
  const clear = () => process.stdout.write('\x1b[2J\x1b[3J\x1b[H' + sites.join('   ') + '\n' + menu + '\n')
  const close = () => tty.close()
  connection.once('close', close)
  tty.once('SIGINT', close)
  let timer
  try {
    clear()
    for await (const line of tty) {
      clearTimeout(timer)
      clear()
      if (line.trim() === 'q') break
      if (line.trim() !== 'm') continue
      const letter = await next()
      if (!letter) process.stdout.write('No messages.\n')
      else {
        process.stdout.write([letter.domain, letter.purpose, letter.email, letter.token].join('   ') + '\n')
        timer = setTimeout(clear, 45000)
      }
    }
  } finally {
    clearTimeout(timer)
    process.stdout.write('\x1b[2J\x1b[3J\x1b[H')
    tty.close()
    process.stdin.pause()
  }
}

export async function terminal(env, selfTest, run) {
  const directory = process.platform === 'win32' ? null : await mkdtemp(join(tmpdir(), 'nexa-'))
  env.PC_PIPE = directory ? join(directory, 'lab.sock') : '\\\\.\\pipe\\nexamall-' + randomUUID()
  env.PC_HANDSHAKE = randomUUID()
  let session
  const server = createServer(socket => {
    if (session) return socket.destroy()
    session = interact(socket, env.PC_HANDSHAKE, selfTest)
      .then(() => null, () => new Error('Failed to verify local lab'))
      .finally(() => socket.end('stop\n'))
  })
  try {
    server.listen(env.PC_PIPE)
    await once(server, 'listening')
    await run()
    if (!session) throw new Error('Lab did not start')
    const failure = await session
    if (failure) throw failure
  } finally {
    if (server.listening) await new Promise(done => server.close(done))
    if (directory) await rmdir(directory)
  }
}
