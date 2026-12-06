export type McpProtocol = 'legacy' | 'modern'
type AuthorizationHeaders = NonNullable<ConstructorParameters<typeof Headers>[0]>
export type Authorize = (request: { endpoint: string; method: 'POST'; signal: AbortSignal }) =>
  AuthorizationHeaders | Promise<AuthorizationHeaders>
export type ClientOptions = {
  endpoint: string | URL
  protocol?: McpProtocol
  timeoutMs?: number
  clientInfo?: { name: string; version: string }
} & ({ token: string; authorize?: never } | { authorize: Authorize; token?: never })

export type RequestOptions = { signal?: AbortSignal }
export type PageOptions = RequestOptions & { cursor?: string }
export interface ConnectionProfile {
  schemaVersion: 1
  tenant: string
  service: string
  transport: 'streamable-http'
  origin: string | null
  endpoints: { protocol: McpProtocol; protocolVersion: string; path: string; oauthMetadataPath: string | null }[]
  authentication: { apiKeyEnabled: boolean; oauthIssuers: { issuer: string; requireDpop: boolean }[]; oauthScope: string }
}

export function resolveConnectionProfile(profile: unknown, options?: { protocol?: McpProtocol; origin?: string }):
  { endpoint: string; protocol: McpProtocol }

export type Json = null | boolean | number | string | Json[] | { [key: string]: Json }
export type JsonObject = { [key: string]: Json }
export interface Tool {
  name: string
  title?: string
  description?: string
  inputSchema: JsonObject
  outputSchema?: JsonObject
}

export class McpError extends Error {
  readonly code: 'AUTH' | 'HTTP' | 'RPC' | 'REQUEST' | 'RESPONSE' | 'ABORTED' | 'TIMEOUT' | 'TRANSPORT' | 'VERSION'
  readonly status?: number
  readonly problemCode?: string
  readonly rpcCode?: number
  readonly requestId?: string
}

export class EnterpriseMcpClient {
  constructor(options: ClientOptions)
  get protocol(): McpProtocol
  connect(): Promise<JsonObject>
  listTools(options?: PageOptions): Promise<{ tools: Tool[]; nextCursor?: string | null }>
  callTool(name: string, args?: JsonObject, options?: RequestOptions): Promise<{
    content: JsonObject[]
    structuredContent?: JsonObject
    isError?: boolean
  }>
  listResources(options?: PageOptions): Promise<{ resources: JsonObject[]; nextCursor?: string | null }>
  listResourceTemplates(options?: PageOptions): Promise<{ resourceTemplates: JsonObject[]; nextCursor?: string | null }>
  readResource(uri: string, options?: RequestOptions): Promise<{ contents: JsonObject[] }>
  listPrompts(options?: PageOptions): Promise<{ prompts: JsonObject[]; nextCursor?: string | null }>
  getPrompt(name: string, args?: Record<string, string>, options?: RequestOptions): Promise<{ messages: JsonObject[] }>
}
