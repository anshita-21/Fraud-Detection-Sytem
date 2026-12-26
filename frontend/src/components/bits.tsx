import { findIssue } from '../data/knownIssues'
import { serviceName } from '../data/services'
import { describeOutcome, isSuccess, type Exchange, type PreparedRequest } from '../lib/http'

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

/** Links to issues that are still listed; renders nothing once their entries are deleted. */
export function IssueLinks({ ids }: { ids: readonly string[] | undefined }) {
  const issues = (ids ?? []).flatMap((id) => findIssue(id) ?? [])
  if (!issues.length) return null
  return (
    <div className="issue-links">
      <span className="small-label">Known issues</span>
      <ul>
        {issues.map((issue) => (
          <li key={issue.id}><a href={`#/issues/${issue.id}`}>{issue.id}: {issue.title}</a></li>
        ))}
      </ul>
    </div>
  )
}
