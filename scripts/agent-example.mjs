import { EnterpriseMcpClient } from '../integrations/node/client.mjs'

const asset = process.argv[2] ?? 'SERVER-001'
if (!process.env.EMP_MCP_ENDPOINT || !process.env.EMP_AGENT_KEY) {
  console.error('Set EMP_MCP_ENDPOINT and EMP_AGENT_KEY before running the client.')
  process.exit(2)
}

try {
  const client = new EnterpriseMcpClient({ endpoint: process.env.EMP_MCP_ENDPOINT, token: process.env.EMP_AGENT_KEY })
  let cursor
  let found = false
  do {
    const page = await client.listTools({ cursor })
    cursor = page.nextCursor
    found = page.tools.some(tool => tool.name === 'server_disk_usage')
  } while (cursor && !found)
  if (!found) throw new Error('server_disk_usage is unavailable for this Agent.')
  const call = await client.callTool('server_disk_usage', { asset_id: asset })
  if (call.isError) throw new Error(call.content[0]?.text ?? 'Tool call failed.')
  console.log(JSON.stringify(call.structuredContent, null, 2))
} catch (error) {
  console.error(error.message)
  process.exitCode = 1
}
