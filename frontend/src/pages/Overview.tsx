import { OutcomeLabel } from '../components/bits'
import { SERVICES, type ServiceId } from '../data/services'
import { buildHealthRequest, type Exchange } from '../lib/http'
import { useConsole } from '../store'

const slotKey = (id: ServiceId) => `health:${id}`

function healthText(exchange: Exchange): string | null {
  if (exchange.outcome.kind !== 'response' || exchange.outcome.body.kind !== 'json') return null
  const { value } = exchange.outcome.body
  const status = value && typeof value === 'object' && 'status' in value ? value.status : null
  return typeof status === 'string' ? `Reports ${status}` : null
}

export function Overview() {
  const { targets, slots, sendInSlot, setRoute } = useConsole()
  const check = (id: ServiceId) => sendInSlot(slotKey(id), buildHealthRequest(id), 'Health check')
  const busy = SERVICES.some(({ id }) => slots[slotKey(id)]?.pending)
  return (
    <>
      <header className="page-head">
        <h1 tabIndex={-1}>Services</h1>
        <p>Health checks call each service’s <code>/actuator/health</code> directly, never through the gateway.</p>
      </header>
      <button type="button" className="primary" disabled={busy} onClick={() => SERVICES.forEach(({ id }) => void check(id))}>
        {busy ? 'Checking…' : 'Check all'}
      </button>
      <div className="table-scroll" tabIndex={0} role="region" aria-label="Services">
        <table className="data">
          <thead><tr><th scope="col">Service</th><th scope="col">Base URL</th><th scope="col">Through the gateway</th><th scope="col">REST API</th><th scope="col">Health</th></tr></thead>
          <tbody>
            {SERVICES.map((service) => {
              const slot = slots[slotKey(service.id)]
              return (
                <tr key={service.id}>
                  <th scope="row">{service.name}<span className="cell-note">{service.role}</span></th>
                  <td><code>{targets?.[service.id] ?? 'Unknown'}</code></td>
                  <td>{service.gatewayPath ? <>Yes<span className="cell-note"><code>{service.gatewayPath}</code></span>{service.gatewayNote && <span className="cell-note">{service.gatewayNote}</span>}</> : service.id === 'gateway' ? 'Is the gateway' : 'No route'}</td>
                  <td>{service.api}</td>
                  <td className="health">
                    <button type="button" disabled={Boolean(slot?.pending)} onClick={() => void check(service.id)} aria-label={`Check ${service.name} health`}>Check</button>
                    <span role="status">
                      {slot?.pending ? 'Checking…' : slot?.exchange ? <><OutcomeLabel exchange={slot.exchange} /><span className="cell-note">{healthText(slot.exchange)} {slot.exchange.elapsedMs} ms</span></> : <span className="muted">Not checked</span>}
                    </span>
                  </td>
                </tr>
              )
            })}
          </tbody>
        </table>
      </div>
      <section className="prose">
        <h2>Which route to use</h2>
        <p>
          <strong>Gateway</strong> is what a real client would use. It limits each client to 10 requests per second for accounts and transactions
          and 5 for payments, and answers 429 above that. It needs Redis.
        </p>
        <p>
          <strong>Direct</strong> skips the gateway, which helps tell a gateway problem from a service problem.{' '}
          <button type="button" className="link" onClick={() => setRoute('direct')}>Switch to direct</button>
        </p>
        <p>Deduct and credit are internal steps of a transfer. The gateway does not route them, so the console always sends them to the account service.</p>
        <p>A healthy service does not prove that messages are flowing between services. The <a href="#/workflow">guided transfer</a> checks that.</p>
      </section>
    </>
  )
}
