import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { expect, test, type Page } from '@playwright/test'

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
  await dialog.getByLabel('审核意见').fill('确认配置和样例均为只读')
  await dialog.getByRole('button', { name: '批准', exact: true }).click()
  await expect(page.getByText('已批准', { exact: true })).toBeVisible()

  await switchOperator(page, 'AUTHOR')
  await page.getByRole('button', { name: '打开 ' + title }).click()
  await page.getByRole('button', { name: '发布管理', exact: true }).click()
  await page.getByRole('button', { name: '激活', exact: true }).click()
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
  const list = await rpc('tools/list')
  expect(list.status()).toBe(200)
  expect((await list.json()).result.tools.map((tool: { name: string }) => tool.name)).toEqual(['server_disk_usage'])
  const result = await rpc('tools/call', { name: 'server_disk_usage', arguments: { asset_id: 'SERVER-001' } })
  expect(result.status()).toBe(200)
  expect((await result.json()).result.structuredContent).toEqual({ asset_id: 'SERVER-001', mount: '/', usage_percent: 68 })

  await page.getByRole('button', { name: '审计日志', exact: true }).click()
  await page.getByLabel('按服务标识过滤').fill(slug)
  await page.getByRole('button', { name: '查询', exact: true }).click()
  await expect(page.getByRole('row').filter({ hasText: '工具调用' }).filter({ hasText: 'OK' })).toHaveCount(1)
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
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await page.reload()
  await expect(page.getByRole('heading', { name: '登录控制台' })).toBeVisible()
})
