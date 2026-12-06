#!/usr/bin/env node
import { EnterpriseMcpClient } from './client.mjs'
import { maxRequestBytes } from './transport.mjs'

const [command, value, ...extra] = process.argv.slice(2)
const usage = `Usage: emp-mcp <command>
  check
  list-tools | list-resources | list-templates | list-prompts [cursor]
  call <tool> | get-prompt <name>  (arguments as a JSON object on stdin)
  read-resource <uri>

Set EMP_MCP_ENDPOINT and EMP_AGENT_KEY in the process environment.`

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
  if (!command || command === '--help' || command === '-h') {
    console.log(usage)
    return
  }
  if (extra.length) throw new Error(usage)
  const client = new EnterpriseMcpClient({ endpoint: process.env.EMP_MCP_ENDPOINT, token: process.env.EMP_AGENT_KEY })
  const page = { cursor: value }
  let result
  switch (command) {
    case 'check':
      if (value) throw new Error(usage)
      result = { protocol: client.protocol, discovery: await client.connect(), tools: await client.listTools() }
      break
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
