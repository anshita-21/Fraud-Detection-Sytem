import type { IncomingMessage, ServerResponse } from 'node:http'
import type { Connect, Plugin, ProxyOptions } from 'vite'

/** Services the console can reach, with the env variable and default target for each. */
export const PROXY_SERVICES = {
  gateway: ['GATEWAY_URL', 'http://localhost:8080'],
  account: ['ACCOUNT_URL', 'http://localhost:8081'],
  transaction: ['TRANSACTION_URL', 'http://localhost:8082'],
  payment: ['PAYMENT_URL', 'http://localhost:8083'],
  fraud: ['FRAUD_URL', 'http://localhost:8084'],
  notification: ['NOTIFICATION_URL', 'http://localhost:8085'],
} as const

/** Set on every response the proxy generates itself because it could not reach the target. */
export const PROXY_ERROR_HEADER = 'x-dev-proxy-error'
/** Set on every response that really came from a target. */
export const PROXY_TARGET_HEADER = 'x-dev-proxy-target'

export type Targets = Record<keyof typeof PROXY_SERVICES, string>

export function resolveTargets(env: Record<string, string | undefined>): Targets {
  const entries = Object.entries(PROXY_SERVICES).map(([service, [variable, fallback]]) => {
    const value = env[variable]?.trim() || fallback
    let url: URL
    try {
      url = new URL(value)
    } catch {
      throw new Error(`${variable} is not a valid URL`)
    }
    if (url.protocol !== 'http:' && url.protocol !== 'https:') {
      throw new Error(`${variable} must start with http:// or https://`)
    }
    // Targets are shown in the page, so they must never carry credentials.
    if (url.username || url.password) throw new Error(`${variable} must not contain credentials`)
    return [service, value.replace(/\/+$/, '')]
  })
  return Object.fromEntries(entries) as Targets
}

function sendJson(res: ServerResponse, status: number, body: unknown, headers: Record<string, string> = {}) {
  res.writeHead(status, { 'content-type': 'application/json', 'cache-control': 'no-store', ...headers })
  res.end(JSON.stringify(body))
}

function proxyRules(targets: Targets): Record<string, ProxyOptions> {
  return Object.fromEntries(
    Object.entries(targets).map(([service, target]) => {
      const prefix = `/proxy/${service}`
      const options: ProxyOptions = {
        target,
        changeOrigin: true,
        rewrite: (path) => path.slice(prefix.length),
        configure(proxy) {
          proxy.on('proxyReq', (proxyReq) => {
            // The browser's page origin and localhost cookies mean nothing to the backend.
            for (const header of ['origin', 'referer', 'cookie']) proxyReq.removeHeader(header)
          })
          proxy.on('proxyRes', (proxyRes) => {
            delete proxyRes.headers[PROXY_ERROR_HEADER]
            proxyRes.headers[PROXY_TARGET_HEADER] = target
          })
          proxy.on('error', (error: NodeJS.ErrnoException, _req, res) => {
            // Too late to send a marker: cut the connection so the browser sees a failure, not a short body.
            if (!('writeHead' in res) || res.headersSent) {
              res.destroy()
              return
            }
            const code = error.code ?? 'UNKNOWN'
            sendJson(res, 502, { service, target, code }, { [PROXY_ERROR_HEADER]: code })
          })
        },
      }
      return [`^${prefix}/`, options]
    }),
  )
}

function middleware(targets: Targets): Connect.NextHandleFunction {
  return (req: IncomingMessage, res: ServerResponse, next) => {
    if (!req.url?.startsWith('/proxy/')) return next()
    // The backend has no authentication, so do not let another website use this proxy.
    const origin = req.headers.origin
    if (origin && origin.replace(/^https?:\/\//, '') !== req.headers.host) {
      return sendJson(res, 403, { code: 'CROSS_ORIGIN' }, { [PROXY_ERROR_HEADER]: 'CROSS_ORIGIN' })
    }
    if (req.url === '/proxy/_targets') return sendJson(res, 200, targets)
    next()
  }
}

/** Same proxy for `vite` and `vite preview`. */
export function devProxy(targets: Targets): Plugin {
  const proxy = proxyRules(targets)
  return {
    name: 'banking-dev-proxy',
    config: () => ({ server: { proxy, cors: false }, preview: { proxy, cors: false } }),
    configureServer: (server) => void server.middlewares.use(middleware(targets)),
    configurePreviewServer: (server) => void server.middlewares.use(middleware(targets)),
  }
}
