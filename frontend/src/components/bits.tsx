import { serviceName } from '../data/services'
import { describeOutcome, isSuccess, type Exchange, type PreparedRequest, type Problem } from '../lib/http'

export function Method({ children }: { children: string }) {
  return <span className={`method method-${children.toLowerCase()}`}>{children}</span>
}

export function RouteBadge({ request }: { request: Pick<PreparedRequest, 'route' | 'via'> }) {
  return request.route === 'gateway'
    ? <span className="badge badge-gateway">Via gateway</span>
    : <span className="badge">Direct to {serviceName(request.via).toLowerCase()}</span>
}

export function OutcomeLabel({ exchange }: { exchange: Exchange }) {
  const ok = isSuccess(exchange)
  return <span className={`outcome ${ok ? 'is-ok' : 'is-bad'}`}><span aria-hidden="true">{ok ? '✓' : '✕'}</span> {describeOutcome(exchange)}</span>
}

/** The readable part of a ProblemDetail error. */
export function ProblemSummary({ problem }: { problem: Problem }) {
  return (
    <>
      {problem.detail && <strong>{problem.detail}</strong>} {problem.code && <code>{problem.code}</code>}
      {problem.errors.length > 0 && <ul>{problem.errors.map(([field, message]) => <li key={field}><code>{field}</code>: {message}</li>)}</ul>}
    </>
  )
}
