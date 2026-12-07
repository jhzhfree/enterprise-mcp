#!/usr/bin/env node
import { parseArgs } from 'node:util'
import { EnterpriseMcpClient, McpError } from './client.mjs'
import { compareDiscovery, discoveryPages, expectedDiscovery } from './discovery.mjs'
import { localConnection, readLocalJson } from './profile.mjs'
import { maxRequestBytes } from './transport.mjs'

const usage = `Usage: emp-mcp <command>
  check [--expect-tool <name> | --expect-discovery <file>]
  list-tools | list-resources | list-templates | list-prompts [cursor]
  call <tool> | get-prompt <name>  (arguments as a JSON object on stdin)
  read-resource <uri>

Use --profile <file> [--protocol legacy|modern] [--origin <url>] or set EMP_MCP_ENDPOINT.
Set EMP_AGENT_KEY in the process environment.`

async function check(connection, expected, expectationFile) {
  const report = { ok: false, stage: 'configuration' }
  try {
    if (expected !== undefined && expectationFile !== undefined) {
      throw new TypeError('Choose either --expect-tool or --expect-discovery.')
    }
    if (expected !== undefined && !/^[a-z][a-z0-9_]{1,63}$/.test(expected)) {
      throw new TypeError('Set a valid MCP tool name for --expect-tool.')
    }
    const expectation = expectationFile === undefined ? undefined
      : expectedDiscovery(await readLocalJson(expectationFile, 'discovery expectation'))
    const client = new EnterpriseMcpClient(await localConnection(connection))
    report.protocol = client.protocol
    report.stage = 'connection'
    report.discovery = await client.connect()
    report.stage = 'discovery'
    if (expectation) {
      const { matches, differences, checkedPages } = await compareDiscovery(client, expectation)
      Object.assign(report, { differences, checkedPages })
      if (!matches) {
        report.stage = 'visibility'
        report.error = { code: 'DISCOVERY_MISMATCH', message: 'Discovered capability keys differ from the expectation.' }
      }
    } else {
      let visible = false
      for await (const page of discoveryPages(options => client.listTools(options), 'tools')) {
        report.tools ??= page
        report.checkedPages = (report.checkedPages ?? 0) + 1
        visible = page.tools.some(tool => tool?.name === expected)
        if (expected === undefined || visible) break
      }
      if (expected !== undefined) report.expectedTool = { name: expected, visible }
      if (report.expectedTool?.visible === false) {
        report.stage = 'tool'
        report.error = { code: 'TOOL_NOT_VISIBLE', message: 'The selected Agent cannot discover the expected tool.' }
      }
    }
    if (!report.error) {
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
      origin: { type: 'string' }, 'expect-tool': { type: 'string' }, 'expect-discovery': { type: 'string' } },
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
    return check(connection, values['expect-tool'], values['expect-discovery'])
  }
  if (values['expect-tool'] !== undefined || values['expect-discovery'] !== undefined) throw new Error(usage)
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
