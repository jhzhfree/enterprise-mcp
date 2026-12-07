import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { EnterpriseMcpClient, resolveConnectionProfile } from './client.mjs'

const live = process.env.EMP_CLIENT_TEST_STATE && process.env.EMP_E2E_URL
const service = process.env.EMP_E2E_URL + '/mcp/acme/release-inspection/'
const token = live ? JSON.parse(readFileSync(process.env.EMP_CLIENT_TEST_STATE, 'utf8')).agent : undefined
const tool = 'server_disk_usage'
const args = { asset_id: 'SERVER-001' }

const exampleProfile = {
  schemaVersion: 1, tenant: 'acme', service: 'release-inspection', origin: null, transport: 'streamable-http',
  endpoints: [
    { protocol: 'legacy', protocolVersion: '2025-11-25', path: '/mcp/acme/release-inspection/legacy' },
    { protocol: 'modern', protocolVersion: '2026-07-28', path: '/mcp/acme/release-inspection/modern' },
  ],
}

test('resolves the selected profile without overriding a published origin or service path', () => {
  const origin = 'https://publisher.example.test'
  const profile = { ...exampleProfile, origin }
  assert.deepEqual(resolveConnectionProfile(profile, { protocol: 'modern' }),
    { endpoint: origin + '/mcp/acme/release-inspection/modern', protocol: 'modern' })
  assert.throws(() => resolveConnectionProfile(profile, { origin: 'https://other.example.test' }), /differs/)
  assert.throws(() => resolveConnectionProfile({ ...profile, service: 'other-service' }), /selected MCP protocol and service path/)
  assert.throws(() => resolveConnectionProfile(exampleProfile), /Set the origin/)
  assert.equal(resolveConnectionProfile(exampleProfile, { origin }).endpoint, origin + '/mcp/acme/release-inspection/legacy')
  assert.throws(() => resolveConnectionProfile({ ...profile, schemaVersion: 2 }), /version 1/)
})

test('only accepts secure remote endpoints and selects the declared protocol', () => {
  assert.throws(() => new EnterpriseMcpClient({ endpoint: 'http://inventory.example.invalid/legacy', token: 'fixture' }),
    /Use an HTTPS MCP endpoint/)
  assert.throws(() => new EnterpriseMcpClient({ endpoint: 'https://inventory.example.invalid/legacy?secret=fixture', token: 'fixture' }),
    /Use an HTTPS MCP endpoint/)
  assert.equal(new EnterpriseMcpClient({ endpoint: 'https://inventory.example.invalid/mcp/acme/inventory/modern', token: 'fixture' }).protocol,
    'modern')
})

test('requests fresh authorization headers for Modern calls and retains the MCP routing headers', async t => {
  const headers = []
  const listener = createServer(async (request, response) => {
    const chunks = []
    for await (const chunk of request) chunks.push(chunk)
    const message = JSON.parse(Buffer.concat(chunks))
    headers.push(request.headers)
    response.setHeader('Content-Type', 'application/json')
    response.end(JSON.stringify({ jsonrpc: '2.0', id: message.id, result: { contents: [] } }))
  })
  listener.listen(0, '127.0.0.1')
  await once(listener, 'listening')
  t.after(() => new Promise(resolve => listener.close(resolve)))
  const endpoint = `http://127.0.0.1:${listener.address().port}/modern`
  let proofs = 0
  const client = new EnterpriseMcpClient({ endpoint, authorize: request => {
    assert.equal(request.endpoint, endpoint)
    assert.equal(request.method, 'POST')
    return { Authorization: 'DPoP fixture', DPoP: 'proof-' + ++proofs }
  } })
  await client.readResource('emp://fixture/one')
  await client.readResource('emp://fixture/two')
  assert.deepEqual(headers.map(item => item.dpop), ['proof-1', 'proof-2'])
  assert.deepEqual(headers.map(item => item['mcp-name']), ['emp://fixture/one', 'emp://fixture/two'])
  assert.equal(headers[0]['mcp-method'], 'resources/read')
  assert.equal(headers[0]['mcp-protocol-version'], '2026-07-28')
})

test('embedded client discovers and calls an authorized tool over both MCP profiles', { skip: !live }, async () => {
  for (const mode of ['legacy', 'modern']) {
    const client = new EnterpriseMcpClient({ endpoint: service + mode, token })
    await client.connect()
    const page = await client.listTools()
    assert.ok(page.tools.some(item => item.name === tool))
    assert.equal((await client.callTool(tool, args)).structuredContent.usage_percent, 68)
    assert.equal((await client.readResource('emp://release/backup-guide')).contents[0].text,
      'MCP release smoke and recovery fixture')
  }
})

