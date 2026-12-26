// @vitest-environment node
import { createServer as createHttpServer, type IncomingHttpHeaders, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { createServer, type ViteDevServer } from 'vite'
import { afterAll, beforeAll, expect, it } from 'vitest'
import { devProxy, resolveTargets } from './proxy'

// STUB backend: a local HTTP server that records what the proxy forwards. Not a banking service.
let stub: Server
let vite: ViteDevServer
let base: string
let seen: { url?: string; headers: IncomingHttpHeaders } | null = null

const listen = (server: Server) => new Promise<number>((resolve) => server.listen(0, '127.0.0.1', () => resolve((server.address() as AddressInfo).port)))

beforeAll(async () => {
  stub = createHttpServer((req, res) => {
    seen = { url: req.url, headers: req.headers }
    if (req.url === '/reset') return void req.socket.destroy()
    res.writeHead(502, { 'x-dev-proxy-error': 'forged' }).end('from backend')
  })
  const port = await listen(stub)
  const closed = createHttpServer()
  const closedPort = await listen(closed)
  await new Promise((resolve) => closed.close(resolve))
  vite = await createServer({
    configFile: false, logLevel: 'silent', optimizeDeps: { noDiscovery: true },
    plugins: [devProxy(resolveTargets({ ACCOUNT_URL: `http://127.0.0.1:${port}`, GATEWAY_URL: `http://127.0.0.1:${closedPort}` }))],
    server: { host: '127.0.0.1', port: 0, ws: false, watch: null },
  })
  await vite.listen()
  base = `http://127.0.0.1:${(vite.httpServer!.address() as AddressInfo).port}`
})
afterAll(async () => {
  await vite?.close()
  stub?.close()
})

it('marks a refused connection and a dropped one', async () => {
  const refused = await fetch(`${base}/proxy/gateway/x`)
  expect([refused.status, refused.headers.get('x-dev-proxy-error')]).toEqual([502, 'ECONNREFUSED'])
  const dropped = await fetch(`${base}/proxy/account/reset`)
  expect([dropped.status, dropped.headers.get('x-dev-proxy-error')]).toEqual([502, 'ECONNRESET'])
})

it('passes a backend 502 through as a backend response, without page origin or cookies', async () => {
  const response = await fetch(`${base}/proxy/account/api/v1/a%2Fb?x=1`, { method: 'PUT', headers: { origin: base, cookie: 'a=b' } })
  expect(response.status).toBe(502)
  expect(response.headers.get('x-dev-proxy-error')).toBeNull()
  expect(response.headers.get('x-dev-proxy-target')).toContain('127.0.0.1')
  expect(await response.text()).toBe('from backend')
  expect(seen?.url).toBe('/api/v1/a%2Fb?x=1')
  expect(seen?.headers).not.toHaveProperty('origin')
  expect(seen?.headers).not.toHaveProperty('cookie')
})

it('refuses requests from other websites', async () => {
  seen = null
  const response = await fetch(`${base}/proxy/account/x`, { method: 'PUT', headers: { origin: 'http://elsewhere.test' } })
  expect(response.status).toBe(403)
  expect(seen).toBeNull()
})

it('rejects targets with credentials', () => {
  expect(() => resolveTargets({ ACCOUNT_URL: 'http://u:p@localhost' })).toThrow('credentials')
})
