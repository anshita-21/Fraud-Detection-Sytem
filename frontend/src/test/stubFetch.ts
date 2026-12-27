import { vi } from 'vitest'

export interface StubCall {
  method: string
  url: string
  body: string | null
  headers: Record<string, string>
}
export type StubReply = { status?: number; body?: string; type?: string; unreachable?: string }

export const TARGETS = {
  gateway: 'http://gw.test', account: 'http://acc.test', transaction: 'http://txn.test',
  payment: 'http://pay.test', fraud: 'http://fraud.test', notification: 'http://note.test',
}

/**
 * STUB: replaces the browser's fetch. Nothing here talks to a real backend, so these tests
 * prove how the console behaves for given replies, not that the backend gives those replies.
 */
export function stubFetch(reply: (call: StubCall) => StubReply): StubCall[] {
  const calls: StubCall[] = []
  vi.stubGlobal('fetch', async (url: string, init: RequestInit = {}) => {
    if (url === '/proxy/_targets') return new Response(JSON.stringify(TARGETS))
    const call = { method: init.method ?? 'GET', url, body: (init.body as string | undefined) ?? null, headers: { ...(init.headers as Record<string, string> | undefined) } }
    calls.push(call)
    const { status = 200, body = '', type = 'application/json', unreachable } = reply(call)
    if (unreachable) {
      return new Response(JSON.stringify({ target: 'http://gw.test', code: unreachable }), { status: 502, headers: { 'x-dev-proxy-error': unreachable } })
    }
    return new Response(body, { status, headers: { 'content-type': type, 'x-dev-proxy-target': 'stub' } })
  })
  return calls
}