async function command(file, arguments_, input, { endpoint = service + 'legacy', credential = token, status = 0 } = {}) {
  const env = { ...process.env, EMP_AGENT_KEY: credential }
  if (endpoint === null) delete env.EMP_MCP_ENDPOINT
  else env.EMP_MCP_ENDPOINT = endpoint
  const child = spawn(process.execPath, [fileURLToPath(new URL(file, import.meta.url)), ...arguments_], {
    timeout: 20000,
    env,
    stdio: ['pipe', 'pipe', 'pipe'],
  })
  let stdout = ''
  let stderr = ''
  child.stdout.setEncoding('utf8').on('data', chunk => { stdout += chunk })
  child.stderr.setEncoding('utf8').on('data', chunk => { stderr += chunk })
  const closed = once(child, 'close')
  child.stdin.end(input)
  const [code] = await closed
  assert.equal(code, status, stderr)
  assert.equal(stderr, '')
  return stdout
}

test('check looks past the first page to verify visibility without calling tools', async t => {
  const methods = []
  const listener = createServer(async (request, response) => {
    const chunks = []
    for await (const chunk of request) chunks.push(chunk)
    const { method, id, params } = JSON.parse(Buffer.concat(chunks))
    methods.push(method)
    const result = method === 'server/discover' ? { supportedVersions: ['2026-07-28'] }
      : params.cursor ? { tools: [{ name: tool }] }
        : { tools: [{ name: 'other_tool' }], nextCursor: 'second-page' }
    response.setHeader('Content-Type', 'application/json')
    response.end(JSON.stringify({ jsonrpc: '2.0', id, result }))
  })
  listener.listen(0, '127.0.0.1')
  await once(listener, 'listening')
  t.after(() => new Promise(resolve => listener.close(resolve)))
  const options = { endpoint: `http://127.0.0.1:${listener.address().port}/modern`, credential: 'fixture' }
  const report = JSON.parse(await command('./cli.mjs', ['check', '--expect-tool', tool], '', options))
  assert.equal(report.ok, true)
  assert.equal(report.checkedPages, 2)
  assert.deepEqual(report.expectedTool, { name: tool, visible: true })
  assert.deepEqual(methods, ['server/discover', 'tools/list', 'tools/list'])
  const missing = JSON.parse(await command('./cli.mjs', ['check', '--expect-tool', 'missing_tool'], '', { ...options, status: 1 }))
  assert.equal(missing.stage, 'tool')
  assert.equal(missing.error.code, 'TOOL_NOT_VISIBLE')
})

