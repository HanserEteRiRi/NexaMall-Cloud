import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'

const root = resolve(import.meta.dirname, '..')
const reports = resolve(root, 'reports')
const report = (name, data) =>
  writeFileSync(resolve(reports, name), JSON.stringify(data, null, 2) + '\n')

// Count lock locations, including other platforms' optional binaries. Workspace links
// aren't external components. Shared runtime/dev packages count once under runtime.
function inventory(lock) {
  assert.equal(lock.lockfileVersion, 3)
  const runtime = []
  const build = []
  for (const [path, pkg] of Object.entries(lock.packages)) {
    if (!path.includes('node_modules/') || pkg.link) continue
    const name = pkg.name ?? path.split('node_modules/').at(-1)
    const { version, integrity, license, os, cpu } = pkg
    assert(version && integrity, `Missing version or integrity at ${path}`)
    const bucket = pkg.dev ? build : runtime
    bucket.push({
      name, version, path, integrity, license, os, cpu,
      optional: !!(pkg.optional || pkg.devOptional),
      devOptional: !!pkg.devOptional,
    })
  }
  assert(runtime.length && build.length, 'Expected runtime and build dependencies')
  const { dependencies, devDependencies } = lock.packages['']
  return { direct: { dependencies, devDependencies }, runtime, build }
}

function assess(audit) {
  assert.equal(audit.auditReportVersion, 2)
  assert(audit.metadata.dependencies.total > 0, 'Empty dependency audit')
  const severity = audit.metadata.vulnerabilities
  const findings = Object.values(audit.vulnerabilities)
  assert.equal(findings.length, severity.total)
  const fixable = { high: [], critical: [] }
  for (const level of Object.keys(fixable)) {
    const affected = findings.filter(v => v.severity === level)
    assert.equal(affected.length, severity[level])
    for (const { name, fixAvailable } of affected) {
      // npm also returns an object for fixes requiring a dependency change.
      if (fixAvailable === false) continue
      assert(fixAvailable === true || fixAvailable?.version, `Missing fix status for ${name}`)
      fixable[level].push(name)
    }
  }
  return { severity, fixable, blocking: [...fixable.critical, ...fixable.high].sort() }
}

function main() {
  const npm = process.env.npm_execpath
  assert(npm, 'Run npm run supply in web/')
  const bytes = readFileSync(resolve(root, 'package-lock.json'))
  const sha256 = createHash('sha256').update(bytes).digest('hex')
  const { direct, runtime, build } = inventory(JSON.parse(bytes))
  mkdirSync(reports, { recursive: true })
  writeFileSync(resolve(reports, 'package-lock.sha256'), sha256 + '  package-lock.json\n')
  report('dependencies.json', { sha256, direct, runtime, build })
  console.log(`Lock ${sha256} runtime=${runtime.length} build=${build.length}`)

  // Use the same npm CLI on Windows and Linux. Never treat registry errors as clean.
  const result = spawnSync(process.execPath, [
    npm, 'audit', '--json', '--package-lock-only', '--include=dev', '--include=optional',
    '--include=peer', '--audit-level=high',
  ], { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'inherit'], maxBuffer: 16 * 1024 * 1024 })
  if (result.error) throw result.error
  const audit = JSON.parse(result.stdout)
  const gate = assess(audit)
  report('audit.json', audit)
  const npmVersion = process.env.npm_config_user_agent?.split(' ')[0]
  report('gate.json', { sha256, node: process.version, npm: npmVersion, ...gate })
  console.log(gate)
  const { high, critical } = gate.severity
  assert.equal(result.status, high + critical > 0 ? 1 : 0, 'Unexpected npm audit exit status')
  if (gate.blocking.length) process.exitCode = 1
}

main()
