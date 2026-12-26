import { useEffect } from 'react'
import { KNOWN_ISSUES } from '../data/knownIssues'

export function Issues({ focusId }: { focusId: string | undefined }) {
  useEffect(() => {
    const target = focusId && document.getElementById(`issue-${focusId}`)
    if (target) {
      target.scrollIntoView({ block: 'center' })
      target.focus({ preventScroll: true })
    }
  }, [focusId])
  const areas = [...new Set(KNOWN_ISSUES.map((issue) => issue.area))]
  return (
    <>
      <header className="page-head">
        <h1 tabIndex={-1}>Known issues</h1>
        <p>Backend defects that affect what you see here. They were found by reading the source code, not by running it.</p>
      </header>
      {!KNOWN_ISSUES.length && <p>None listed.</p>}
      {areas.map((area) => (
        <section key={area} className="issues">
          <h2>{area}</h2>
          {KNOWN_ISSUES.filter((issue) => issue.area === area).map((issue) => (
            <article key={issue.id} id={`issue-${issue.id}`} tabIndex={-1} className={issue.id === focusId ? 'issue is-target' : 'issue'}>
              <h3><span className="issue-id">{issue.id}</span> {issue.title}</h3>
              <p>{issue.effect}</p>
              <p className="muted">Cause: {issue.cause}</p>
            </article>
          ))}
        </section>
      ))}
    </>
  )
}
