import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { once } from 'node:events'
import { mkdirSync, mkdtempSync, rmSync } from 'node:fs'
import { createServer as httpServer } from 'node:http'
import { createRequire } from 'node:module'
import { createServer as socketServer } from 'node:net'
import { dirname, join, resolve } from 'node:path'
import { createInterface } from 'node:readline'

// 从同一工作区的正式 Desktop 构建启动，不复用用户的配置或设备身份。
const desktop = resolve(import.meta.dirname, '../../../../OrigRead-Desktop')
const { _electron } = createRequire(join(desktop, 'package.json'))('@playwright/test')
// 桥接仅连接指定模拟器；数据同步始终经过应用自己的 HTTPS 端点。
const adb = join(process.env.ANDROID_HOME, 'platform-tools', process.platform === 'win32' ? 'adb.exe' : 'adb')
const target = ['-s', process.env.ANDROID_SERIAL]
const loopback = '127.0.0.1'
const runner = 'me.ash.reader.llm.test/androidx.test.runner.AndroidJUnitRunner'
const testClass = 'me.ash.reader.infrastructure.sync.DeviceRoundTripTest'
const count = Number(process.argv[2])
// 指定 --cloud 时追加独立云端测试，令牌仅存在于本轮进程内。
const cloud = process.argv.includes('--cloud')
assert(Number.isSafeInteger(count) && count > 0, '需要正整数文章数')

/** 只允许指定的临时 AVD，不在真机或日常设备上创建测试同步空间。 */
function device(...args) {
  return execFileSync(adb, [...target, ...args], { windowsHide: true, encoding: 'utf8' }).trim()
}

/** 真实 RSS 导入，使用独立链接和含多字节字符的正文。 */
function serveFeed(request, response) {
  if (request.url !== '/feed') return response.writeHead(404).end()
  response.setHeader('Content-Type', 'application/rss+xml; charset=utf-8')
  response.write('<rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/"><channel>' +
    '<title>OrigRead LAN fixture</title><link>https://example.org/</link><description>LAN test</description>')
  const now = Date.now()
  for (let i = 0; i < count; i++) {
    const time = new Date(now - i * 1000).toUTCString()
    const body = `原文🌍-${i}-终 ${('article body ' + i + ' ').repeat(100)}`
    response.write(`<item><guid>id${i}</guid><title>Sync item ${i}</title>` +
      `<link>https://example.org/roundtrip/${i}</link><pubDate>${time}</pubDate>` +
      `<description>Preview ${i}</description><content:encoded><![CDATA[<p>${body}</p>]]></content:encoded></item>`)
  }
  response.end('</channel></rss>')
}

/** 只移除本次成功注册的端口，不覆盖其他调试会话。 */
function bridge() {
  const installed = []
  return {
    add(direction, port) {
      const address = 'tcp:' + port
      device(direction, '--no-rebind', address, address)
      installed.push([direction, address])
    },
    remove(direction, port) {
      const index = installed.findIndex(([dir, address]) => dir === direction && address === 'tcp:' + port)
      assert.notEqual(index, -1)
      device(direction, '--remove', installed[index][1])
      installed.splice(index, 1)
    },
    close() {
      for (const [direction, address] of installed) device(direction, '--remove', address)
    }
  }
}

/** 控制通道不传任何业务状态，SAS 只在内存中比对。 */
async function withInstrumentation(control, action, server) {
  const connection = once(control, 'connection')
  const test = spawn(adb, [...target, 'shell', 'am', 'instrument', '--user', '0', '-w',
    '-e', 'class', testClass, '-e', 'controlPort', String(control.address().port),
    '-e', 'count', String(count), ...(server ? ['-e', 'cloudPort', String(server.port)] : []), runner], { windowsHide: true })
  let output = ''
  test.stdout.on('data', bytes => { output += bytes })
  test.stderr.pipe(process.stderr)
  const exited = once(test, 'close')
  let socket
  try {
    const result = await Promise.race([connection, exited.then(() => { throw Error(output) })])
    socket = result[0]
    const lines = createInterface({ input: socket })[Symbol.asyncIterator]()
    const read = async stage => {
      const { value } = await lines.next()
      if (!value) { await exited; throw Error(output) }
      const [event, ...args] = value.split(' ')
      assert.equal(event, stage)
      console.log(new Date().toISOString(), stage)
      return args
    }
    await action({ read, send: value => socket.write(value + '\n') })
    await exited
    assert.match(output, /OK \(1 test\)/)
  } finally {
    socket?.destroy()
    if (test.exitCode === null) test.kill()
  }
}

