// Starts throwaway containers from docker-compose.yml and checks which settings really arrive in the app container.
//   node scripts/compose-env-test.mjs [image]
// Needs Docker Compose 2.29.0 or newer: some older versions leave unset names out of `docker compose config`, or
// print YAML when asked for JSON. That is a limit of this script only; the app container gets its settings there too.
// Compose sets the environment, not the image, so the small default image is enough. CI uses the real app image.
import { execFile } from 'node:child_process'
import { copyFileSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'

const run = promisify(execFile)
const root = join(dirname(fileURLToPath(import.meta.url)), '..')
const image = process.argv[2] ?? 'postgres:16-alpine'
const SECRETS = ['ANTHROPIC_API_KEY', 'RESEND_API_KEY']
// docker-compose.yml gives these a value itself.
const SET_BY_COMPOSE = ['ORCHESTRIX_DB_URL', 'ORCHESTRIX_DB_USER', 'ORCHESTRIX_DB_PASSWORD', 'ORCHESTRIX_FLYWAY_LOCATIONS']
const DB_PASSWORD = 'compose-env-test-only'
// Left out on purpose, like in ComposeEnvironmentTest, plus one name that docker-compose.yml does not know.
// The port has to be a number because Compose itself uses it, for the port on this machine.
const NOT_PASSED = {
  ORCHESTRIX_SERVER_PORT: '18080',
  ORCHESTRIX_KAFKA_ENABLED: 'true',
  ORCHESTRIX_KAFKA_BOOTSTRAP: 'file-bootstrap',
  ORCHESTRIX_KAFKA_TOPIC: 'file-topic',
  ORCHESTRIX_OUTBOX_PUBLISH_MS: '123',
  SOME_OTHER_VARIABLE: 'file-other',
}

// The caller's own settings must not decide the result.
const cleanEnv = Object.fromEntries(Object.entries(process.env).filter(([name]) =>
  !/^(ORCHESTRIX_|COMPOSE_|MANAGEMENT_)/.test(name) && !SECRETS.includes(name)))

let failures = 0
function check(what, wrong) {
  console.log(`${wrong.length ? 'FAIL' : 'PASS'}  ${what}${wrong.length ? `: ${wrong.join(', ')}` : ''}`)
  if (wrong.length) failures++
}

const dir = mkdtempSync(join(tmpdir(), 'orchestrix-compose-'))

function compose(project, shell, ...args) {
  return run('docker', ['compose', '-p', project, '-f', 'docker-compose.yml', '-f', 'image.yml', ...args],
    { cwd: dir, env: { ...cleanEnv, ...shell } })
}

/** Every published port, in all profiles, that is not limited to this computer. */
async function openPorts() {
  const { stdout } = await compose('orchestrix-env-ports', { ORCHESTRIX_DB_PASSWORD: DB_PASSWORD },
    '--profile', 'app', '--profile', 'kafka', '--profile', 'observability', 'config', '--format', 'json')
  const ports = Object.entries(JSON.parse(stdout).services)
    .flatMap(([name, service]) => (service.ports ?? []).map((port) => ({ name, ...port })))
  if (ports.length === 0) return ['no ports found']
  return ports.filter((port) => port.host_ip !== '127.0.0.1').map((port) => `${port.name} ${port.host_ip ?? '*'}:${port.published}`)
}

/** Compose must stop and name the setting, not start a database without a password or with a known one. */
async function refusesWithout(value) {
  const shell = value === undefined ? {} : { ORCHESTRIX_DB_PASSWORD: value }
  return compose('orchestrix-env-password', shell, 'config', '-q').then(() => ['it was accepted'],
    (error) => /ORCHESTRIX_DB_PASSWORD/.test(error.stderr) ? [] : [error.message])
}

/** What Compose resolves, and what a container started by it really has. */
async function resolve(name, shell = {}) {
  const project = `orchestrix-env-${process.pid}-${name}`
  try {
    const config = JSON.parse((await compose(project, shell, '--profile', 'app', 'config', '--format', 'json')).stdout)
    // "env" replaces the image's entrypoint, so the result cannot depend on what that does with its arguments.
    const { stdout } = await compose(project, shell, 'run', '--rm', '--no-deps', '-T', '--entrypoint', 'env', 'app')
    const container = Object.fromEntries(stdout.split(/\r?\n/).filter((line) => line.includes('='))
      .map((line) => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]))
    return { config: config.services.app.environment, container }
  } finally {
    await compose(project, shell, 'down').catch(() => {})
  }
}

const values = (names, value) => Object.fromEntries(names.map((name) => [name, `${value}-${name}`]))

/** Names whose value differs from the expected one, in the resolved configuration or in the container. */
const different = ({ config, container }, expected) => Object.keys(expected)
  .filter((name) => config[name] !== expected[name] || container[name] !== expected[name])

try {
  copyFileSync(join(root, 'docker-compose.yml'), join(dir, 'docker-compose.yml'))
  writeFileSync(join(dir, 'image.yml'),
    `services:\n  app:\n    image: ${image}\n    build: !reset null\n    container_name: !reset null\n`)

  check('every port is published on 127.0.0.1 only', await openPorts())
  check('no database password: refused', await refusesWithout(undefined))
  check('empty database password: refused', await refusesWithout(''))

  // 1. Set nowhere (except the required database password): the variable must not exist at all.
  // An empty one would replace the default in application.yml.
  const none = await resolve('none', { ORCHESTRIX_DB_PASSWORD: DB_PASSWORD })
  const passed = Object.keys(none.config).filter((name) => !SET_BY_COMPOSE.includes(name))
  const settings = passed.filter((name) => !SECRETS.includes(name))
  check('settings and both secrets are listed', settings.length > 0 && passed.length - settings.length === 2
    ? [] : [`${passed.length} names`])
  check('set nowhere: absent from the container, not empty', passed.filter((name) => name in none.container))
  check('set nowhere: no demo accounts', different(none, { ORCHESTRIX_FLYWAY_LOCATIONS: 'classpath:db/migration' }))

  // 2. Only in .env, with Windows line endings.
  const file = { ...values(settings, 'file'), ...NOT_PASSED, ORCHESTRIX_DB_PASSWORD: DB_PASSWORD }
  writeFileSync(join(dir, '.env'), Object.entries(file).map(([name, value]) => `${name}=${value}\r\n`).join(''))
  const [fileOnly, both] = await Promise.all([
    resolve('file'),
    // 3. In .env and, with another value, in the shell. The secrets are only in the shell, as documented.
    resolve('both', values(passed, 'shell')),
  ])
  check(`only in .env: all ${settings.length} settings arrive`, different(fileOnly, values(settings, 'file')))
  check('only in .env: the database password arrives', different(fileOnly, { ORCHESTRIX_DB_PASSWORD: DB_PASSWORD }))
  check('only in .env: Kafka settings, server port and an unknown name stay out', Object.keys(NOT_PASSED).filter((name) => name in fileOnly.container))
  check('secrets set nowhere stay absent', SECRETS.filter((name) => name in fileOnly.container))
  check('in .env and the shell: the shell wins', different(both, values(settings, 'shell')))
  check('secrets set only in the shell arrive', different(both, values(SECRETS, 'shell')))
} finally {
  rmSync(dir, { recursive: true, force: true })
}

console.log(failures ? `${failures} check(s) failed` : 'All checks passed')
process.exitCode = failures ? 1 : 0
