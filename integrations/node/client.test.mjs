import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { readFileSync } from 'node:fs'
import { createServer } from 'node:http'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { EnterpriseMcpClient } from './client.mjs'

const live = process.env.EMP_CLIENT_TEST_STATE && process.env.EMP_E2E_URL
const service = process.env.EMP_E2E_URL + '/mcp/acme/release-inspection/'
const token = live ? JSON.parse(readFileSync(process.env.EMP_CLIENT_TEST_STATE, 'utf8')).agent : undefined
const tool = 'server_disk_usage'
const args = { asset_id: 'SERVER-001' }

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

async function command(file, arguments_, input) {
  const child = spawn(process.execPath, [fileURLToPath(new URL(file, import.meta.url)), ...arguments_], {
    timeout: 20000,
    env: { ...process.env, EMP_MCP_ENDPOINT: service + 'legacy', EMP_AGENT_KEY: token },
    stdio: ['pipe', 'pipe', 'pipe'],
  })
  let stdout = ''
  let stderr = ''
  child.stdout.setEncoding('utf8').on('data', chunk => { stdout += chunk })
  child.stderr.setEncoding('utf8').on('data', chunk => { stderr += chunk })
  const closed = once(child, 'close')
  child.stdin.end(input)
  const [code] = await closed
  assert.equal(code, 0)
  assert.equal(stderr, '')
  return stdout
}

test('standalone CLI reads JSON and returns structured tool output', { skip: !live }, async () => {
  const output = await command('./cli.mjs', ['call', tool], JSON.stringify(args))
  assert.equal(JSON.parse(output).structuredContent.usage_percent, 68)
})

test('stdio host negotiates Legacy and receives the original request ids', { skip: !live }, async () => {
  const requests = [
    { id: 'first', method: 'initialize', params: { protocolVersion: '2025-11-25', capabilities: {},
      clientInfo: { name: 'fixture-desktop', version: '1.0.0' } } },
    { method: 'notifications/initialized' },
    { id: 2, method: 'tools/call', params: { name: tool, arguments: args } },
  ]
  const output = await command('./stdio.mjs', [], requests.map(item => JSON.stringify({ jsonrpc: '2.0', ...item })).join('\n') + '\n')
  const replies = output.trim().split('\n').map(line => JSON.parse(line))
  assert.deepEqual(replies.map(reply => reply.id), ['first', 2])
  assert.equal(replies[0].result.protocolVersion, '2025-11-25')
  assert.equal(replies[1].result.structuredContent.usage_percent, 68)
})
