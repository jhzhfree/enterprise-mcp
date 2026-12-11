import { execFile } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { inventoryExample, maintenanceExample } from '../src/example'

function operator(role: 'AUTHOR' | 'REVIEWER' | 'AUDITOR'): string {
  if (!process.env.EMP_BOOTSTRAP_FILE) throw new Error('Set EMP_BOOTSTRAP_FILE to the development operator seed file.')
  const tenants: { slug: string; operators: { role: string; secret: string }[] }[] =
    JSON.parse(readFileSync(process.env.EMP_BOOTSTRAP_FILE, 'utf8'))
  const seed = tenants.find(tenant => tenant.slug === 'acme')?.operators.find(candidate => candidate.role === role)
  if (!seed) throw new Error('The acme development operator identity is missing.')
  return seed.secret
}

async function login(page: Page, role: 'AUTHOR' | 'REVIEWER' | 'AUDITOR') {
  await page.getByLabel('管理 API Key').fill(operator(role))
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'MCP 服务', exact: true })).toBeVisible()
}

async function switchOperator(page: Page, role: 'AUTHOR' | 'REVIEWER' | 'AUDITOR') {
  await page.getByRole('button', { name: '退出登录' }).click()
  await login(page, role)
}

function adminRequests(request: APIRequestContext) {
  return async (role: 'AUTHOR' | 'REVIEWER', method: string, path: string, data: object | undefined, status: number) => {
    const response = await request.fetch('/api/admin/v1' + path, {
      method, data, headers: { authorization: 'Bearer ' + operator(role) },
    })
    expect(response.status(), method + ' ' + path).toBe(status)
    return (await response.json()).data
  }
}

test('OpenAPI 预览选择后加入草稿，保存后通过模拟测试', async ({ page, request }) => {
  const suffix = randomUUID().slice(0, 8)
  const slug = 'ui-openapi-' + suffix
  const title = 'OpenAPI 导入 ' + suffix
  const headers = { authorization: 'Bearer ' + operator('AUTHOR') }
  const servicePath = '/api/admin/v1/services/' + slug
  const created = await request.post('/api/admin/v1/services', { headers, data: { slug, name: title } })
  expect(created.status()).toBe(201)
  const file = {
    name: 'inventory.openapi.json', mimeType: 'application/json',
    buffer: readFileSync(new URL('../../docs/examples/inventory.openapi.json', import.meta.url)),
  }
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/')
  await login(page, 'AUTHOR')
  await page.getByRole('button', { name: '打开 ' + title }).click()
  await page.getByRole('button', { name: '能力草稿' }).click()
  const dialog = page.getByRole('dialog', { name: '导入 OpenAPI' })

  async function preview() {
    await page.getByRole('button', { name: '导入 OpenAPI' }).click()
    await dialog.getByLabel('OpenAPI 3.0 或 3.1 JSON 文件').setInputFiles(file)
    await dialog.getByRole('button', { name: '预览操作' }).click()
    await expect(dialog.getByText('GET /inventory/assets/{assetId}/disk')).toBeVisible()
  }

  await preview()
  const select = dialog.getByRole('checkbox', { name: '选择 inventory_disk_read' })
  const add = dialog.getByRole('button', { name: /加入草稿/ })
  await expect(add).toBeDisabled()
  await dialog.getByText('核对输入、输出和样例').click()
  await expect(dialog.locator('pre')).toContainText('usage_percent')
  await expect(dialog.locator('pre')).not.toContainText('internalTag')
  await select.check()
  await add.click()
  await expect(dialog).toHaveCount(0)
  await expect(page.getByLabel('能力名称')).toHaveValue('inventory_disk_read')
  expect((await (await request.get(servicePath, { headers })).json()).data.draftVersion).toBe(0)
  await page.getByRole('button', { name: '保存草稿' }).click()
  await page.getByRole('button', { name: '运行模拟测试' }).click()
  await expect(page.getByText('测试通过', { exact: true })).toBeVisible()

  await preview()
  await expect(select).toBeDisabled()
  await expect(dialog.getByText('当前草稿已有同名工具。')).toBeVisible()
})

