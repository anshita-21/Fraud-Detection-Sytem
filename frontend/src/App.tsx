import { useEffect, useRef, useState } from 'react'
import { ENDPOINTS, type Endpoint } from './data/endpoints'
import { SERVICES } from './data/services'
import { EndpointPage } from './pages/EndpointPage'
import { History } from './pages/History'
import { Issues } from './pages/Issues'
import { Overview } from './pages/Overview'
import { Workflow } from './pages/Workflow'
import { Method } from './components/bits'
import { ConsoleProvider, useConsole } from './store'

function useHashPath(): string {
  const read = () => window.location.hash.replace(/^#\/?/, '') || 'services'
  const [path, setPath] = useState(read)
  useEffect(() => {
    const update = () => setPath(read())
    window.addEventListener('hashchange', update)
    return () => window.removeEventListener('hashchange', update)
  }, [])
  return path
}

function NavLink({ to, current, children }: { to: string; current: string; children: React.ReactNode }) {
  return <li><a href={`#/${to}`} aria-current={current === to ? 'page' : undefined}>{children}</a></li>
}

function RouteToggle() {
  const { route, setRoute } = useConsole()
  return (
    <fieldset className="route-toggle">
      <legend>Send API requests</legend>
      <label><input type="radio" name="route" checked={route === 'gateway'} onChange={() => setRoute('gateway')} /> <span>Through gateway</span></label>
      <label><input type="radio" name="route" checked={route === 'direct'} onChange={() => setRoute('direct')} /> <span>Direct to service</span></label>
    </fieldset>
  )
}

function Shell() {
  const path = useHashPath()
  const { history, targetsError } = useConsole()
  const [menuOpen, setMenuOpen] = useState(false)
  const main = useRef<HTMLElement>(null)
  const firstRender = useRef(true)
  const [page = '', argument] = path.split('/')
  const endpoint = page === 'endpoint' ? ENDPOINTS.find((item) => item.id === argument) : undefined
  const current = page === 'issues' ? 'issues' : path

  useEffect(() => {
    setMenuOpen(false)
    if (firstRender.current) {
      firstRender.current = false
      return
    }
    if (path.startsWith('issues/')) return
    window.scrollTo(0, 0)
    main.current?.querySelector<HTMLElement>('div:not([hidden]) > header h1')?.focus({ preventScroll: true })
  }, [path])

  const links = (items: readonly Endpoint[]) => items.map((item) => (
    <NavLink key={item.id} to={`endpoint/${item.id}`} current={current}><Method>{item.method}</Method> {item.title}</NavLink>
  ))
  const known = Boolean(endpoint) || ['services', 'workflow', 'history', 'issues'].includes(page)

  return (
    <div className="app">
      <aside className="sidebar">
        <div className="brand">
          <span>Banking API console</span>
          <button type="button" className="menu-button" aria-expanded={menuOpen} aria-controls="nav" onClick={() => setMenuOpen(!menuOpen)}>Menu</button>
        </div>
        <nav id="nav" className={menuOpen ? 'is-open' : ''} aria-label="Main">
          <ul>
            <NavLink to="services" current={current}>Services</NavLink>
            <NavLink to="workflow" current={current}>Guided transfer</NavLink>
            <NavLink to="history" current={current}>Request history <span className="count">{history.length}</span></NavLink>
            <NavLink to="issues" current={current}>Known issues</NavLink>
          </ul>
          {SERVICES.map(({ id, name }) => {
            const items = ENDPOINTS.filter((item) => item.service === id && !item.testOnly)
            return items.length ? <div key={id}><h2>{name}</h2><ul>{links(items)}</ul></div> : null
          })}
          <div className="nav-test"><h2>Test only</h2><ul>{links(ENDPOINTS.filter((item) => item.testOnly))}</ul></div>
        </nav>
      </aside>
      <main ref={main}>
        <RouteToggle />
        {targetsError && <p className="notice notice-error" role="alert"><strong>The dev proxy is not available.</strong> Open this console with <code>npm run dev</code> or <code>npm run preview</code>; the built files cannot reach the backend on their own.</p>}
        {/* Stays mounted so a running transfer survives a visit to another page. */}
        <div hidden={page !== 'workflow'}><Workflow /></div>
        <div hidden={page === 'workflow'}>
          {endpoint && <EndpointPage key={endpoint.id} endpoint={endpoint} />}
          {page === 'services' && <Overview />}
          {page === 'history' && <History />}
          {page === 'issues' && <Issues focusId={argument} />}
          {!known && <header className="page-head"><h1 tabIndex={-1}>Page not found</h1><p><a href="#/services">Go to services</a></p></header>}
        </div>
      </main>
    </div>
  )
}

export function App() {
  return <ConsoleProvider><Shell /></ConsoleProvider>
}