/** 使用两端自己的设备密钥和配对批准流程建立信任。 */
async function pair(channel, ports, session) {
  const [port] = await channel.read('READY')
  ports.add('forward', Number(port))
  ports.add('forward', Number(port) + 1)
  channel.send(session.lanPort)
  const [id, code] = await channel.read('PAIR')
  const peer = (await session.call('listSyncPairingSessions')).find(item => item.sessionId === id)
  assert(peer && peer.sasCode === code, '双端配对码不一致')
  channel.send('MATCH')
  await channel.read('CONFIRM')
  assert.equal((await session.call('confirmSyncPairing', id)).status, 'CONFIRMED')
  // 首轮只允许 Android 发起，恢复反向链路后 Desktop 必须复用已有授权。
  ports.remove('forward', Number(port) + 1)
  channel.send('TRUST')
  return () => ports.add('forward', Number(port) + 1)
}

/** 首次安装后从 Android 收藏，在 Desktop 改已读，再做一次无修改同步。 */
async function verify(channel, { call, feedId }, reconnect) {
  const [installed] = await channel.read('INSTALLED')
  assert.equal(Number(installed), count)
  channel.send('PULL')
  await channel.read('CHECK')
  const list = await call('listArticlesByFeed', feedId)
  assert.equal(list.length, count)
  const item = list.find(row => row.title === 'Sync item 0')
  assert.equal(item.isStarred, true)
  reconnect()
  await call('setArticleUnread', item.id, false)
  const endpoints = (await call('getSyncStatus')).endpoints.filter(e => e.enabled && e.kind === 'LAN')
  assert.equal(endpoints.length, 1)
  const report = await call('syncNow', endpoints[0].endpointId)
  assert.equal(report.rejectedOperationIds.length, 0)
  channel.send('PUSH')
  const [end] = await channel.read('DONE')
  assert.equal(Number(end), count)
}

/** 由预加载 API 调用主进程，保留真实 IPC、迁移、签名与 Worker 路径。 */
async function startDesktop(client, feed) {
  const page = await client.firstWindow()
  await page.locator('.app-shell').waitFor()
  const call = (key, ...args) => page.evaluate(([name, params]) => window.origread[name](...params), [key, args])
  const source = await call('addRssSource', `http://${loopback}:${feed.address().port}/feed`)
  assert.equal(source.insertedArticles, count)
  await call('activateSyncGenesis')
  const { lanPort, lanSuspendedReason } = await call('toggleLanSync', true)
  assert(lanPort, lanSuspendedReason)
  return { call, lanPort, feedId: source.feedId, page }
}

// 运行编译后的独立 Server，临时空间与 Electron 的数据库不共享目录。
async function startServer(root) {
  const setupToken = randomBytes(32).toString('hex')
  const child = spawn(process.execPath, [join(desktop, 'out/sync-server/cli.mjs')], {
    cwd: root, windowsHide: true, env: {
      ...process.env, SYNC_SERVER_HOST: loopback, SYNC_SERVER_PORT: '0', SYNC_SERVER_ADMIN_TOKEN: setupToken,
      SYNC_SERVER_DB: join(root, 'server', 'server.db'), SYNC_SERVER_BLOBS: join(root, 'server', 'blobs')
    }
  })
  child.stderr.pipe(process.stderr)
  const closed = once(child, 'close')
  const close = async () => { if (child.exitCode === null) child.kill(); await closed }
  try {
    const [line] = await Promise.race([once(createInterface({ input: child.stdout }), 'line'),
      closed.then(() => { throw Error('Server 启动失败') })])
    return { port: JSON.parse(line).port, setupToken, close }
  } catch (error) {
    // 协商失败时也必须先回收进程再清理目录。
    await close()
    throw error
  }
}