test('开发者配置、审核人批准、Agent 调用、审计与凭证撤销', async ({ page, request }) => {
  const suffix = randomUUID().slice(0, 8)
  const slug = 'ui-inventory-' + suffix
  const title = '浏览器巡检 ' + suffix
  const agent = 'ui-agent-' + suffix
  const dialog = page.getByRole('dialog')
  await page.goto('/')
  await login(page, 'AUTHOR')
  await page.getByRole('button', { name: '新建服务', exact: true }).first().click()
  await dialog.getByLabel('服务名称').fill(title)
  await dialog.getByLabel('服务标识').fill(slug)
  await dialog.getByLabel('描述').fill('仅使用虚拟库存数据的只读服务')
  await dialog.getByRole('button', { name: '创建草稿' }).click()
  await expect(page.getByRole('heading', { name: title })).toBeVisible()
  await page.getByRole('button', { name: '能力草稿' }).click()
  await page.getByRole('button', { name: '插入巡检示例' }).click()
  await page.getByRole('button', { name: '保存草稿' }).click()
  await page.getByRole('button', { name: '运行模拟测试' }).click()
  await expect(page.getByText('测试通过', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '发布管理', exact: true }).click()
  await page.getByRole('button', { name: '冻结候选' }).click()
  await dialog.getByLabel('变更摘要').fill('首次发布经过模拟核对的巡检能力')
  await dialog.getByRole('button', { name: '创建候选' }).click()
  await expect(page.getByText('待审核', { exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: '审核', exact: true })).toHaveCount(0)

  await switchOperator(page, 'REVIEWER')
  await page.getByRole('button', { name: '打开 ' + title }).click()
  await page.getByRole('button', { name: '发布管理', exact: true }).click()
  await page.getByRole('button', { name: '审核', exact: true }).click()
  await expect(dialog.getByText('4 项模拟测试 · 通过')).toBeVisible()
  await expect(dialog.getByRole('heading', { name: '发布影响', exact: true })).toBeVisible()
  await expect(dialog.getByText('首次发布 1.0.0', { exact: true })).toBeVisible()
  const impactDownload = page.waitForEvent('download')
  await dialog.getByRole('button', { name: '下载影响报告', exact: true }).click()
  const impactFile = await impactDownload
  expect(impactFile.suggestedFilename()).toBe('enterprise-mcp-impact-' + slug + '-1.0.0.json')
  const impact = JSON.parse(readFileSync(await impactFile.path(), 'utf8'))
  expect(impact).toMatchObject({ service: slug, baseline: null, target: { version: '1.0.0' }, activationEpoch: 0 })
  expect(impact.changes).toHaveLength(4)
  expect(impact.changes.every((change: { severity: string }) => change.severity === 'COMPATIBLE')).toBe(true)
  await dialog.getByLabel('审核意见').fill('确认配置和样例均为只读')
  await dialog.getByRole('button', { name: '批准', exact: true }).click()
  await expect(page.getByText('已批准', { exact: true })).toBeVisible()

  await switchOperator(page, 'AUTHOR')
  await page.getByRole('button', { name: '打开 ' + title }).click()
  await page.getByRole('button', { name: '发布管理', exact: true }).click()
  await page.getByRole('button', { name: '激活', exact: true }).click()
  await expect(dialog.getByRole('heading', { name: '发布影响', exact: true })).toBeVisible()
  await dialog.getByRole('button', { name: '确认', exact: true }).click()
  await expect(page.getByText('活动版本', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '主体与凭证', exact: true }).click()
  await page.getByRole('button', { name: '新建 Agent', exact: true }).click()
  await dialog.getByLabel('Agent 名称').fill('浏览器测试 Agent')
  await dialog.getByLabel('Agent 标识').fill(agent)
  await dialog.getByRole('button', { name: '创建 Agent' }).click()
  const row = page.getByRole('row').filter({ hasText: agent })
  await row.getByRole('button', { name: '管理凭证' }).click()
  await dialog.getByRole('button', { name: '签发新凭证' }).click()
  const key = await dialog.getByRole('textbox', { name: '新 API Key', exact: true }).inputValue()
  expect(key.length > 64).toBeTruthy()
  await dialog.getByRole('button', { name: '关闭', exact: true }).last().click()

  const endpoint = '/mcp/acme/' + slug + '/legacy'
  const rpc = (method: string, params: object = {}) => request.post(endpoint, {
    headers: {
      authorization: 'Bearer ' + key,
      accept: 'application/json, text/event-stream',
      'MCP-Protocol-Version': '2025-11-25',
    },
    data: { jsonrpc: '2.0', id: 1, method, params },
  })
  expect((await rpc('tools/list')).status()).toBe(404)
  await page.getByRole('navigation', { name: '控制台导航' }).getByRole('button', { name: 'MCP 服务' }).click()
  await page.getByRole('button', { name: '打开 ' + title }).click()
  await page.getByRole('button', { name: '访问授权' }).click()
  await page.getByLabel('Agent 标识').fill(agent)
  await page.getByRole('button', { name: '加载授权' }).click()
  await page.getByLabel('允许连接此服务').check()
  await page.getByLabel('server_disk_usage 发现').check()
  await page.getByLabel('server_disk_usage 调用').check()
  await page.getByLabel('server_disk_usage 资产范围').fill('SERVER-001')
  await page.getByRole('button', { name: '保存授权' }).click()
  await expect(page.getByText('授权已保存，下次请求生效。')).toBeVisible()
  await page.getByRole('button', { name: '授权预检', exact: true }).click()
  const readiness = page.getByRole('dialog', { name: '授权预检' })
  const toolCheck = readiness.getByRole('row').filter({ hasText: 'server_disk_usage' })
  await expect(toolCheck.getByRole('cell', { name: '需指定资产' })).toBeVisible()
  await readiness.getByLabel('预检资产编号').fill('SERVER-002')
  await readiness.getByRole('button', { name: '运行预检', exact: true }).click()
  await expect(toolCheck.getByRole('cell', { name: '资产无授权' })).toBeVisible()
  await readiness.getByLabel('预检资产编号').fill('SERVER-001')
  await readiness.getByRole('button', { name: '运行预检', exact: true }).click()
  await expect(toolCheck.getByRole('cell', { name: '通过', exact: true })).toHaveCount(2)
  const reportDownload = page.waitForEvent('download')
  await readiness.getByRole('button', { name: '下载预检报告', exact: true }).click()
  const reportFile = await reportDownload
  expect(reportFile.suggestedFilename()).toBe('enterprise-mcp-access-' + slug + '-' + agent + '.json')
  const report = JSON.parse(readFileSync(await reportFile.path(), 'utf8'))
  expect(report).toMatchObject({ service: slug, subject: agent, asset: 'SERVER-001', releaseVersion: '1.0.0',
    connectionIssues: [], capabilities: expect.arrayContaining([{ kind: 'TOOL', key: 'server_disk_usage',
      title: expect.any(String), discovery: 'ALLOWED', invocation: 'ALLOWED' }]) })
  const discoveryDownload = page.waitForEvent('download')
  await readiness.getByRole('button', { name: '下载发现验收清单', exact: true }).click()
  const discoveryFile = await discoveryDownload
  expect(discoveryFile.suggestedFilename()).toBe('enterprise-mcp-discovery-' + slug + '-' + agent + '.json')
  expect(JSON.parse(readFileSync(await discoveryFile.path(), 'utf8'))).toEqual({
    schemaVersion: 1, visible: { tools: ['server_disk_usage'], resources: [], resourceTemplates: [], prompts: [] },
  })
  await readiness.getByRole('button', { name: '关闭', exact: true }).click()
  await page.getByRole('button', { name: '软件接入', exact: true }).click()
  const profileDownload = page.waitForEvent('download')
  await page.getByRole('button', { name: '下载接入配置', exact: true }).click()
  const profileFile = await profileDownload
  expect(profileFile.suggestedFilename()).toBe('enterprise-mcp-acme-' + slug + '-connection.json')
  const profileJson = readFileSync(await profileFile.path(), 'utf8')
  expect(profileJson).not.toContain(key)
  const profile = JSON.parse(profileJson)
  expect(profile).toMatchObject({ schemaVersion: 1, tenant: 'acme', service: slug,
    origin: new URL(page.url()).origin, authentication: { apiKeyEnabled: true, oauthIssuers: [] } })
  expect(profile.endpoints.map((entry: { path: string }) => entry.path)).toEqual([endpoint, endpoint.replace(/legacy$/, 'modern')])
  const cli = fileURLToPath(new URL('../../integrations/node/cli.mjs', import.meta.url))
  const { stdout } = await promisify(execFile)(process.execPath,
    [cli, 'check', '--profile', await profileFile.path(), '--expect-discovery', await discoveryFile.path()],
    { env: { ...process.env, EMP_MCP_ENDPOINT: undefined, EMP_AGENT_KEY: key }, timeout: 12000 })
  expect(JSON.parse(stdout)).toMatchObject({ ok: true, stage: 'complete', protocol: 'legacy', checkedPages: 4 })
  await page.getByLabel('接入方式').selectOption('cli')
  await expect(page.locator('pre')).toContainText('--profile ' + profileFile.suggestedFilename())
  await page.getByLabel('接入方式').selectOption('embedded')
  await page.getByLabel('协议版本', { exact: true }).selectOption('modern')
  await expect(page.getByLabel('MCP 端点', { exact: true })).toHaveValue(new RegExp('/mcp/acme/' + slug + '/modern$'))
  await expect(page.locator('pre')).toContainText('process.env.EMP_AGENT_KEY')
  await expect(page.locator('pre')).not.toContainText(key)
  await page.getByLabel('接入方式').selectOption('python')
  await expect(page.locator('pre')).toContainText('from enterprise_mcp_client import EnterpriseMcpClient')
  await expect(page.locator('pre')).toContainText(endpoint.replace(/legacy$/, 'modern'))
  await expect(page.locator('pre')).toContainText('os.environ["EMP_AGENT_KEY"]')
  await expect(page.locator('pre')).not.toContainText(key)
  await page.getByLabel('接入方式').selectOption('pythonCli')
  await expect(page.locator('pre')).toContainText('python -m enterprise_mcp_client check --profile ' + profileFile.suggestedFilename())
  await expect(page.locator('pre')).toContainText('--protocol modern')
  await page.getByLabel('接入方式').selectOption('stdio')
  await expect(page.getByLabel('协议版本', { exact: true })).toBeDisabled()
  await expect(page.locator('pre')).toContainText(endpoint)
  await expect(page.locator('pre')).toContainText('integrations/node/stdio.mjs')
  await page.getByRole('button', { name: '核对 Agent 权限', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Agent 访问授权', exact: true })).toBeVisible()
  const list = await rpc('tools/list')
  expect(list.status()).toBe(200)
  expect((await list.json()).result.tools.map((tool: { name: string }) => tool.name)).toEqual(['server_disk_usage'])
  const result = await rpc('tools/call', { name: 'server_disk_usage', arguments: { asset_id: 'SERVER-001' } })
  expect(result.status()).toBe(200)
  expect((await result.json()).result.structuredContent).toEqual({ asset_id: 'SERVER-001', mount: '/', usage_percent: 68 })
  const requestId = result.headers()['x-request-id']

  await page.getByRole('button', { name: '审计日志', exact: true }).click()
  await page.getByLabel('按服务标识过滤').fill(slug)
  await page.getByLabel('主体标识').fill(agent)
  await page.getByLabel('结果代码').fill('OK')
  await page.getByRole('button', { name: '查询', exact: true }).click()
  const auditedCall = page.getByRole('row').filter({ hasText: '工具调用' }).filter({ hasText: 'OK' })
  await expect(auditedCall).toHaveCount(1)
  await auditedCall.getByRole('button', { name: /查看审计事件/ }).click()
  await expect(dialog.getByText(requestId, { exact: true })).toBeVisible()
  await dialog.getByRole('button', { name: '查询同一请求' }).click()
  await expect(page.getByLabel('请求 ID', { exact: true })).toHaveValue(requestId)
  await expect(page.getByRole('row').filter({ hasText: '工具调用' })).toHaveCount(2)
  const downloaded = page.waitForEvent('download')
  await page.getByRole('button', { name: '导出 JSON' }).click()
  const file = await downloaded
  expect(file.suggestedFilename()).toMatch(/^enterprise-mcp-audit-acme-.+\.json$/)
  const evidence = JSON.parse(readFileSync(await file.path(), 'utf8'))
  expect(evidence.filters.requestId).toBe(requestId)
  expect(evidence.items.map((item: { result: string }) => item.result)).toEqual(['OK', 'STARTED'])
  await expect(page.getByText('已导出 2 条审计事件。')).toBeVisible()
  await page.getByRole('button', { name: '主体与凭证', exact: true }).click()
  await page.getByRole('row').filter({ hasText: agent }).getByRole('button', { name: '管理凭证' }).click()
  await dialog.getByRole('button', { name: '撤销', exact: true }).click()
  await dialog.getByRole('button', { name: '确认撤销', exact: true }).click()
  await expect(dialog.getByText('已撤销', { exact: true })).toBeVisible()
  expect((await rpc('tools/list')).status()).toBe(401)
})

test('移动宽度下可登录且刷新后清除管理会话', async ({ page, request }) => {
  const title = '移动布局验证 ' + randomUUID().slice(0, 8)
  const seed = await request.post('/api/admin/v1/services', {
    headers: { authorization: 'Bearer ' + operator('AUTHOR') },
    data: { slug: 'mobile-layout-' + randomUUID().slice(0, 8), name: title },
  })
  expect(seed.status()).toBe(201)
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/')
  await login(page, 'AUDITOR')
  await expect(page.getByRole('button', { name: '打开 ' + title })).toBeVisible()
  await expect(page.getByRole('button', { name: '新建服务', exact: true })).toHaveCount(0)
  await expect(page.getByRole('button', { name: '跨服务审批', exact: true })).toHaveCount(0)
  await page.getByRole('button', { name: '审计日志', exact: true }).click()
  await page.getByText('更多筛选', { exact: true }).click()
  await expect(page.getByLabel('开始时间 (UTC)', { exact: true })).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await page.reload()
  await expect(page.getByRole('heading', { name: '登录控制台' })).toBeVisible()
})

test('从连接器预检报告定位受影响的活动发布并打开服务', async ({ page, request }) => {
  const suffix = randomUUID().slice(0, 8)
  const slug = 'aaa-ui-connector-impact-' + suffix
  const title = '连接器影响 ' + suffix
  const route = '/services/' + slug
  const admin = adminRequests(request)
  const draft = { name: title, description: '', instructions: '',
    capabilities: inventoryExample().filter(item => item.kind === 'TOOL') }
  await admin('AUTHOR', 'POST', '/services', { slug, name: title }, 201)
  await admin('AUTHOR', 'PUT', route + '/draft', { expectedDraftVersion: 0, draft }, 200)
  const fixture = await admin('AUTHOR', 'POST', route + '/tests', { expectedDraftVersion: 1 }, 201)
  const release = await admin('AUTHOR', 'POST', route + '/releases', { version: '1.0.0',
    expectedDraftVersion: 1, expectedEpoch: 0, reportId: fixture.id, summary: '验证连接器变更影响' }, 201)
  const candidate = route + '/releases/' + release.id
  await admin('REVIEWER', 'POST', candidate + '/review',
    { manifestHash: release.manifestHash, approve: true, note: '已检查工具' }, 200)
  await admin('AUTHOR', 'POST', candidate + '/activate', { manifestHash: release.manifestHash, expectedEpoch: 0 }, 200)

  await page.goto('/')
  await login(page, 'AUDITOR')
  await page.getByRole('button', { name: '后端操作', exact: true }).click()
  await page.getByRole('button', { name: '检查目录影响' }).click()
  const dialog = page.getByRole('dialog', { name: '连接器变更影响' })
  await dialog.getByLabel('连接器预检报告 JSON').setInputFiles({
    name: 'connectors-report.json', mimeType: 'application/json',
    buffer: Buffer.from(JSON.stringify({ ok: true, writesEnabled: false, operations: [], issues: [], changes: [] })),
  })
  await dialog.getByRole('button', { name: '检查活动发布' }).click()
  const open = dialog.getByRole('button', { name: '打开服务 ' + slug, exact: true })
  for (let pageNumber = 0; pageNumber < 10; pageNumber++) {
    await expect(dialog.getByRole('status')).toContainText('已检查')
    if (await open.isVisible()) break
    const next = dialog.getByRole('button', { name: '继续检查下一页' })
    await expect(next).toBeEnabled()
    const scanned = await dialog.getByRole('status').textContent()
    await next.click()
    await expect(dialog.getByRole('status')).not.toHaveText(scanned ?? '')
  }
  const service = dialog.locator('section').filter({ hasText: slug })
  await expect(service.getByRole('cell', { name: '候选目录缺少操作' })).toBeVisible()
  const downloaded = page.waitForEvent('download')
  await dialog.getByRole('button', { name: '下载影响报告' }).click()
  const report = JSON.parse(readFileSync(await (await downloaded).path(), 'utf8'))
  expect(report).toMatchObject({ tenant: 'acme', items: expect.arrayContaining([expect.objectContaining({
    service: slug, capabilities: expect.arrayContaining([expect.objectContaining({ key: 'server_disk_usage' })]),
  })]) })
  await open.click()
  await expect(page.getByRole('heading', { name: title, exact: true })).toBeVisible()
})

test('开发者复验活动版本并由审核人查看模拟测试来源', async ({ page, request }) => {
  const suffix = randomUUID().slice(0, 8)
  const slug = 'ui-revalidate-' + suffix
  const title = '复验巡检 ' + suffix
  const route = '/services/' + slug
  const admin = adminRequests(request)
  const draft = { name: title, capabilities: inventoryExample().filter(item => item.kind === 'TOOL') }
  await admin('AUTHOR', 'POST', '/services', { slug, name: title }, 201)
  await admin('AUTHOR', 'PUT', route + '/draft', { expectedDraftVersion: 0, draft }, 200)
  const fixture = await admin('AUTHOR', 'POST', route + '/tests', { expectedDraftVersion: 1 }, 201)
  const release = await admin('AUTHOR', 'POST', route + '/releases', { version: '1.0.0',
    expectedDraftVersion: 1, expectedEpoch: 0, reportId: fixture.id, summary: '初始巡检版本' }, 201)
  const active = route + '/releases/' + release.id
  await admin('REVIEWER', 'POST', active + '/review', { manifestHash: release.manifestHash, approve: true, note: '确认配置' }, 200)
  await admin('AUTHOR', 'POST', active + '/activate', { manifestHash: release.manifestHash, expectedEpoch: 0 }, 200)

  await page.goto('/')
  await login(page, 'AUTHOR')
  await page.getByRole('button', { name: '打开 ' + title }).click()
  await page.getByRole('button', { name: '发布管理', exact: true }).click()
  await page.getByRole('button', { name: '复验活动版本', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await expect(dialog.getByText('来源活动版本 1.0.0')).toBeVisible()
  await dialog.getByLabel('版本号').fill('1.0.1')
  await dialog.getByLabel('变更摘要').fill('按当前部署的连接器目录复验')
  await dialog.getByRole('button', { name: '创建复验候选', exact: true }).click()
  const candidate = page.getByRole('row').filter({ has: page.getByText('1.0.1', { exact: true }) })
  await expect(candidate.getByText('待审核', { exact: true })).toBeVisible()

  await switchOperator(page, 'REVIEWER')
  await page.getByRole('button', { name: '打开 ' + title }).click()
  await page.getByRole('button', { name: '发布管理', exact: true }).click()
  await candidate.getByRole('button', { name: '审核', exact: true }).click()
  await expect(dialog.getByText('1 项模拟测试 · 通过')).toBeVisible()
  await expect(dialog.getByText('来源活动版本 1.0.0')).toBeVisible()
})

test('审核人从跨服务审批批准工单，Agent 以同一请求标识完成写入', async ({ page, request }) => {
  const suffix = randomUUID().slice(0, 8)
  const slug = 'ui-maintenance-' + suffix
  const title = '工单审批 ' + suffix
  const agent = 'write-agent-' + suffix
  const route = '/services/' + slug

  const admin = adminRequests(request)

  await admin('AUTHOR', 'POST', '/services', { slug, name: title }, 201)
  const draft = { name: title, description: '', instructions: '', capabilities: [maintenanceExample()] }
  await admin('AUTHOR', 'PUT', route + '/draft', { expectedDraftVersion: 0, draft }, 200)
  const report = await admin('AUTHOR', 'POST', route + '/tests', { expectedDraftVersion: 1 }, 201)
  const release = await admin('AUTHOR', 'POST', route + '/releases', { version: '1.0.0',
    expectedDraftVersion: 1, expectedEpoch: 0, reportId: report.id, summary: '部署模拟工单工具' }, 201)
  const candidate = route + '/releases/' + release.id
  await admin('REVIEWER', 'POST', candidate + '/review',
    { manifestHash: release.manifestHash, approve: true, note: '已检查模拟工单' }, 200)
  await admin('AUTHOR', 'POST', candidate + '/activate', { manifestHash: release.manifestHash, expectedEpoch: 0 }, 200)
  await admin('AUTHOR', 'POST', '/subjects', { slug: agent, name: '工单 Agent' }, 201)
  const key = await admin('AUTHOR', 'POST', '/subjects/' + agent + '/api-keys', { days: 1 }, 201)
  const grant = route + '/grants/' + agent
  const policy = await admin('AUTHOR', 'GET', grant, undefined, 200)
  await admin('AUTHOR', 'PUT', grant, { expectedPolicyEpoch: policy.policyEpoch, connect: true,
    capabilities: [{ kind: 'TOOL', key: 'request_maintenance', discover: true, use: true, submitWrite: true,
      allowedAssets: ['SERVER-001'] }] }, 200)

  const args = { request_key: randomUUID(), asset_id: 'SERVER-001', note: '维修窗口内安排巡检' }
  const call = async () => {
    const response = await request.post('/mcp/acme/' + slug + '/legacy', {
      headers: { authorization: 'Bearer ' + key.secret, accept: 'application/json, text/event-stream' },
      data: { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'request_maintenance', arguments: args } },
    })
    expect(response.status()).toBe(200)
    return (await response.json()).result
  }
  expect((await call()).content[0].text).toContain('WRITE_APPROVAL_REQUIRED')
  await page.goto('/')
  await login(page, 'REVIEWER')
  await page.getByRole('button', { name: '跨服务审批', exact: true }).click()
  await page.getByLabel('服务标识', { exact: true }).fill(slug)
  await page.getByRole('button', { name: '查询', exact: true }).click()
  const row = page.getByRole('row').filter({ has: page.getByRole('cell', { name: slug, exact: true }) })
  await row.getByRole('button', { name: '打开申请' }).click()
  const dialog = page.getByRole('dialog')
  await expect(dialog.getByText(slug, { exact: true })).toBeVisible()
  await expect(dialog.getByText(new RegExp(args.note))).toBeVisible()
  await dialog.getByLabel('审批意见').fill('确认资产和维护窗口')
  await dialog.getByRole('button', { name: '批准申请' }).click()
  await expect(page.getByText('已批准。Agent 可使用原 request_key 执行。')).toBeVisible()
  await expect(page.getByRole('heading', { name: '暂无待审核申请' })).toBeVisible()
  await page.getByRole('button', { name: '待对账', exact: true }).click()
  await expect(page.getByRole('heading', { name: '暂无待对账申请' })).toBeVisible()
  const executed = await call()
  expect(executed.isError).toBe(false)
  expect(executed.structuredContent.status).toBe('queued')
  expect((await call()).structuredContent.maintenance_id).toBe(executed.structuredContent.maintenance_id)
  const history = await admin('REVIEWER', 'GET', route + '/write-requests', undefined, 200)
  await page.getByLabel('服务标识', { exact: true }).clear()
  await page.getByLabel('审批号', { exact: true }).fill(history.items[0].id)
  await page.getByRole('button', { name: '按审批号打开记录' }).click()
  await expect(dialog.getByText('已完成', { exact: true })).toBeVisible()
  await dialog.getByRole('button', { name: '关闭', exact: true }).click()
  await page.getByRole('button', { name: 'MCP 服务', exact: true }).click()
  await page.getByRole('button', { name: '打开 ' + title }).click()
  await page.getByRole('navigation', { name: '服务管理' }).getByRole('button', { name: '业务审批' }).click()
  await expect(page.getByRole('cell', { name: '已完成' })).toBeVisible()
  await page.getByRole('button', { name: '打开申请' }).click()
  await expect(dialog.getByText('已完成', { exact: true })).toBeVisible()
})

test('审核人须选择对账结论，冲突后显示其他审核人的结果', async ({ page }) => {
  const id = randomUUID()
  const service = 'oa-work-orders'
  const item = {
    id, state: 'UNKNOWN', tool: 'process_oa_work_order', subject: 'finance-user',
    expiresAt: '2026-12-11T07:01:00Z', createdAt: '2026-12-11T06:46:00Z',
  }
  let changed = false
  await page.route('**/api/admin/v1/write-queue?**', route => route.fulfill({
    json: { data: { items: route.request().url().includes('RECONCILE') ? [{ service, request: item }] : [], nextCursor: null } },
  }))
  const path = '**/api/admin/v1/services/' + service + '/write-requests/' + id
  await page.route(path, route => route.fulfill({ json: {
    data: { request: changed ? { ...item, state: 'RECONCILED', reconciliation: 'APPLIED',
      reconciledBy: 'other-reviewer', reconciliationNote: '已核对 OA 台账' } : item },
  } }))
  await page.route(path + '/reconciliation', route => {
    expect(route.request().postDataJSON()).toEqual({ outcome: 'NOT_APPLIED', evidence: '核对模拟工单' })
    changed = true
    return route.fulfill({ status: 409, json: { detail: '已由其他审核人处理' } })
  })
  await page.goto('/')
  await login(page, 'REVIEWER')
  await page.getByRole('button', { name: '跨服务审批', exact: true }).click()
  await page.getByRole('button', { name: '待对账', exact: true }).click()
  await page.getByRole('button', { name: '打开申请' }).click()
  const dialog = page.getByRole('dialog')
  const submit = dialog.getByRole('button', { name: '确认对账' })
  await dialog.getByLabel('对账证据').fill('核对模拟工单')
  await expect(submit).toBeDisabled()
  await dialog.getByLabel('外部结果').selectOption('NOT_APPLIED')
  await submit.click()
  await expect(dialog.getByRole('alert')).toContainText('已由其他审核人处理')
  await expect(dialog.getByText('已对账', { exact: true })).toBeVisible()
  await expect(submit).toHaveCount(0)
})

test('ERP 撤权可按员工查询，审核员登记人工核对并打开审计', async ({ page }) => {
  const requestId = randomUUID()
  const reconciliationId = randomUUID()
  const grantId = randomUUID()
  const recordedAt = '2026-11-25T12:30:00Z'
  const attention = {
    id: '43', grantId, requestId, subject: 'earth-employee', connection: 'erp-east', account: 'ERP_EAST_01',
    state: 'ATTENTION', requestedBy: 'workload-employee', attempts: 9, deadlineAt: recordedAt,
    nextAttemptAt: null, lastAttemptAt: '2026-11-25T12:28:00Z', lastResult: 'ERP_UNAVAILABLE',
    reconciliation: null,
  }
  const reconciled = {
    ...attention, state: 'RECONCILED',
    reconciliation: { reference: 'ERP-OPS-117', reviewer: 'reviewer', requestId: reconciliationId, recordedAt },
  }
  let recorded = false
  await page.route('**/api/admin/v1/employee-revocations?**', async route => {
    const query = new URL(route.request().url()).searchParams
    const selected = recorded ? reconciled : attention
    const matches = (!query.get('subject') || query.get('subject') === selected.subject)
      && (!query.get('connection') || query.get('connection') === selected.connection)
      && (!query.get('state') || query.get('state') === selected.state)
    await route.fulfill({ json: { data: { items: matches ? [selected] : [], nextCursor: null }, requestId } })
  })
  await page.route('**/api/admin/v1/employee-revocations/*/reconciliation', async route => {
    expect(route.request().method()).toBe('POST')
    expect(route.request().postDataJSON()).toEqual({ reference: reconciled.reconciliation.reference })
    recorded = true
    await route.fulfill({ json: { data: reconciled, requestId: reconciliationId } })
  })
  await page.route('**/api/admin/v1/audit?**', async route => {
    const params = new URL(route.request().url()).searchParams
    expect(params.get('requestId')).toBe(reconciliationId)
    await route.fulfill({ json: { data: { items: [{
      id: '12', requestId: reconciliationId, subject: 'reviewer', service: null, releaseId: null,
      action: 'EMPLOYEE_OAUTH_ERP_RECONCILE', result: 'RECONCILED', target: 'erp-east/earth-employee',
      durationMs: 0, createdAt: recordedAt,
    }], nextCursor: null }, requestId } })
  })

  await page.goto('/')
  await login(page, 'AUTHOR')
  const nav = page.getByRole('navigation', { name: '控制台导航' })
  await expect(nav.getByRole('button', { name: 'ERP 撤权' })).toHaveCount(0)
  await switchOperator(page, 'AUDITOR')
  await nav.getByRole('button', { name: 'ERP 撤权' }).click()
  await page.getByRole('button', { name: '查看详情' }).click()
  const dialog = page.getByRole('dialog', { name: 'ERP 撤权详情' })
  await expect(dialog.getByText('ERP 接口未确认撤销')).toBeVisible()
  await expect(dialog.getByRole('button', { name: '登记人工核对' })).toHaveCount(0)
  await dialog.getByRole('button', { name: '关闭', exact: true }).first().click()

  await switchOperator(page, 'REVIEWER')
  await nav.getByRole('button', { name: 'ERP 撤权' }).click()
  await page.getByLabel('连接标识').fill('erp-east')
  await page.getByLabel('员工主体').fill('earth-employee')
  await page.getByLabel('撤权状态').selectOption('ATTENTION')
  const search = page.waitForRequest(request => request.url().includes('state=ATTENTION'))
  await page.getByRole('button', { name: '查询', exact: true }).click()
  expect(new URL((await search).url()).searchParams.get('subject')).toBe('earth-employee')
  await page.getByRole('button', { name: '查看详情' }).click()
  await dialog.getByLabel('ERP 工单号或回执号').fill(reconciled.reconciliation.reference)
  await dialog.getByRole('button', { name: '登记人工核对' }).click()
  await expect(dialog.getByText('已登记人工核对', { exact: true })).toBeVisible()
  await expect(dialog.getByText('ERP-OPS-117', { exact: true })).toBeVisible()
  await dialog.getByRole('button', { name: '查看人工核对审计' }).click()
  await expect(page.getByRole('heading', { name: '审计日志' })).toBeVisible()
  await expect(page.getByLabel('请求 ID', { exact: true })).toHaveValue(reconciliationId)
  await expect(page.getByRole('cell', { name: /登记 ERP 人工核对/ })).toBeVisible()
})
