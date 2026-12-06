#!/usr/bin/env node
import { once } from 'node:events'
import { parseArgs } from 'node:util'
import { localConnection } from './profile.mjs'
import { createTransport, maxRequestBytes, McpError } from './transport.mjs'

async function* lines() {
  let partial = Buffer.alloc(0)
  for await (const chunk of process.stdin) {
    const data = Buffer.concat([partial, chunk])
    let start = 0
    let end
    while ((end = data.indexOf(10, start)) !== -1) {
      if (end - start > maxRequestBytes) throw new Error('An MCP message exceeds the size limit.')
      yield data.toString('utf8', start, end)
      start = end + 1
    }
    partial = data.subarray(start)
    if (partial.length > maxRequestBytes) throw new Error('An MCP message exceeds the size limit.')
  }
  if (partial.length) yield partial.toString('utf8')
}

const failure = (id, code, message) => ({ jsonrpc: '2.0', id, error: { code, message } })

async function relay(line, exchange) {
  let message
  try {
    message = JSON.parse(line)
  } catch {
    return failure(null, -32700, 'Invalid JSON.')
  }
  const id = message?.id
  const validId = Number.isSafeInteger(id) || (typeof id === 'string' && id.length > 0 && id.length <= 128)
  if (message?.jsonrpc !== '2.0' || typeof message.method !== 'string' ||
      (!validId && (id !== undefined || !message.method.startsWith('notifications/')))) {
    return failure(null, -32600, 'Invalid MCP message.')
  }
  try {
    return (await exchange(message))?.payload
  } catch (error) {
    const detail = error instanceof McpError ? error.message : 'The MCP request could not be sent.'
    if (validId) return failure(id, -32000, detail)
    console.error(detail)
  }
}

try {
  const { values } = parseArgs({ options: { profile: { type: 'string' }, origin: { type: 'string' } } })
  const transport = createTransport(await localConnection({
    profile: values.profile, origin: values.origin, protocol: values.profile === undefined ? undefined : 'legacy',
  }))
  if (transport.mode !== 'legacy') throw new Error('The stdio relay requires a Legacy MCP endpoint.')
  for await (const line of lines()) {
    if (!line.trim()) continue
    const response = await relay(line, transport.exchange)
    if (response && !process.stdout.write(JSON.stringify(response) + '\n')) {
      await once(process.stdout, 'drain')
    }
  }
} catch (error) {
  console.error(error.message)
  process.exitCode = 1
}