/** 关闭两侧 LAN 后经独立端点交换第二篇文章的两个字段，避免把自动 LAN 误算成云同步。 */
async function verifyCloud(channel, { call, page, feedId }, server) {
  await channel.read('OFFLINE')
  await call('toggleLanSync', false)
  const status = await call('getSyncStatus')
  assert.equal(status.isLanEnabled, false)
  const url = 'http://' + loopback + ':' + server.port
  await page.locator('.settings-button').click()
  await page.getByRole('button', { name: /^(多端同步|Multi-Device Sync)$/ }).click()
  await page.getByLabel('同步服务器地址').fill(url)
  if (process.env.SYNC_CAPTURE_VIEW) await page.screenshot({ path: process.env.SYNC_CAPTURE_VIEW })
  await page.getByLabel('服务器初始化令牌').fill(server.setupToken)
  await page.getByRole('button', { name: '连接并同步' }).click()
  const feedback = page.locator('.sync-settings-pane').getByText(/同步完成:|同步异常:/).or(page.locator('.sync-settings-pane [role=alert]')).first()
  await feedback.waitFor()
  assert.match(await feedback.textContent(), /同步完成:/)
  const endpoint = (await call('getSyncStatus')).endpoints.find(e => e.kind === 'SERVER')
  assert(endpoint)
  channel.send('CLOUD')
  await channel.read('CLOUD_STAR')
  await call('syncNow', endpoint.endpointId)
  const item = (await call('listArticlesByFeed', feedId)).find(row => row.title === 'Sync item 1')
  assert.equal(item.isStarred, true)
  await call('setArticleUnread', item.id, false)
  await call('syncNow', endpoint.endpointId)
  channel.send('CLOUD_READ')
  await channel.read('CLOUD_DONE')
  await call('removeSyncEndpoint', endpoint.endpointId)
  assert.equal((await call('getSyncStatus')).endpoints.some(e => e.kind === 'SERVER'), false)
}

/** 本机服务和 Electron 只存在于当前用例，所有出口均释放监听和测试目录。 */
async function run() {
  assert.equal(device('emu', 'avd', 'name').split(/\s/)[0], 'OrigReadSync35')
  const results = resolve(import.meta.dirname, '../../../../test-results')
  mkdirSync(results, { recursive: true })
  const root = mkdtempSync(join(results, 'lan-'))
  const profile = join(root, 'profile')
  mkdirSync(profile)
  const feed = httpServer(serveFeed)
  const control = socketServer()
  const ports = bridge()
  let client
  let server
  try {
    await Promise.all([feed, control].map(server => once(server.listen(0, loopback), 'listening')))
    client = await _electron.launch({ args: [desktop], cwd: desktop, env: {
      ...process.env, ORIGREAD_E2E_USER_DATA_DIR: profile, ORIGREAD_DISABLE_AUTO_UPDATE_CHECK: '1',
      ORIGREAD_DISABLE_PERIODIC_SYNC: '1'
    } })
    const session = await startDesktop(client, feed)
    if (cloud) {
      server = await startServer(root)
      ports.add('reverse', server.port)
    }
    for (const port of [session.lanPort, session.lanPort + 1, control.address().port]) ports.add('reverse', port)
    await withInstrumentation(control, async channel => {
      const reconnect = await pair(channel, ports, session)
      await verify(channel, session, reconnect)
      if (server) await verifyCloud(channel, session, server)
    }, server)
    console.log('双向状态与重复同步通过，文章数：', count)
  } finally {
    feed.close()
    control.close()
    try {
      try { ports.close() } finally { await Promise.all([client?.close(), server?.close()]) }
    } finally {
      assert.equal(dirname(root), results)
      rmSync(root, { recursive: true })
    }
  }
}

await run()