test('checks complete discovery across capability kinds and reports later unexpected keys', async t => {
  const discovered = {
    'server/discover': { supportedVersions: ['2026-07-28'] },
    'resources/list': { resources: [{ uri: 'emp://inventory/guide' }] },
    'resources/templates/list': { resourceTemplates: [{ uriTemplate: 'inventory://assets/{asset_id}' }] },
    'prompts/list': { prompts: [{ name: 'inspection_report' }] },
  }
  const methods = []
  const listener = createServer(async (request, response) => {
    const chunks = []
    for await (const chunk of request) chunks.push(chunk)
    const { method, id, params } = JSON.parse(Buffer.concat(chunks))
    methods.push(method)
    let result = discovered[method]
    if (method === 'tools/list') {
      result = params.cursor === 'next+=' ? { tools: [{ name: 'other_tool' }] }
        : { tools: [{ name: tool }], nextCursor: 'next+=' }
    }
    response.setHeader('Content-Type', 'application/json')
    response.end(JSON.stringify({ jsonrpc: '2.0', id, result }))
  })
  listener.listen(0, '127.0.0.1')
  await once(listener, 'listening')
  t.after(() => new Promise(resolve => listener.close(resolve)))
  const dir = mkdtempSync(join(tmpdir(), 'emp-discovery-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  const path = join(dir, 'discovery.json')
  const flags = ['check', '--expect-discovery', path]
  const options = { endpoint: `http://127.0.0.1:${listener.address().port}/modern`, credential: 'fixture' }
  const visible = { tools: [tool], resources: ['emp://inventory/guide'],
    resourceTemplates: ['inventory://assets/{asset_id}'], prompts: ['expected_prompt'] }
  writeFileSync(path, JSON.stringify({ schemaVersion: 1, visible }))
  const report = JSON.parse(await command('./cli.mjs', flags, '', { ...options, status: 1 }))
  assert.equal(report.stage, 'visibility')
  assert.equal(report.error.code, 'DISCOVERY_MISMATCH')
  assert.equal(report.checkedPages, 5)
  assert.deepEqual(report.differences, {
    tools: { missing: [], unexpected: ['other_tool'] },
    resources: { missing: [], unexpected: [] },
    resourceTemplates: { missing: [], unexpected: [] },
    prompts: { missing: ['expected_prompt'], unexpected: ['inspection_report'] },
  })
  assert.deepEqual(methods, ['server/discover', 'tools/list', 'tools/list', 'resources/list', 'resources/templates/list', 'prompts/list'])

  visible.tools = [tool, tool]
  writeFileSync(path, JSON.stringify({ schemaVersion: 1, visible }))
  const invalid = JSON.parse(await command('./cli.mjs', flags, '', { ...options, status: 1 }))
  assert.equal(invalid.stage, 'configuration')
  assert.equal(methods.length, 6)
})

async function savedProfile(t) {
  const tenants = JSON.parse(readFileSync(process.env.EMP_BOOTSTRAP_FILE, 'utf8'))
  const author = tenants.find(tenant => tenant.slug === 'acme').operators.find(operator => operator.role === 'AUTHOR')
  const response = await fetch(process.env.EMP_E2E_URL + '/api/admin/v1/services/release-inspection/connection-profile', {
    headers: { Authorization: 'Bearer ' + author.secret },
  })
  assert.equal(response.status, 200)
  const { data: profile } = await response.json()
  assert.equal(profile.origin, null)
  const dir = mkdtempSync(join(tmpdir(), 'emp-profile-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  const path = join(dir, 'connection.json')
  writeFileSync(path, JSON.stringify(profile))
  return ['--profile', path, '--origin', process.env.EMP_E2E_URL]
}

test('check consumes a real service profile and reports authentication failures with a request ID', { skip: !live }, async t => {
  const profile = await savedProfile(t)
  const options = { endpoint: null }
  const flags = ['check', ...profile, '--protocol', 'modern', '--expect-tool', tool]
  const success = JSON.parse(await command('./cli.mjs', flags, '', options))
  assert.equal(success.ok, true)
  assert.equal(success.protocol, 'modern')
  assert.deepEqual(success.expectedTool, { name: tool, visible: true })
  const badKey = 'invalid-fixture-key'
  const output = await command('./cli.mjs', flags, '', { ...options, credential: badKey, status: 1 })
  assert.ok(!output.includes(badKey))
  const denied = JSON.parse(output)
  assert.equal(denied.ok, false)
  assert.equal(denied.stage, 'connection')
  assert.equal(denied.error.httpStatus, 401)
  assert.equal(denied.error.problemCode, 'UNAUTHORIZED')
  assert.match(denied.error.requestId, /^[a-f0-9-]{36}$/)
  const mismatch = JSON.parse(await command('./cli.mjs', flags, '', { status: 1 }))
  assert.equal(mismatch.stage, 'configuration')
  assert.equal(mismatch.error.code, 'CONFIGURATION')
})

test('standalone CLI reads JSON and returns structured tool output', { skip: !live }, async () => {
  const output = await command('./cli.mjs', ['call', tool], JSON.stringify(args))
  assert.equal(JSON.parse(output).structuredContent.usage_percent, 68)
})

test('stdio host reads the connection profile and receives the original request ids', { skip: !live }, async t => {
  const requests = [
    { id: 'first', method: 'initialize', params: { protocolVersion: '2025-11-25', capabilities: {},
      clientInfo: { name: 'fixture-desktop', version: '1.0.0' } } },
    { method: 'notifications/initialized' },
    { id: 2, method: 'tools/call', params: { name: tool, arguments: args } },
  ]
  const profile = await savedProfile(t)
  const input = requests.map(item => JSON.stringify({ jsonrpc: '2.0', ...item })).join('\n') + '\n'
  const output = await command('./stdio.mjs', profile, input, { endpoint: null })
  const replies = output.trim().split('\n').map(line => JSON.parse(line))
  assert.deepEqual(replies.map(reply => reply.id), ['first', 2])
  assert.equal(replies[0].result.protocolVersion, '2025-11-25')
  assert.equal(replies[1].result.structuredContent.usage_percent, 68)
})
