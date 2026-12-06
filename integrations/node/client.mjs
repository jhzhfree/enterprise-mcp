import { createTransport, McpError } from './transport.mjs'

export { McpError }
export { resolveConnectionProfile } from './profile.mjs'

export class EnterpriseMcpClient {
  #transport
  #nextId = 1
  #ready
  #clientInfo

  constructor(options) {
    this.#transport = createTransport(options)
    this.#clientInfo = options.clientInfo ?? { name: 'enterprise-mcp-client', version: '0.2.0' }
  }

  get protocol() { return this.#transport.mode }

  async connect() {
    if (this.protocol === 'modern') {
      const discovery = await this.#request('server/discover', {})
      if (!Array.isArray(discovery?.supportedVersions) || !discovery.supportedVersions.includes(this.#transport.version)) {
        throw new McpError('The server does not advertise the expected MCP protocol version.', 'VERSION')
      }
      return discovery
    }
    this.#ready ??= this.#initialize().catch(error => {
      this.#ready = undefined
      throw error
    })
    return this.#ready
  }

  async #initialize() {
    const version = this.#transport.version
    const result = await this.#request('initialize', {
      protocolVersion: version, capabilities: {}, clientInfo: this.#clientInfo,
    })
    if (result?.protocolVersion !== version) {
      throw new McpError('The server negotiated an unsupported MCP protocol version.', 'VERSION')
    }
    await this.#transport.exchange({ jsonrpc: '2.0', method: 'notifications/initialized' })
    return result
  }

  async #request(method, params, signal) {
    const id = this.#nextId++
    const { payload, requestId } = await this.#transport.exchange({ jsonrpc: '2.0', id, method, params }, signal)
    if (Object.hasOwn(payload, 'error')) {
      const rpcCode = Number.isInteger(payload.error?.code) ? payload.error.code : undefined
      throw new McpError(`MCP JSON-RPC error${rpcCode === undefined ? '' : ' ' + rpcCode}`, 'RPC', { rpcCode, requestId })
    }
    return payload.result
  }

  async #call(method, params, signal) {
    if (signal?.aborted) throw new McpError('The MCP request was cancelled.', 'ABORTED')
    if (this.protocol === 'legacy') await this.connect()
    return this.#request(method, params, signal)
  }

  listTools({ cursor, signal } = {}) { return this.#call('tools/list', { cursor }, signal) }
  callTool(name, args = {}, { signal } = {}) { return this.#call('tools/call', { name, arguments: args }, signal) }
  listResources({ cursor, signal } = {}) { return this.#call('resources/list', { cursor }, signal) }
  listResourceTemplates({ cursor, signal } = {}) { return this.#call('resources/templates/list', { cursor }, signal) }
  readResource(uri, { signal } = {}) { return this.#call('resources/read', { uri }, signal) }
  listPrompts({ cursor, signal } = {}) { return this.#call('prompts/list', { cursor }, signal) }
  getPrompt(name, args = {}, { signal } = {}) { return this.#call('prompts/get', { name, arguments: args }, signal) }
}
