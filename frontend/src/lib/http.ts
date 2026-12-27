import { buildFlatBody, validate, type Endpoint, type FormValues } from '../data/endpoints'
import type { Route, ServiceId, Targets } from '../data/services'
import { parseJsonKeepingNumbers, prettyJson, writeCompactJson, writeJson } from './json'

export interface PreparedRequest {
  label: string
  endpointId: string | null
  method: string
  /** How the request is routed: through the gateway, or straight to a service. */
  route: Route
  /** The service whose base URL is called. */
  via: ServiceId
  /** Path and query as the backend sees them. */
  path: string
  headers: Record<string, string>
  body: string | null
}

export type ParsedBody =
  | { kind: 'json'; value: unknown; text: string }
  | { kind: 'number'; text: string }
  | { kind: 'text'; text: string }
  | { kind: 'empty' }

export type Outcome =
  | { kind: 'response'; status: number; statusText: string; headers: [string, string][]; body: ParsedBody }
  /** The proxy could not get a response. `delivered` is false only when no connection was made. */
  | { kind: 'unreachable'; code: string; target: string | null; delivered: false | 'unknown' }
  /** The browser could not reach this console's own server. */
  | { kind: 'console-offline'; message: string }
  | { kind: 'timeout'; afterMs: number }
  | { kind: 'cancelled' }

export interface Exchange {
  request: PreparedRequest
  startedAt: number
  elapsedMs: number
  outcome: Outcome
}

const ACCEPT = { json: 'application/json', text: 'text/plain, application/json;q=0.9' }

/** Where a request goes: the chosen route, except for endpoints the gateway does not serve. */
export const routeFor = (endpoint: Endpoint, chosen: Route): Pick<PreparedRequest, 'route' | 'via'> =>
  chosen === 'gateway' && !endpoint.directOnly ? { route: 'gateway', via: 'gateway' } : { route: 'direct', via: endpoint.service }

export function buildRequest(endpoint: Endpoint, values: FormValues, route: Route, confirmed = false): PreparedRequest {
  const errors = Object.values(validate(endpoint, values))
  if (errors.length) throw new Error(errors.join(' '))
  if (endpoint.confirm && !confirmed) throw new Error('This request needs confirmation.')

  const path = endpoint.path.replace(/\{(\w+)\}/g, (_, name: string) => encodeURIComponent(values[name] ?? ''))
  const query = endpoint.fields
    .filter((field) => field.in === 'query' && (field.required || values[field.name]?.trim()))
    .map((field) => `${encodeURIComponent(field.name)}=${encodeURIComponent(values[field.name] ?? '')}`)
    .join('&')
  const hasBody = endpoint.fields.some((field) => field.in === 'body')
  const headers: Record<string, string> = { Accept: ACCEPT[endpoint.accept] }
  if (hasBody) headers['Content-Type'] = 'application/json'
  for (const field of endpoint.fields) {
    const value = values[field.name]?.trim()
    if (field.in === 'header' && value) headers[field.name] = value
  }
  const write = endpoint.signedBody ? writeCompactJson : writeJson

  return {
    label: endpoint.title,
    endpointId: endpoint.id,
    method: endpoint.method,
    ...routeFor(endpoint, route),
    path: query ? `${path}?${query}` : path,
    headers,
    body: hasBody ? write(endpoint.buildBody?.(values) ?? buildFlatBody(endpoint, values)) : null,
  }
}

export function buildHealthRequest(service: ServiceId): PreparedRequest {
  return {
    label: 'Health check', endpointId: null, method: 'GET', route: 'direct', via: service,
    path: '/actuator/health', headers: { Accept: ACCEPT.json }, body: null,
  }
}

export const targetUrl = (request: PreparedRequest, targets: Targets | null): string =>
  targets ? targets[request.via] + request.path : `(${request.via})${request.path}`

export function parseBody(text: string, contentType: string | null): ParsedBody {
  if (!text) return { kind: 'empty' }
  if (contentType && !/json/i.test(contentType)) return { kind: 'text', text }
  try {
    const value = parseJsonKeepingNumbers(text)
    if (typeof JSON.parse(text) === 'number') return { kind: 'number', text: text.trim() }
    return { kind: 'json', value, text: prettyJson(text) }
  } catch {
    return { kind: 'text', text }
  }
}

const NEVER_CONNECTED = new Set(['ECONNREFUSED', 'ENOTFOUND', 'EAI_AGAIN', 'EHOSTUNREACH', 'ENETUNREACH', 'CROSS_ORIGIN'])

export interface SendOptions {
  timeoutMs?: number
  signal?: AbortSignal
}

