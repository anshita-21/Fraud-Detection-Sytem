import { useState, type FormEvent } from 'react'
import { Method, RouteBadge } from '../components/bits'
import { ExchangePanel } from '../components/ExchangePanel'
import { Fields } from '../components/Fields'
import { initialValues, validate, type Endpoint, type FormValues } from '../data/endpoints'
import { serviceName } from '../data/services'
import { buildRequest, routeFor, targetUrl } from '../lib/http'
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
  const destination = routeFor(endpoint, route)
  const prepared = valid ? buildRequest(endpoint, values, route, true) : null
  const preview = prepared
    ? targetUrl(prepared, targets)
    : `${targets?.[destination.via] ?? `(${destination.via})`}${endpoint.path}`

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
          <strong>This is a testing tool, not a payment.</strong> It marks a stored order as paid or failed without any real money moving. There is
          no endpoint to read the payment back. Use it only on test data.
        </div>
      )}
      <div className="columns">
        <form className={`panel ${endpoint.testOnly ? 'panel-test' : ''}`} onSubmit={submit} noValidate>
          <div className="panel-head"><h2>Send a request</h2><RouteBadge request={destination} /></div>
          {endpoint.directOnly && <p className="hint">{endpoint.directOnly} Requests always go straight to the {serviceName(endpoint.service).toLowerCase()}.</p>}
          <Fields endpoint={endpoint} values={values} onChange={change} showAll={attempted} />
          {endpoint.confirm && (
            <label className="check">
              <input type="checkbox" checked={confirmed} onChange={(event) => setConfirmed(event.target.checked)} />
              <span>{endpoint.confirm}</span>
            </label>
          )}
          {endpoint.signedBody && (
            <div>
              <h3>Exact body to sign and send</h3>
              {prepared
                ? <><pre className="exact-body" tabIndex={0} aria-label="Exact body">{prepared.body}</pre><p className="hint">One line, with no line break at the end.</p></>
                : <p className="hint">Shown once the fields are valid.</p>}
            </div>
          )}
          <p className="hint">Will call <code>{preview}</code></p>
          <button type="submit" className="primary" disabled={blocked || Boolean(slot?.pending)}>
            {slot?.pending ? 'Sending…' : endpoint.testOnly ? 'Send test webhook' : endpoint.title}
          </button>
          {endpoint.notes?.length ? <ul className="notes">{endpoint.notes.map((note) => <li key={note}>{note}</li>)}</ul> : null}
        </form>
        <div className="stack">
          <ExchangePanel pending={slot?.pending} exchange={slot?.exchange} onCancel={() => cancelSlot(endpoint.id)} />
        </div>
      </div>
    </>
  )
}
