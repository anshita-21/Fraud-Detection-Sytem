import { useState, type FormEvent } from 'react'
import { IssueLinks, Method, RouteBadge } from '../components/bits'
import { ExchangePanel } from '../components/ExchangePanel'
import { Fields } from '../components/Fields'
import { initialValues, validate, type Endpoint, type FormValues } from '../data/endpoints'
import { serviceName } from '../data/services'
import { buildRequest, targetUrl } from '../lib/http'
import { useConsole } from '../store'

export function EndpointPage({ endpoint }: { endpoint: Endpoint }) {
  const { route, targets, slots, setValues, sendInSlot, cancelSlot } = useConsole()
  const slot = slots[endpoint.id]
  const values = slot?.values ?? initialValues(endpoint)
  const [confirmed, setConfirmed] = useState(false)
  const [attempted, setAttempted] = useState(false)
  const errors = validate(endpoint, values)
  const valid = Object.keys(errors).length === 0
  const blocked = Boolean(endpoint.confirm) && !confirmed
  const via = route === 'gateway' ? 'gateway' : endpoint.service
  const preview = valid
    ? targetUrl(buildRequest(endpoint, values, route, true), targets)
    : `${targets?.[via] ?? `(${via})`}${endpoint.path}`

  // Confirmation covers one request with these exact values.
  const change = (next: FormValues) => {
    setConfirmed(false)
    setValues(endpoint.id, next)
  }
  const submit = (event: FormEvent) => {
    event.preventDefault()
    setAttempted(true)
    if (!valid || blocked || slot?.pending) return
    void sendInSlot(endpoint.id, buildRequest(endpoint, values, route, confirmed), 'Form')
    setConfirmed(false)
    setAttempted(false)
  }

  return (
    <>
      <header className="page-head">
        <p className="eyebrow">{serviceName(endpoint.service)}</p>
        <h1 tabIndex={-1}>{endpoint.title} {endpoint.testOnly && <span className="badge badge-test">TEST ONLY</span>}</h1>
        <p className="url"><Method>{endpoint.method}</Method> <code>{endpoint.path}</code></p>
        <p>{endpoint.summary} Returns {endpoint.returns}.</p>
      </header>
      {endpoint.testOnly && (
        <div className="notice notice-error">
          <strong>This is a testing tool, not a payment.</strong> It marks a stored order as paid or failed without any real money moving. The backend
          replies 200 whether or not it updated anything, and there is no endpoint to check the result. Use it only on test data.
        </div>
      )}
      <div className="columns">
        <form className={`panel ${endpoint.testOnly ? 'panel-test' : ''}`} onSubmit={submit} noValidate>
          <div className="panel-head"><h2>Send a request</h2><RouteBadge request={{ route, via }} /></div>
          <Fields endpoint={endpoint} values={values} onChange={change} showAll={attempted} />
          {endpoint.confirm && (
            <label className="check">
              <input type="checkbox" checked={confirmed} onChange={(event) => setConfirmed(event.target.checked)} />
              <span>{endpoint.confirm}</span>
            </label>
          )}
          <p className="hint">Will call <code>{preview}</code></p>
          <button type="submit" className="primary" disabled={blocked || Boolean(slot?.pending)}>
            {slot?.pending ? 'Sending…' : endpoint.testOnly ? 'Send test webhook' : endpoint.title}
          </button>
          {endpoint.notes?.length ? <ul className="notes">{endpoint.notes.map((note) => <li key={note}>{note}</li>)}</ul> : null}
          <IssueLinks ids={endpoint.issues} />
        </form>
        <div className="stack">
          <ExchangePanel pending={slot?.pending} exchange={slot?.exchange} onCancel={() => cancelSlot(endpoint.id)} />
        </div>
      </div>
    </>
  )
}
