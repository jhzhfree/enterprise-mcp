const endpoint = process.env.EMP_MCP_ENDPOINT
const key = process.env.EMP_AGENT_KEY
const asset = process.argv[2] ?? 'SERVER-001'
if (!endpoint || !key) {
  console.error('Set EMP_MCP_ENDPOINT and EMP_AGENT_KEY before running the client.')
  process.exit(2)
}

const url = new URL(endpoint)
if (url.protocol !== 'https:' && !(url.protocol === 'http:' && ['localhost', '127.0.0.1'].includes(url.hostname))) {
  console.error('Use HTTPS for remote MCP endpoints.')
  process.exit(2)
}

let nextId = 1
let protocolVersion
async function rpc(method, params = {}, notification = false) {
  const message = { jsonrpc: '2.0', method, params }
  if (!notification) message.id = nextId++
  const response = await fetch(url, {
    method: 'POST',
    redirect: 'error',
    headers: {
      'Authorization': 'Bearer ' + key,
      'Accept': 'application/json, text/event-stream',
      'Content-Type': 'application/json',
      ...(protocolVersion ? { 'MCP-Protocol-Version': protocolVersion } : {}),
    },
    body: JSON.stringify(message),
    signal: AbortSignal.timeout(8000),
  })
  if (notification && response.status === 202) return
  if (!response.ok) throw new Error(`${method} HTTP ${response.status}`)
  const content = await response.json()
  if (content.error) throw new Error(`${method} JSON-RPC ${content.error.code}`)
  return content.result
}

try {
  const initialized = await rpc('initialize', {
    protocolVersion: '2025-11-25',
    capabilities: {},
    clientInfo: { name: 'emp-inventory-example', version: '0.1.0' },
  })
  protocolVersion = initialized.protocolVersion
  if (protocolVersion !== '2025-11-25') throw new Error('Unexpected protocol version.')
  await rpc('notifications/initialized', {}, true)
  let cursor
  let found = false
  do {
    const page = await rpc('tools/list', cursor ? { cursor } : {})
    cursor = page.nextCursor
    found = page.tools.some(tool => tool.name === 'server_disk_usage')
  } while (cursor && !found)
  if (!found) throw new Error('server_disk_usage is unavailable for this Agent.')
  const call = await rpc('tools/call', { name: 'server_disk_usage', arguments: { asset_id: asset } })
  if (call.isError) throw new Error(call.content[0]?.text ?? 'Tool call failed.')
  console.log(JSON.stringify(call.structuredContent, null, 2))
} catch (error) {
  console.error(error.message)
  process.exitCode = 1
}
