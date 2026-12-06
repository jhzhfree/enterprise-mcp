export class ApiError extends Error {
  constructor(readonly status: number, message: string, readonly requestId?: string) {
    super(message)
  }
}

export type Api = <T>(path: string, method?: string, body?: unknown) => Promise<T>

export function apiWith(key: string): Api {
  return async <T>(path: string, method = 'GET', body?: unknown): Promise<T> => {
    const response = await fetch('/api/admin/v1' + path, {
      method,
      headers: {
        Authorization: 'Bearer ' + key,
        ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
      },
      body: body === undefined || body instanceof Blob ? body : JSON.stringify(body),
      cache: 'no-store',
      signal: AbortSignal.timeout(15000),
    })
    if (response.status === 204) return undefined as T
    const payload = await response.json().catch(() => ({}))
    if (!response.ok) {
      throw new ApiError(response.status, payload.detail ?? '请求未完成，请稍后重试。', payload.requestId)
    }
    return payload.data as T
  }
}

export function describeError(error: unknown) {
  if (error instanceof ApiError && error.status === 401) return '身份凭证无效或已过期，请重新登录。'
  if (error instanceof ApiError && error.status === 409) return '操作发生版本冲突。' + error.message
  if (error instanceof ApiError) return error.message
  if (error instanceof SyntaxError) return error.message
  return '无法完成请求，请检查连接后重试。'
}

export async function copyText(value: string) {
  await navigator.clipboard.writeText(value)
}

export function downloadJson(filename: string, data: unknown) {
  const url = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2) + '\n'], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  document.body.append(link)
  link.click()
  link.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), 1_000)
}
