import { createReadStream } from 'node:fs'
import { endpointUrl, maxRequestBytes, versions } from './transport.mjs'

const slug = /^[a-z][a-z0-9-]{2,62}$/

function originUrl(origin) {
  if (typeof origin !== 'string') throw new TypeError('Set the origin for the MCP connection profile.')
  const url = endpointUrl(origin)
  if (url.pathname !== '/') throw new TypeError('Use an origin without a path for the MCP connection profile.')
  return url.origin
}

export function resolveConnectionProfile(profile, { protocol = 'legacy', origin } = {}) {
  if (profile?.schemaVersion !== 1 || profile.transport !== 'streamable-http' ||
      typeof profile.tenant !== 'string' || !slug.test(profile.tenant) ||
      typeof profile.service !== 'string' || !slug.test(profile.service) || !Array.isArray(profile.endpoints)) {
    throw new TypeError('Use a version 1 Enterprise MCP connection profile.')
  }
  if (!Object.hasOwn(versions, protocol)) throw new TypeError('Choose Legacy or Modern in the MCP connection profile.')
  const path = `/mcp/${profile.tenant}/${profile.service}/${protocol}`
  const routes = profile.endpoints.filter(item => item?.protocol === protocol)
  if (routes.length !== 1 || routes[0].protocolVersion !== versions[protocol] || routes[0].path !== path) {
    throw new TypeError('The connection profile does not advertise the selected MCP protocol and service path.')
  }
  const base = originUrl(profile.origin ?? origin)
  if (profile.origin != null && origin !== undefined && base !== originUrl(origin)) {
    throw new TypeError('The supplied origin differs from the connection profile.')
  }
  return { endpoint: base + path, protocol }
}

export async function readLocalJson(path, label) {
  const chunks = []
  let size = 0
  try {
    for await (const chunk of createReadStream(path)) {
      size += chunk.length
      if (size > maxRequestBytes) throw new Error('JSON file exceeds the size limit.')
      chunks.push(chunk)
    }
    const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })
    return JSON.parse(decoder.decode(Buffer.concat(chunks)))
  } catch {
    throw new TypeError('Read a valid JSON ' + label + ' of at most 256 KiB.')
  }
}

export async function localConnection({ profile, protocol, origin } = {}) {
  const { EMP_MCP_ENDPOINT: endpoint, EMP_AGENT_KEY: token } = process.env
  if (profile === undefined) {
    if (origin !== undefined) throw new TypeError('Use --origin with a connection profile.')
    return { endpoint, protocol, token }
  }
  const document = await readLocalJson(profile, 'connection profile')
  const resolved = resolveConnectionProfile(document, { protocol, origin })
  if (endpoint !== undefined && endpointUrl(endpoint).href !== resolved.endpoint) {
    throw new TypeError('EMP_MCP_ENDPOINT differs from the selected connection profile endpoint.')
  }
  return { ...resolved, token }
}
