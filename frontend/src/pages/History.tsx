import { useState } from 'react'
import { Method, OutcomeLabel, RouteBadge } from '../components/bits'
import { ExchangePanel } from '../components/ExchangePanel'
import { useConsole } from '../store'

export function History() {
  const { history, clearHistory } = useConsole()
  const [selectedId, setSelectedId] = useState<number | null>(null)
  const selected = history.find((entry) => entry.id === selectedId) ?? history[0]
  return (
    <>
      <header className="page-head">
        <h1 tabIndex={-1}>Request history</h1>
        <p>The last 200 requests, kept in memory only. Reloading the page clears them.</p>
      </header>
      {!selected ? <p className="muted">No requests yet.</p> : (
        <div className="columns">
          <section className="panel" aria-label="Requests">
            <div className="panel-head"><h2>Requests</h2><button type="button" onClick={clearHistory}>Clear</button></div>
            <ol className="history">
              {history.map(({ id, source, exchange }) => (
                <li key={id}>
                  <button type="button" aria-pressed={id === selected.id} onClick={() => setSelectedId(id)}>
                    <span><Method>{exchange.request.method}</Method> <code>{exchange.request.path}</code></span>
                    <span className="history-meta">
                      <OutcomeLabel exchange={exchange} /> <RouteBadge request={exchange.request} />
                      <span>{new Date(exchange.startedAt).toLocaleTimeString()}</span> <span>{source}</span>
                    </span>
                  </button>
                </li>
              ))}
            </ol>
          </section>
          <div className="stack"><ExchangePanel exchange={selected.exchange} /></div>
        </div>
      )}
    </>
  )
}
