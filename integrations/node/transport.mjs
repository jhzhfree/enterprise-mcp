const versions = { legacy: '2025-11-25', modern: '2026-07-28' }
const namedMethods = new Map([['tools/call', 'name'], ['resources/read', 'uri'], ['prompts/get', 'name']])
const loopback = new Set(['localhost', '127.0.0.1', '[::1]'])
const maxResponseBytes = 4 * 1024 * 1024
export const maxRequestBytes = 256 * 1024

export class McpError extends Error {
  constructor(message, code, details = {}) {
    super(message)
    this.name = 'McpError'
    this.code = code
    this.status = details.status
    this.rpcCode = details.rpcCode
    this.requestId = details.requestId
  }
}

export function createTransport({ endpoint, protocol, token, authorize, timeoutMs = 8000 } = {}) {
  let url
  try {
    url = new URL(endpoint)
  } catch {
    throw new TypeError('Set a valid Enterprise MCP endpoint.')
  }
  if (url.username || url.password || url.search || url.hash || !(url.protocol === 'https:' ||
      (url.protocol === 'http:' && loopback.has(url.hostname)))) {
    throw new TypeError('Use an HTTPS MCP endpoint without credentials, query parameters or a fragment.')
  }
  const mode = protocol ?? url.pathname.split('/').at(-1)
  if (!Object.hasOwn(versions, mode)) throw new TypeError('Choose a Legacy or Modern MCP endpoint.')
  const validToken = typeof token === 'string' && /^[A-Za-z0-9._~+/=-]+$/.test(token)
  const validProvider = typeof authorize === 'function' && token === undefined
  if (authorize === undefined ? !validToken : !validProvider) {
    throw new TypeError('Supply a Bearer token or a per-request authorization provider.')
  }
  if (!Number.isSafeInteger(timeoutMs) || timeoutMs < 100 || timeoutMs > 60000) {
    throw new TypeError('The MCP timeout must be between 100 and 60000 ms.')
  }

  const version = versions[mode]

  async function exchange(message, signal) {
    const { method, id, params = {} } = message
    const headers = new Headers({
      'Accept': 'application/json, text/event-stream',
      'Content-Type': 'application/json',
      'MCP-Protocol-Version': version,
    })
    if (mode === 'modern') {
      headers.set('Mcp-Method', method)
      const field = namedMethods.get(method)
      if (field) headers.set('Mcp-Name', params[field])
      message = {
        ...message, params: { ...params, _meta: {
          'io.modelcontextprotocol/protocolVersion': version,
          'io.modelcontextprotocol/clientCapabilities': {},
        } },
      }
    }
    const body = JSON.stringify(message)
    if (Buffer.byteLength(body) > maxRequestBytes) {
      throw new McpError('The MCP request exceeds the size limit.', 'REQUEST')
    }
    const deadline = AbortSignal.timeout(timeoutMs)
    const requestSignal = signal ? AbortSignal.any([signal, deadline]) : deadline
    try {
      requestSignal.throwIfAborted()
      const auth = authorize === undefined ? new Headers({ Authorization: 'Bearer ' + token })
        : new Headers(await authorize({ endpoint: url.href, method: 'POST', signal: requestSignal }))
      if (!auth.get('Authorization')) {
        throw new McpError('The authorization provider returned no credential.', 'AUTH')
      }
      headers.set('Authorization', auth.get('Authorization'))
      if (auth.has('DPoP')) headers.set('DPoP', auth.get('DPoP'))
      const response = await fetch(url, {
        method: 'POST', headers, body, signal: requestSignal, redirect: 'error', cache: 'no-store',
      })
      const requestId = response.headers.get('X-Request-Id')
      const trace = /^[a-f0-9-]{36}$/i.test(requestId ?? '') ? requestId : undefined
      if (id === undefined && response.status === 202) return undefined
      if (response.status !== 200) {
        await response.body?.cancel()
        throw new McpError(`MCP HTTP ${response.status}`, 'HTTP', { status: response.status, requestId: trace })
      }
      const payload = await readReply(response, trace)
      if (payload?.jsonrpc !== '2.0' || payload.id !== id ||
          Object.hasOwn(payload, 'result') === Object.hasOwn(payload, 'error')) {
        throw new McpError('Invalid MCP JSON-RPC response.', 'RESPONSE', { requestId: trace })
      }
      return { payload, requestId: trace }
    } catch (error) {
      if (error instanceof McpError) throw error
      if (signal?.aborted) throw new McpError('The MCP request was cancelled.', 'ABORTED')
      if (deadline.aborted) throw new McpError('The MCP request timed out.', 'TIMEOUT')
      throw new McpError('Could not reach the MCP endpoint.', 'TRANSPORT')
    }
  }

  return { mode, version, exchange }
}

async function readReply(response, requestId) {
  const contentType = response.headers.get('Content-Type')?.split(';', 1)[0].trim().toLowerCase()
  if (contentType !== 'application/json' || !response.body) {
    await response.body?.cancel()
    throw new McpError('Expected an MCP JSON response.', 'RESPONSE', { requestId })
  }
  const chunks = []
  let size = 0
  for await (const chunk of response.body) {
    size += chunk.length
    if (size > maxResponseBytes) {
      throw new McpError('The MCP response exceeds the size limit.', 'RESPONSE', { requestId })
    }
    chunks.push(chunk)
  }
  try {
    return JSON.parse(Buffer.concat(chunks).toString('utf8'))
  } catch {
    throw new McpError('Invalid MCP JSON response.', 'RESPONSE', { requestId })
  }
}
