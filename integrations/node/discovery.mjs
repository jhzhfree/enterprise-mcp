import { McpError } from './transport.mjs'

const fields = [
  ['tools', 'listTools', 'name'],
  ['resources', 'listResources', 'uri'],
  ['resourceTemplates', 'listResourceTemplates', 'uriTemplate'],
  ['prompts', 'listPrompts', 'name'],
]
const maxPages = 100

function capabilityKey(value) {
  return typeof value === 'string' && value.length > 0 && value.length <= 256 && !/[^!-~]/.test(value)
}

export function expectedDiscovery(document) {
  const visible = document?.visible
  if (document?.schemaVersion !== 1 || !visible || typeof visible !== 'object' ||
      Object.keys(visible).length !== fields.length) {
    throw new TypeError('Use a version 1 discovery expectation with four capability lists.')
  }
  for (const [field] of fields) {
    const list = visible[field]
    if (!Array.isArray(list) || !list.every(capabilityKey) || new Set(list).size !== list.length) {
      throw new TypeError('Expected a list of distinct capability keys for ' + field + '.')
    }
  }
  return visible
}

export async function* discoveryPages(list, field) {
  const seen = new Set()
  let cursor
  for (let number = 1; number <= maxPages; number++) {
    const page = await list({ cursor })
    if (!Array.isArray(page?.[field]) || (page.nextCursor != null && typeof page.nextCursor !== 'string')) {
      const label = field === 'tools' ? 'tool' : field
      throw new McpError('The server returned an invalid ' + label + ' page.', 'RESPONSE')
    }
    yield page
    cursor = page.nextCursor
    if (!cursor) return
    if (seen.has(cursor)) throw new McpError('The server repeated a discovery cursor.', 'RESPONSE')
    seen.add(cursor)
  }
  throw new McpError('The server did not finish discovery within 100 pages.', 'RESPONSE')
}

export async function compareDiscovery(client, expected) {
  const differences = {}
  let checkedPages = 0
  for (const [field, method, identifier] of fields) {
    const actual = new Set()
    for await (const page of discoveryPages(options => client[method](options), field)) {
      checkedPages++
      for (const item of page[field]) {
        const key = item?.[identifier]
        if (!capabilityKey(key) || actual.has(key)) {
          throw new McpError('The server returned invalid or duplicate capability keys for ' + field + '.', 'RESPONSE')
        }
        actual.add(key)
      }
    }
    const wanted = new Set(expected[field])
    differences[field] = {
      missing: expected[field].filter(key => !actual.has(key)).sort(),
      unexpected: [...actual].filter(key => !wanted.has(key)).sort(),
    }
  }
  const matches = Object.values(differences).every(entry => !entry.missing.length && !entry.unexpected.length)
  return { matches, differences, checkedPages }
}
