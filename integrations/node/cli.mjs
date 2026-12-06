#!/usr/bin/env node
import { parseArgs } from 'node:util'
import { EnterpriseMcpClient, McpError } from './client.mjs'
import { localConnection } from './profile.mjs'
import { maxRequestBytes } from './transport.mjs'

const usage = `Usage: emp-mcp <command>
  check [--expect-tool <name>]
  list-tools | list-resources | list-templates | list-prompts [cursor]
  call <tool> | get-prompt <name>  (arguments as a JSON object on stdin)
  read-resource <uri>

Use --profile <file> [--protocol legacy|modern] [--origin <url>] or set EMP_MCP_ENDPOINT.
Set EMP_AGENT_KEY in the process environment.`

function checkedPage(page) {
  if (!Array.isArray(page?.tools) || (page.nextCursor != null && typeof page.nextCursor !== 'string')) {
    throw new McpError('The server returned an invalid tool page.', 'RESPONSE')
  }
  return page
}

async function check(connection, expected) {
  const report = { ok: false, stage: 'configuration' }
  try {
    if (expected !== undefined && !/^[a-z][a-z0-9_]{1,63}$/.test(expected)) {
      throw new TypeError('Set a valid MCP tool name for --expect-tool.')
    }
    const client = new EnterpriseMcpClient(await localConnection(connection))
    report.protocol = client.protocol
    report.stage = 'connection'
    report.discovery = await client.connect()
    report.stage = 'discovery'
    report.tools = checkedPage(await client.listTools())
    report.checkedPages = 1
    if (expected !== undefined) {
      let page = report.tools
      const seen = new Set()
      while (!page.tools.some(tool => tool?.name === expected) && page.nextCursor) {
        if (seen.has(page.nextCursor)) throw new McpError('The server repeated a tool cursor.', 'RESPONSE')
        seen.add(page.nextCursor)
        page = checkedPage(await client.listTools({ cursor: page.nextCursor }))
        report.checkedPages++
      }
      report.expectedTool = { name: expected, visible: page.tools.some(tool => tool?.name === expected) }
    }
    if (report.expectedTool?.visible === false) {
      report.stage = 'tool'
      report.error = { code: 'TOOL_NOT_VISIBLE', message: 'The selected Agent cannot discover the expected tool.' }
    } else {
      report.ok = true
      report.stage = 'complete'
    }
  } catch (error) {
    report.error = error instanceof McpError
      ? { code: error.code, message: error.message, httpStatus: error.status, problemCode: error.problemCode,
        rpcCode: error.rpcCode, requestId: error.requestId }
      : { code: 'CONFIGURATION', message: error.message }
  }
  if (!report.ok) process.exitCode = 1
  console.log(JSON.stringify(report, null, 2))
}

async function jsonInput() {
  if (process.stdin.isTTY) return {}
  const chunks = []
  let bytes = 0
  for await (const chunk of process.stdin) {
    bytes += chunk.length
    if (bytes > maxRequestBytes) throw new Error('The arguments exceed the MCP request size limit.')
    chunks.push(chunk)
  }
  const source = Buffer.concat(chunks).toString('utf8').trim()
  if (!source) return {}
  let args
  try {
    args = JSON.parse(source)
  } catch {
    throw new Error('Tool or prompt arguments must be a JSON object.')
  }
  if (!args || typeof args !== 'object' || Array.isArray(args)) {
    throw new Error('Tool or prompt arguments must be a JSON object.')
  }
  return args
}

async function run() {
  const { values, positionals } = parseArgs({
    allowPositionals: true,
    options: { help: { type: 'boolean', short: 'h' }, profile: { type: 'string' }, protocol: { type: 'string' },
      origin: { type: 'string' }, 'expect-tool': { type: 'string' } },
  })
  const [command, value, ...extra] = positionals
  if (!command || values.help) {
    console.log(usage)
    return
  }
  if (extra.length) throw new Error(usage)
  const connection = { profile: values.profile, protocol: values.protocol, origin: values.origin }
  if (command === 'check') {
    if (value !== undefined) throw new Error(usage)
    return check(connection, values['expect-tool'])
  }
  if (values['expect-tool'] !== undefined) throw new Error(usage)
  const client = new EnterpriseMcpClient(await localConnection(connection))
  const page = { cursor: value }
  let result
  switch (command) {
    case 'list-tools': result = await client.listTools(page); break
    case 'list-resources': result = await client.listResources(page); break
    case 'list-templates': result = await client.listResourceTemplates(page); break
    case 'list-prompts': result = await client.listPrompts(page); break
    case 'call':
      if (!value) throw new Error(usage)
      result = await client.callTool(value, await jsonInput())
      if (result.isError) process.exitCode = 1
      break
    case 'read-resource':
      if (!value) throw new Error(usage)
      result = await client.readResource(value)
      break
    case 'get-prompt':
      if (!value) throw new Error(usage)
      result = await client.getPrompt(value, await jsonInput())
      break
    default: throw new Error(usage)
  }
  console.log(JSON.stringify(result, null, 2))
}

try {
  await run()
} catch (error) {
  console.error(error.message + (error.requestId ? ' (request ' + error.requestId + ')' : ''))
  process.exitCode = 1
}
