import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { createHash, randomBytes } from 'node:crypto'
import { DatabaseSync } from 'node:sqlite'
import { once } from 'node:events'
import { mkdirSync, mkdtempSync, readFileSync, rmSync } from 'node:fs'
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
// 指定 --cloud 时使用本机独立服务，或用显式给定的隔离服务器验收真实网络。
const cloud = process.argv.includes('--cloud')
// 手机为 OWNER 时，在桌面空账户上主动加入手机空间，数据只走独立云服务。
const phoneOwner = cloud && process.env.SYNC_TEST_OWNER === 'android'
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
async function withInstrumentation(control, action) {
  const connection = once(control, 'connection')
  const test = spawn(adb, [...target, 'shell', 'am', 'instrument', '--user', '0', '-w',
    '-e', 'class', testClass, '-e', 'controlPort', String(control.address().port),
    '-e', 'count', String(count), '-e', 'phoneOwner', String(phoneOwner),
    ...(cloud ? ['-e', 'cloud', 'true'] : []), runner], { windowsHide: true })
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
  if (phoneOwner) await session.call('initiateSyncPairing', loopback, Number(port))
  else channel.send(session.lanPort)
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

/** 只读实际导入的正文；长度前缀与 Android 相同，不用夹具生成器推断 RSS 解析结果。 */
function bodyEvidence(profile, feedId) {
  const db = new DatabaseSync(join(profile, 'origread.db'), { readOnly: true })
  const digest = createHash('sha256')
  let total = 0
  let articles = 0
  try {
    const query = db.prepare('SELECT content_html FROM articles WHERE feed_id=? ORDER BY title')
    for (const row of query.iterate(feedId)) {
      const bytes = Buffer.from(row.content_html, 'utf8')
      const length = Buffer.alloc(4)
      length.writeUInt32BE(bytes.length)
      digest.update(length).update(bytes)
      total += bytes.length
      articles++
    }
  } finally { db.close() }
  assert.equal(articles, count)
  return [String(articles), String(total), digest.digest('base64')]
}

/** 首次安装后从 Android 收藏，在 Desktop 改已读，再做一次无修改同步。 */
async function verify(channel, { call, feedId, evidence }, reconnect) {
  assert.deepEqual(await channel.read('INSTALLED'), evidence)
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
  assert.deepEqual(await channel.read('DONE'), evidence)
  console.log('首次安装及重复同步的正文长度、摘要一致，UTF-8 字节：', evidence[1])
  return { endpoint: endpoints[0].endpointId, article: item.id }
}

/** 手动调用从 IPC 发起，直到端点不再要求续跑；只记实际收发数据。 */
async function runIncrement(call, endpoint, label) {
  const started = performance.now()
  const totals = { pushes: 0, pulls: 0, applied: 0, bytes: 0 }
  let report
  do {
    report = await call('syncNow', endpoint)
    assert.deepEqual(report.rejectedOperationIds, [])
    totals.pushes += report.pushedOperationIds.length
    totals.pulls += report.pulledOperationIds.length
    totals.applied += report.appliedOperationIds.length
    totals.bytes += report.blobBytesSent + report.blobBytesReceived
  } while (report.status === 'MORE_WORK')
  assert.equal(report.status, 'COMPLETE')
  assert.deepEqual(report.deferredOperationIds, [])
  console.log('INCREMENT', JSON.stringify({ label, ms: Math.round(performance.now() - started), ...totals }))
  return totals
}

/** 原始往返之后，再测连续空轮、单项已读、反向两项修改和手机两个并发手动请求。 */
async function verifyDaily(channel, { call, evidence }, { endpoint, article }) {
  for (const step of ['idle-1', 'idle-2']) {
    const totals = await runIncrement(call, endpoint, step)
    assert.deepEqual(totals, { pushes: 0, pulls: 0, applied: 0, bytes: 0 })
  }
  const single = performance.now()
  await call('setArticleUnread', article, true)
  await runIncrement(call, endpoint, 'single')
  channel.send('SINGLE')
  await channel.read('SINGLE_OK')
  console.log('桌面改为未读至手机确认（ms）', Math.round(performance.now() - single))
  const small = performance.now()
  channel.send('SMALL')
  await channel.read('SMALL_OK')
  await runIncrement(call, endpoint, 'small')
  const row = await call('getArticleById', article)
  assert.equal(row.isStarred, false)
  assert.equal(row.isUnread, false)
  console.log('手机改两字段并发同步至桌面确认（ms）', Math.round(performance.now() - small))
  await call('setArticleStarred', article, true)
  await runIncrement(call, endpoint, 'restore')
  channel.send('RESTORE')
  assert.deepEqual(await channel.read('RESTORED'), evidence)
}

/** 由预加载 API 调用主进程，保留真实 IPC、迁移、签名与 Worker 路径。 */
async function startDesktop(client, feed, profile) {
  const page = await client.firstWindow()
  await page.locator('.app-shell').waitFor()
  const call = (key, ...args) => page.evaluate(([name, params]) => window.origread[name](...params), [key, args])
  let feedId, evidence
  if (!phoneOwner) {
    const source = await call('addRssSource', `http://${loopback}:${feed.address().port}/feed`)
    assert.equal(source.insertedArticles, count)
    feedId = source.feedId
    evidence = bodyEvidence(profile, feedId)
  }
  await call('activateSyncGenesis')
  const { lanPort, lanSuspendedReason } = await call('toggleLanSync', true)
  assert(lanPort, lanSuspendedReason)
  return { call, lanPort, feedId, page, evidence }
}

// 运行编译后的独立 Server，临时空间与 Electron 的数据库不共享目录。
async function startServer(root) {
  const setupToken = randomBytes(32).toString('hex')
  const cli = join(desktop, 'out/sync-server/cli.mjs')
  const volume = join(root, 'server')
  mkdirSync(volume)
  const options = { cwd: root, windowsHide: true, env: {
    ...process.env, SYNC_SERVER_HOST: loopback, SYNC_SERVER_PORT: '0', SYNC_SERVER_ADMIN_TOKEN: setupToken,
    SYNC_SERVER_ADMIN_TOKEN_FILE: '', SYNC_SERVER_ROOT: volume, SYNC_SERVER_INSTANCE: 'device-roundtrip'
  } }
  execFileSync(process.execPath, [cli, 'init'], options)
  const child = spawn(process.execPath, [cli, 'serve'], options)
  child.stderr.pipe(process.stderr)
  const closed = once(child, 'close')
  const close = async () => { if (child.exitCode === null) child.kill(); await closed }
  try {
    const [line] = await Promise.race([once(createInterface({ input: child.stdout }), 'line'),
      closed.then(() => { throw Error('Server 启动失败') })])
    const port = JSON.parse(line).port
    return { url: 'http://' + loopback + ':' + port, port, setupToken, close }
  } catch (error) {
    // 协商失败时也必须先回收进程再清理目录。
    await close()
    throw error
  }
}

/** 外部验收只使用隔离实例；回环地址在专用 AVD 中通过宿主机网关访问。 */
function externalServer(address) {
  const url = new URL(address)
  assert(['http:', 'https:'].includes(url.protocol) && !url.username && !url.password && !url.search && !url.hash,
    '需要不含凭据和参数的 HTTP(S) 地址')
  const setupToken = readFileSync(process.env.SYNC_TEST_SETUP_FILE, 'utf8').trim()
  assert(setupToken, '请提供隔离测试服务器的初始化令牌文件')
  const desktopUrl = url.href.replace(/\/+$/, '')
  if (url.hostname === loopback) url.hostname = '10.0.2.2'
  return { url: desktopUrl, deviceUrl: url.href.replace(/\/+$/, ''), setupToken }
}

/** 初始化令牌只通过专用 AVD 的本地控制通道交给 OWNER，不写入命令行或日志。 */
async function uploadFromPhone(channel, server) {
  channel.send('CLOUD')
  channel.send(server.deviceUrl ?? server.url)
  if (phoneOwner) channel.send(server.setupToken)
  await channel.read('CLOUD_STAR')
}

/** 关闭两侧 LAN 后经独立端点交换第二篇文章的两个字段，避免把自动 LAN 误算成云同步。 */
async function verifyCloud(channel, { call, page, feedId }, server) {
  await channel.read('OFFLINE')
  await call('toggleLanSync', false)
  const status = await call('getSyncStatus')
  assert.equal(status.isLanEnabled, false)
  const { url } = server
  if (phoneOwner) await uploadFromPhone(channel, server)
  await page.locator('.settings-button').click()
  await page.getByRole('button', { name: /^(多端同步|Multi-Device Sync)$/ }).click()
  await page.getByLabel('同步服务器地址').fill(url)
  if (process.env.SYNC_CAPTURE_VIEW) await page.screenshot({ path: process.env.SYNC_CAPTURE_VIEW })
  if (phoneOwner) assert.equal(await page.getByLabel('服务器初始化令牌').count(), 0)
  else await page.getByLabel('服务器初始化令牌').fill(server.setupToken)
  await page.getByRole('button', { name: '连接并同步' }).click()
  const feedback = page.locator('.sync-settings-pane').getByText(/同步完成:|同步异常:/).or(page.locator('.sync-settings-pane [role=alert]')).first()
  await feedback.waitFor()
  assert.match(await feedback.textContent(), /同步完成:/)
  const connected = await call('getSyncStatus')
  assert.equal(connected.lifecycleState, 'ACTIVE')
  const endpoint = connected.endpoints.find(e => e.kind === 'SERVER')
  assert(endpoint)
  if (!phoneOwner) await uploadFromPhone(channel, server)
  await call('syncNow', endpoint.endpointId)
  const articles = phoneOwner ? await call('listArticles') : await call('listArticlesByFeed', feedId)
  const item = articles.find(row => row.title === 'Sync item 1')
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
    const session = await startDesktop(client, feed, profile)
    const remote = cloud && process.env.SYNC_TEST_SERVER_URL
    if (cloud && !remote) {
      server = await startServer(root)
      ports.add('reverse', server.port)
    }
    const endpoint = remote ? externalServer(remote) : server
    for (const port of [session.lanPort, session.lanPort + 1, control.address().port]) ports.add('reverse', port)
    await withInstrumentation(control, async channel => {
      const reconnect = await pair(channel, ports, session)
      const daily = phoneOwner ? null : await verify(channel, session, reconnect)
      if (endpoint) await verifyCloud(channel, session, endpoint)
      else await verifyDaily(channel, session, daily)
    })
    console.log('双向状态通过，OWNER：', phoneOwner ? 'Android' : 'Desktop', '文章数：', phoneOwner ? 1 : count)
  } finally {
    feed.close()
    control.close()
    try {
      // 即使远端清理失败，也要等 Electron 释放 Windows 配置库的句柄后再删除目录。
      try { ports.close() } finally {
        try { await client?.close() } finally { await server?.close() }
      }
    } finally {
      assert.equal(dirname(root), results)
      rmSync(root, { recursive: true })
    }
  }
}

await run()