/** Sends through /proxy and always resolves: failures are outcomes, not exceptions. */
export async function sendRequest(request: PreparedRequest, { timeoutMs = 30_000, signal }: SendOptions = {}): Promise<Exchange> {
  const startedAt = Date.now()
  const start = performance.now()
  const finish = (outcome: Outcome): Exchange => ({ request, startedAt, elapsedMs: Math.round(performance.now() - start), outcome })
  const controller = new AbortController()
  let timedOut = false
  const timer = setTimeout(() => {
    timedOut = true
    controller.abort()
  }, timeoutMs)
  const cancel = () => controller.abort()
  if (signal?.aborted) cancel()
  signal?.addEventListener('abort', cancel)

  try {
    const response = await fetch(`/proxy/${request.via}${request.path}`, {
      method: request.method,
      headers: request.headers,
      body: request.body ?? undefined,
      signal: controller.signal,
      cache: 'no-store',
      credentials: 'omit',
      redirect: 'manual',
    })
    const text = await response.text()
    const code = response.headers.get('x-dev-proxy-error')
    if (code) {
      let target: string | null = null
      try {
        target = (JSON.parse(text) as { target?: string }).target ?? null
      } catch {
        // The code alone is enough to report the failure.
      }
      return finish({ kind: 'unreachable', code, target, delivered: NEVER_CONNECTED.has(code) ? false : 'unknown' })
    }
    if (!response.headers.has('x-dev-proxy-target')) {
      // Without this marker the page is hosted by something that has no proxy, and the reply is not the backend's.
      return finish({ kind: 'console-offline', message: 'The reply did not come through the dev proxy.' })
    }
    return finish({
      kind: 'response',
      status: response.status,
      statusText: response.statusText,
      headers: [...response.headers].filter(([name]) => !name.startsWith('x-dev-proxy-')),
      body: parseBody(text, response.headers.get('content-type')),
    })
  } catch (error) {
    if (timedOut) return finish({ kind: 'timeout', afterMs: timeoutMs })
    if (controller.signal.aborted) return finish({ kind: 'cancelled' })
    return finish({ kind: 'console-offline', message: error instanceof Error ? error.message : String(error) })
  } finally {
    clearTimeout(timer)
    signal?.removeEventListener('abort', cancel)
  }
}

export const isSuccess = (exchange: Exchange): boolean =>
  exchange.outcome.kind === 'response' && exchange.outcome.status >= 200 && exchange.outcome.status < 300

/** The JSON object of a 2xx response, with numbers as text. */
export function successObject(exchange: Exchange): Record<string, unknown> | null {
  if (exchange.outcome.kind !== 'response' || !isSuccess(exchange)) return null
  const { body } = exchange.outcome
  return body.kind === 'json' && body.value !== null && typeof body.value === 'object' && !Array.isArray(body.value)
    ? (body.value as Record<string, unknown>)
    : null
}

/** The parts of an RFC 9457 error that help a reader. The full body stays in the exchange. */
export interface Problem {
  detail: string | null
  code: string | null
  errors: [field: string, message: string][]
  transactionId: string | null
}

/** Reads a ProblemDetail error, or null when the reply is a success or some other kind of error. */
export function readProblem({ outcome }: Exchange): Problem | null {
  if (outcome.kind !== 'response' || outcome.status < 400 || outcome.body.kind !== 'json') return null
  const { value } = outcome.body
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return null
  const body = value as Record<string, unknown>
  const string = (item: unknown) => (typeof item === 'string' && item ? item : null)
  const errors = body.errors !== null && typeof body.errors === 'object' && !Array.isArray(body.errors)
    ? Object.entries(body.errors).map(([field, message]): [string, string] => [field, String(message)])
    : []
  const problem = { detail: string(body.detail), code: string(body.code), errors, transactionId: string(body.transactionId) }
  return problem.detail || problem.code || errors.length ? problem : null
}

/** One-line result, used in lists and workflow messages. */
export function describeOutcome(exchange: Exchange): string {
  const { outcome } = exchange
  switch (outcome.kind) {
    case 'response': return `HTTP ${outcome.status}${outcome.statusText ? ` ${outcome.statusText}` : ''}`
    case 'unreachable': return outcome.delivered === false ? `Service unreachable (${outcome.code})` : `Connection lost (${outcome.code})`
    case 'console-offline': return 'Console proxy not reachable'
    case 'timeout': return `No response in ${Math.round(outcome.afterMs / 1000)} s`
    case 'cancelled': return 'Cancelled'
  }
}

/** Like describeOutcome, but leads with the backend's own explanation when there is one. */
export function explainOutcome(exchange: Exchange): string {
  const problem = readProblem(exchange)
  const outcome = describeOutcome(exchange)
  if (!problem) return outcome
  const detail = problem.detail?.replace(/\.$/, '')
  const source = [outcome, problem.code].filter(Boolean).join(', ')
  const fields = problem.errors.map(([field, message]) => `${field}: ${message}`).join('; ')
  return `${detail ? `${detail} (${source})` : source}${fields ? ` [${fields}]` : ''}`
}
