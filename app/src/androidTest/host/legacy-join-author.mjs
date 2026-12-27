import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { randomBytes, randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { createInterface } from 'node:readline'

// 使用已安装的测试 APK 和同一工作区的独立服务，仅读取指定临时 AVD。
const runner = 'me.ash.reader.llm.test/androidx.test.runner.AndroidJUnitRunner'
const testClass = 'me.ash.reader.infrastructure.sync.core.LegacyJoinAuthorDeviceTest'
const adb = join(process.env.ANDROID_HOME, 'platform-tools/adb.exe')
const cli = resolve(import.meta.dirname, '../../../../OrigRead-Desktop/out/sync-server/cli.mjs')
// 单个设备入口的硬超时，失败时也要释放反向端口和服务进程。
const timeout = 60_000

/** 仪器参数只有本次随机空间和回环端口，初始化凭据不经过 adb。 */
function device(...args) {
  return execFileSync(adb, ['-s', process.env.ANDROID_SERIAL, ...args], {
    encoding: 'utf8', windowsHide: true, timeout
  }).trim()
}

/** 初始化阶段只导出签名后的公开根；两阶段之间重启测试进程，强制从持久库恢复。 */
function instrument(method, space, port) {
  const result = device('shell', 'am', 'instrument', '--user', '0', '-w', '-r',
    '-e', 'class', testClass + '#' + method, '-e', 'historySpace', space,
    '-e', 'historyPort', port, '-e', 'historyMissing', String(process.argv.includes('--missing')), runner)
  assert.match(result, /OK \(1 test\)/, result)
  console.log(method + ': OK')
  return result
}

/** 以正式 HTTP 初始化接口绑定根，令牌仅存在于本机子进程环境和本次回环请求。 */
async function provision(server, space, port) {
  const result = instrument('prepareMember', space, port)
  const root = JSON.parse(result.match(/^INSTRUMENTATION_STATUS: historyRoot=(.+)$/m)?.[1])
  assert.equal(root.syncSpaceId, space)
  const path = '/v1/spaces/' + space + '/members/' + encodeURIComponent(root.ownerDeviceId)
  const response = await fetch('http://127.0.0.1:' + server.port + path, {
    method: 'PUT', redirect: 'error', body: JSON.stringify({ root }),
    headers: { authorization: 'Bearer ' + server.token, 'content-type': 'application/json' }
  })
  assert(response.ok, '初始化失败 HTTP ' + response.status + ': ' + await response.text())
}

/** 服务端只使用独立临时目录，完全退出后才能回收它的文件。 */
async function run(work) {
  const token = randomBytes(32).toString('hex')
  const options = { cwd: work, windowsHide: true, env: {
    ...process.env, SYNC_SERVER_ROOT: work, SYNC_SERVER_INSTANCE: randomUUID(),
    SYNC_SERVER_ADMIN_TOKEN_FILE: '', SYNC_SERVER_ADMIN_TOKEN: token, SYNC_SERVER_HOST: '127.0.0.1', SYNC_SERVER_PORT: '0'
  } }
  // 联调与正式部署使用同一卷锁和实例标记。
  execFileSync(process.execPath, [cli, 'init'], options)
  const child = spawn(process.execPath, [cli, 'serve'], options)
  child.stderr.pipe(process.stderr)
  const closed = once(child, 'close')
  try {
    const [line] = await Promise.race([once(createInterface({ input: child.stdout }), 'line'),
      closed.then(() => { throw Error('独立服务启动失败') })])
    const port = JSON.parse(line).port
    const bridge = device('reverse', 'tcp:0', 'tcp:' + port)
    assert.match(bridge, /^\d+$/)
    try {
      const space = randomUUID()
      await provision({ port, token }, space, bridge)
      instrument('reconnectAcknowledgedMember', space, bridge)
    } finally {
      device('reverse', '--remove', 'tcp:' + bridge)
    }
  } finally {
    if (child.exitCode === null) child.kill()
    await closed
  }
}

assert.match(process.env.ANDROID_SERIAL, /^emulator-\d+$/)
assert.equal(device('emu', 'avd', 'name').split(/\s+/)[0], 'OrigReadSync35')
const parent = resolve(tmpdir())
assert.match(parent, /^D:\\/i, '请使用 D 盘隔离临时目录')
const work = mkdtempSync(join(parent, 'legacy-join-author-'))
try {
  await run(work)
} finally {
  assert.equal(dirname(work), parent)
  rmSync(work, { recursive: true })
}
