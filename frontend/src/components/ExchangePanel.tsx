import type { ReactNode } from 'react'
import { ENDPOINTS } from '../data/endpoints'
import { serviceName } from '../data/services'
import { isSuccess, readProblem, targetUrl, type Exchange, type ParsedBody, type PreparedRequest } from '../lib/http'
import { useConsole } from '../store'
import { Method, OutcomeLabel, ProblemSummary, RouteBadge } from './bits'

function Headers({ rows }: { rows: [string, string][] }) {
  if (!rows.length) return <p className="muted">None</p>
  return (
    <table className="headers"><tbody>
      {rows.map(([name, value], index) => <tr key={index}><th scope="row">{name}</th><td>{value}</td></tr>)}
    </tbody></table>
  )
}

function RequestDetails({ request }: { request: PreparedRequest }) {
  const { targets } = useConsole()
  return (
    <section className="panel" aria-label="Request">
      <div className="panel-head"><h2>Request</h2><RouteBadge request={request} /></div>
      <p className="url"><Method>{request.method}</Method> <code>{targetUrl(request, targets)}</code></p>
      <p className="hint">Sent through this console’s dev proxy at <code>/proxy/{request.via}</code>.</p>
      <h3>Headers set by the console</h3>
      <Headers rows={Object.entries(request.headers)} />
      <h3>Body</h3>
      {request.body === null ? <p className="muted">No body</p> : <pre tabIndex={0}>{request.body}</pre>}
    </section>
  )
}

const BODY_KIND: Record<ParsedBody['kind'], string> = { json: 'JSON', number: 'bare JSON number', text: 'plain text', empty: 'empty' }

function failureText(exchange: Exchange, target: string): ReactNode {
  const { request, outcome } = exchange
  const service = serviceName(request.via)
  switch (outcome.kind) {
    case 'unreachable':
      if (outcome.code === 'CROSS_ORIGIN') return 'The dev proxy refused this request because the page address does not match the address it was sent to.'
      return outcome.delivered === false
        ? <><strong>{service} is unreachable</strong> at <code>{target}</code>. The dev proxy could not connect ({outcome.code}), so the request was not delivered. This is not a backend response. Start the service or check its URL, then try again.</>
        : <><strong>The connection to {service.toLowerCase()} was lost</strong> ({outcome.code}) before a full response arrived. This is not a backend response. The request may have been processed.</>
    case 'console-offline':
      return <><strong>The console’s dev proxy did not answer.</strong> Check that <code>npm run dev</code> or <code>npm run preview</code> is still running. {outcome.message}</>
    case 'timeout':
      return <><strong>No response within {Math.round(outcome.afterMs / 1000)} seconds.</strong> The console stopped waiting. The request may still have been processed.</>
    case 'cancelled':
      return <><strong>Cancelled in the console.</strong> If the backend had already received the request, it may still have been processed.</>
    case 'response':
      return null
  }
}

function statusHint({ request, outcome }: Exchange): string | null {
  if (outcome.kind !== 'response') return null
  if (outcome.status === 429) return 'The gateway rate limit was exceeded. Wait a second and try again.'
  if (outcome.status >= 500 && request.endpointId) {
    const processed = request.method === 'GET' ? '' : ' The request may still have been processed.'
    return (request.route === 'gateway'
      ? 'There is no explanation in the reply. The gateway may not be able to reach the service or Redis. Check their health, or try the direct route.'
      : 'There is no explanation in the reply. The reason should be in the service’s log.') + processed
  }
  return null
}

function ResponseDetails({ exchange }: { exchange: Exchange }) {
  const { targets } = useConsole()
  const { request, outcome } = exchange
  const endpoint = ENDPOINTS.find((item) => item.id === request.endpointId)
  const problem = readProblem(exchange)
  const hint = problem ? null : statusHint(exchange)
  return (
    <section className="panel" aria-label="Response">
      <div className="panel-head">
        <h2>Response</h2>
        <RouteBadge request={request} />
        <span className="elapsed">{exchange.elapsedMs} ms</span>
      </div>
      <div role="status">
        <p className="status-line"><OutcomeLabel exchange={exchange} /></p>
        {outcome.kind !== 'response' && <p className="notice notice-error">{failureText(exchange, targets?.[request.via] ?? 'its configured URL')}</p>}
        {problem && <div className="notice notice-error"><ProblemSummary problem={problem} /></div>}
        {hint && <p className="notice notice-warning">{hint}</p>}
        {isSuccess(exchange) && endpoint?.successNote && <p className="notice notice-warning">{endpoint.successNote}</p>}
      </div>
      {outcome.kind === 'response' && (
        <>
          <h3>Body <span className="muted">({BODY_KIND[outcome.body.kind]})</span></h3>
          {outcome.body.kind === 'empty' ? <p className="muted">Empty</p> : <pre tabIndex={0}>{outcome.body.text}</pre>}
          <h3>Headers</h3>
          <Headers rows={outcome.headers} />
        </>
      )}
    </section>
  )
}

interface Props {
  pending?: PreparedRequest
  exchange?: Exchange
  onCancel?: () => void
}

export function ExchangePanel({ pending, exchange, onCancel }: Props) {
  if (pending) {
    return (
      <>
        <section className="panel" aria-label="Response">
          <div className="panel-head"><h2>Response</h2><RouteBadge request={pending} /></div>
          <p role="status">Waiting for a response…</p>
          {onCancel && <button type="button" onClick={onCancel}>Stop waiting</button>}
        </section>
        <RequestDetails request={pending} />
      </>
    )
  }
  if (!exchange) {
    return <section className="panel empty" aria-label="Response"><h2>Response</h2><p className="muted">Send the request to see its status, headers and body here.</p></section>
  }
  return <><ResponseDetails exchange={exchange} /><RequestDetails request={exchange.request} /></>
}
