import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import type { FormValues } from './data/endpoints'
import type { Route, Targets } from './data/services'
import { readProblem, sendRequest, successObject, type Exchange, type PreparedRequest, type SendOptions } from './lib/http'

export interface HistoryEntry {
  id: number
  source: 'Form' | 'Guided transfer' | 'Health check'
  exchange: Exchange
}

export interface Slot {
  values?: FormValues
  pending?: PreparedRequest
  exchange?: Exchange
}

export interface KnownIds {
  account: string[]
  transaction: string[]
  order: string[]
}

interface Console {
  route: Route
  setRoute: (route: Route) => void
  /** null while loading, or when the page is served without the dev proxy. */
  targets: Targets | null
  targetsError: boolean
  history: HistoryEntry[]
  clearHistory: () => void
  knownIds: KnownIds
  /** Sends and records in the session history. */
  send: (request: PreparedRequest, source: HistoryEntry['source'], options?: SendOptions) => Promise<Exchange>
  /** Form contents and last result per endpoint, kept while moving between pages. */
  slots: Record<string, Slot>
  setValues: (key: string, values: FormValues) => void
  sendInSlot: (key: string, request: PreparedRequest, source: HistoryEntry['source']) => Promise<void>
  cancelSlot: (key: string) => void
}

const ConsoleContext = createContext<Console | null>(null)
const HISTORY_LIMIT = 200

export function useConsole(): Console {
  const value = useContext(ConsoleContext)
  if (!value) throw new Error('ConsoleProvider is missing')
  return value
}

function collectIds(history: HistoryEntry[]): KnownIds {
  const found = { account: new Set<string>(), transaction: new Set<string>(), order: new Set<string>() }
  for (const { exchange } of history) {
    // A refused debit leaves a FAILED transfer that can still be looked up.
    const failedId = readProblem(exchange)?.transactionId
    if (failedId) found.transaction.add(failedId)
    const body = successObject(exchange)
    if (!body) continue
    if (typeof body.accountNumber === 'string') found.account.add(body.accountNumber)
    if (typeof body.razorpayOrderId === 'string') found.order.add(body.razorpayOrderId)
    if (typeof body.id === 'string' && 'senderAccountNumber' in body) found.transaction.add(body.id)
  }
  return { account: [...found.account], transaction: [...found.transaction], order: [...found.order] }
}

export function ConsoleProvider({ children }: { children: ReactNode }) {
  const [route, setRoute] = useState<Route>('gateway')
  const [targets, setTargets] = useState<Targets | null>(null)
  const [targetsError, setTargetsError] = useState(false)
  const [history, setHistory] = useState<HistoryEntry[]>([])
  const [slots, setSlots] = useState<Record<string, Slot>>({})
  const nextId = useRef(1)
  const controllers = useRef(new Map<string, AbortController>())

  useEffect(() => {
    let active = true
    fetch('/proxy/_targets')
      .then((response) => (response.ok ? (response.json() as Promise<Targets>) : Promise.reject(new Error('No proxy'))))
      .then((value) => active && setTargets(value))
      .catch(() => active && setTargetsError(true))
    return () => {
      active = false
    }
  }, [])

  const send = useCallback<Console['send']>(async (request, source, options) => {
    const exchange = await sendRequest(request, options)
    const id = nextId.current++
    setHistory((entries) => [{ id, source, exchange }, ...entries].slice(0, HISTORY_LIMIT))
    return exchange
  }, [])

  const patchSlot = useCallback((key: string, patch: Slot) => {
    setSlots((current) => ({ ...current, [key]: { ...current[key], ...patch } }))
  }, [])

  const sendInSlot = useCallback<Console['sendInSlot']>(async (key, request, source) => {
    if (controllers.current.has(key)) return
    const controller = new AbortController()
    controllers.current.set(key, controller)
    patchSlot(key, { pending: request, exchange: undefined })
    const exchange = await send(request, source, { signal: controller.signal })
    controllers.current.delete(key)
    patchSlot(key, { pending: undefined, exchange })
  }, [patchSlot, send])

  const knownIds = useMemo(() => collectIds(history), [history])

  const value: Console = {
    route, setRoute, targets, targetsError, history, knownIds, send, slots, sendInSlot,
    clearHistory: () => setHistory([]),
    setValues: (key, values) => patchSlot(key, { values }),
    cancelSlot: (key) => controllers.current.get(key)?.abort(),
  }
  return <ConsoleContext value={value}>{children}</ConsoleContext>
}
