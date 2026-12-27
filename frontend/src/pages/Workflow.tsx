import { useEffect, useRef, useState, type FormEvent, type ReactNode } from 'react'
import { OutcomeLabel, ProblemSummary, RouteBadge } from '../components/bits'
import { Fields } from '../components/Fields'
import { fieldError, getEndpoint, validate, type FormValues } from '../data/endpoints'
import { compareDecimals } from '../lib/decimal'
import { buildRequest, readProblem, type Exchange } from '../lib/http'
import {
  readAccount, reportResult, runTransfer, submitOtp, waitForStatus,
  type AccountSnapshot, type Stage, type TransactionSnapshot, type WorkflowDeps, type WorkflowResult,
} from '../lib/workflow'
import { useConsole } from '../store'

type Role = 'sender' | 'receiver'

const createEndpoint = getEndpoint('create-account')
const lookupEndpoint = getEndpoint('get-account')
const transferEndpoint = getEndpoint('transfer')
const otpEndpoint = getEndpoint('verify-otp')
const amountField = transferEndpoint.fields.find((field) => field.name === 'amount')!
const otpField = otpEndpoint.fields.find((field) => field.name === 'otp')!

const freshAccount = (role: Role): FormValues => ({
  accountHolderName: role === 'sender' ? 'Test Sender' : 'Test Receiver',
  email: `${role}-${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}@example.test`,
  phone: '0000000000',
  accountType: 'SAVINGS',
  initialDeposit: '1000.00',
})

function AccountStep({ role, account, onReady, disabled }: { role: Role; account: AccountSnapshot | null; onReady: (account: AccountSnapshot | null) => void; disabled: boolean }) {
  const { route, send } = useConsole()
  const [mode, setMode] = useState<'create' | 'existing'>('create')
  const [draft, setDraft] = useState(() => freshAccount(role))
  const [lookup, setLookup] = useState<FormValues>({ accountNumber: '' })
  const [attempted, setAttempted] = useState(false)
  const [busy, setBusy] = useState(false)
  const [failure, setFailure] = useState<Exchange | null>(null)
  const endpoint = mode === 'create' ? createEndpoint : lookupEndpoint
  const values = mode === 'create' ? draft : lookup
  const title = role === 'sender' ? 'Sender' : 'Receiver'
  const problem = failure && readProblem(failure)

  if (account) {
    return (
      <div className="account-done">
        <h3>{title}</h3>
        <dl>
          <dt>Account</dt><dd><code>{account.accountNumber}</code></dd>
          <dt>Holder</dt><dd>{account.holder}</dd>
          <dt>Status</dt><dd>{account.status}</dd>
          <dt>Balance</dt><dd><code>{account.balance}</code></dd>
        </dl>
        <button type="button" disabled={disabled} onClick={() => { setDraft(freshAccount(role)); onReady(null) }}>Use a different account</button>
      </div>
    )
  }
  const submit = async (event: FormEvent) => {
    event.preventDefault()
    setAttempted(true)
    if (busy || Object.keys(validate(endpoint, values)).length) return
    setBusy(true)
    const exchange = await send(buildRequest(endpoint, values, route), 'Guided transfer')
    const result = readAccount(exchange)
    setBusy(false)
    setFailure(result ? null : exchange)
    if (result) {
      setAttempted(false)
      onReady(result)
    }
  }
  return (
    <form onSubmit={(event) => void submit(event)} noValidate>
      <fieldset>
        <legend>{title}</legend>
        <div className="inline-choice">
          <label><input type="radio" checked={mode === 'create'} disabled={busy} onChange={() => setMode('create')} /> Create new</label>
          <label><input type="radio" checked={mode === 'existing'} disabled={busy} onChange={() => setMode('existing')} /> Use existing</label>
        </div>
        <Fields endpoint={endpoint} values={values} onChange={mode === 'create' ? setDraft : setLookup} showAll={attempted} disabled={busy} />
        <button type="submit" disabled={busy}>{busy ? 'Working…' : mode === 'create' ? `Create ${role}` : `Load ${role}`}</button>
        {failure && (
          <div className="notice notice-error" role="alert">
            <OutcomeLabel exchange={failure} />. {mode === 'create'
              ? 'The account was not confirmed as created.'
              : 'The account could not be read.'}{' '}
            {problem && <><ProblemSummary problem={problem} />{' '}</>}
            <a href="#/history">See the full response in history</a>
          </div>
        )}
      </fieldset>
    </form>
  )
}

function Step({ number, title, active, children }: { number: number; title: string; active: boolean; children: ReactNode }) {
  return (
    <section className={`panel step ${active ? '' : 'is-inactive'}`} aria-label={`Step ${number}: ${title}`}>
      <h2><span className="step-number">{number}</span> {title}</h2>
      {children}
    </section>
  )
}

function SentTransfers({ history }: { history: TransactionSnapshot[] | null }) {
  if (!history) return <p className="muted">The sender’s transfers could not be read.</p>
  if (!history.length) return <p className="muted">The sender has no recorded transfers.</p>
  return (
    <div className="table-scroll" tabIndex={0} role="region" aria-label="Transfers sent">
      <table className="data">
        <caption>Transfers sent by the sender, newest first</caption>
        <thead><tr><th scope="col">Transaction ID</th><th scope="col">To</th><th scope="col">Amount</th><th scope="col">Status</th></tr></thead>
        <tbody>{history.map((item) => (
          <tr key={item.id}><td><code>{item.id}</code></td><td><code>{item.receiver}</code></td><td><code>{item.amount}</code></td><td>{item.status}</td></tr>
        ))}</tbody>
      </table>
    </div>
  )
}

export function Workflow() {
  const { route, send } = useConsole()
  const [sender, setSender] = useState<AccountSnapshot | null>(null)
  const [receiver, setReceiver] = useState<AccountSnapshot | null>(null)
  const [amount, setAmount] = useState('100.00')
  const [description, setDescription] = useState('')
  const [otp, setOtp] = useState('')
  const [progress, setProgress] = useState<{ stage: Stage; transaction: TransactionSnapshot | null } | null>(null)
  const [result, setResult] = useState<WorkflowResult | null>(null)
  const controller = useRef<AbortController | null>(null)

  useEffect(() => () => controller.current?.abort(), [])

  const busy = progress !== null
  const run = async (action: (deps: WorkflowDeps) => Promise<WorkflowResult>) => {
    if (controller.current) return
    const current = new AbortController()
    controller.current = current
    setProgress({ stage: 'reading balances', transaction: null })
    const next = await action({
      send: (request, options) => send(request, 'Guided transfer', options),
      route,
      signal: current.signal,
      onStage: (stage, transaction) => setProgress({ stage, transaction }),
    })
    controller.current = null
    setProgress(null)
    setResult(next)
    setOtp('')
    if ('after' in next) {
      if (next.after.sender) setSender(next.after.sender)
      if (next.after.receiver) setReceiver(next.after.receiver)
    }
  }

  const same = sender && receiver && sender.accountNumber === receiver.accountNumber
  const amountError = fieldError(amountField, amount)
  const amountTooHigh = !amountError && sender && compareDecimals(amount, sender.balance) === 1
  const otpError = otp ? fieldError(otpField, otp) : null
  const context = result && 'context' in result ? result.context : null
  const report = result && (result.kind === 'final' || result.kind === 'timeout' || result.kind === 'rejected') ? reportResult(result) : null
  const newTransfer = () => setResult(null)
  const startOver = () => {
    setResult(null)
    setSender(null)
    setReceiver(null)
  }

  return (
    <>
      <header className="page-head">
        <h1 tabIndex={-1}>Guided transfer</h1>
        <p>Creates two accounts, sends money between them, then reports what the backend actually did. Every request also appears in the history.</p>
        <RouteBadge request={{ route, via: 'transaction' }} />
      </header>

      <Step number={1} title="Choose two accounts" active>
        <div className="pair">
          <AccountStep role="sender" account={sender} onReady={setSender} disabled={busy || result !== null} />
          <AccountStep role="receiver" account={receiver} onReady={setReceiver} disabled={busy || result !== null} />
        </div>
        {same && <p className="notice notice-error" role="alert">Sender and receiver must be different accounts.</p>}
      </Step>

      <Step number={2} title="Send the transfer" active={Boolean(sender && receiver)}>
        {!sender || !receiver ? <p className="muted">Needs both accounts.</p> : (
          <form
            noValidate
            onSubmit={(event) => {
              event.preventDefault()
              if (same || amountError || busy || result) return
              void run((deps) => runTransfer(deps, { sender: sender.accountNumber, receiver: receiver.accountNumber, amount, description }))
            }}
          >
            <div className="pair">
              <div className="field">
                <label htmlFor="flow-amount">Amount</label>
                <input id="flow-amount" inputMode="decimal" autoComplete="off" value={amount} disabled={busy || result !== null} aria-invalid={amountError ? true : undefined} aria-describedby="flow-amount-help" onChange={(event) => setAmount(event.target.value)} />
                <p id="flow-amount-help" className={amountError ? 'field-error' : 'hint'}>
                  {amountError ? `Error: ${amountError}` : amountTooHigh
                    ? 'Note: this is more than the sender’s balance, so the transfer should be refused.'
                    : 'Small amounts should pass the fraud check. An amount above 90% of the balance should ask for an OTP.'}
                </p>
              </div>
              <div className="field">
                <label htmlFor="flow-description">Description <span className="muted">(optional)</span></label>
                <input id="flow-description" autoComplete="off" value={description} disabled={busy || result !== null} onChange={(event) => setDescription(event.target.value)} />
              </div>
            </div>
            <button type="submit" className="primary" disabled={Boolean(same || amountError || busy || result)}>Send transfer</button>
          </form>
        )}
      </Step>

      <Step number={3} title="Follow the status" active={busy || result !== null}>
        <div role="status">
          {progress && (
            <p>
              {progress.stage[0]!.toUpperCase() + progress.stage.slice(1)}…
              {progress.transaction && <> Last status: <strong>{progress.transaction.status}</strong>.</>}
              {progress.stage === 'waiting for status' && ' Checking every 2 seconds, for up to 30.'}
              {progress.transaction?.status === 'PENDING' && ' The debit is not confirmed yet; the backend is retrying it.'}
            </p>
          )}
          {!busy && !result && <p className="muted">Starts after the transfer is sent.</p>}
          {result?.kind === 'not-sent' && <p className="notice notice-error"><strong>Transfer not sent.</strong> {result.reason}</p>}
          {result?.kind === 'cancelled' && <p className="notice notice-warning"><strong>Stopped waiting.</strong> A transfer that was already sent is still being processed by the backend. Check the history for its last status.</p>}
          {result?.kind === 'otp-required' && !busy && <p className="notice notice-warning"><strong>PENDING_VERIFICATION.</strong> The fraud check asked for an OTP. The sender has been debited and the transfer is on hold.</p>}
        </div>
        {busy && <button type="button" onClick={() => controller.current?.abort()}>Stop waiting</button>}
        {context && <p>Transaction <code>{context.transaction.id}</code></p>}
      </Step>

      {result?.kind === 'otp-required' && (
        <Step number={4} title="Enter the OTP" active>
          <p className="notice notice-error"><strong>You have one attempt.</strong> A wrong OTP marks the transfer FLAGGED, starts a refund and blocks the sender’s account. No endpoint can unblock it.</p>
          <p>Read the OTP from the notification service’s log. It expires after 5 minutes; the transfer is then flagged and refunded, but the account is not blocked.</p>
          <form
            className="otp"
            noValidate
            onSubmit={(event) => {
              event.preventDefault()
              if (busy || fieldError(otpField, otp)) return
              void run((deps) => submitOtp(deps, result.context, otp))
            }}
          >
            <div className="field">
              <label htmlFor="flow-otp">6-digit OTP</label>
              <input id="flow-otp" inputMode="numeric" autoComplete="off" maxLength={6} value={otp} disabled={busy} aria-invalid={otpError ? true : undefined} onChange={(event) => setOtp(event.target.value)} />
            </div>
            <button type="submit" className="primary" disabled={busy || Boolean(fieldError(otpField, otp))}>Verify OTP</button>
          </form>
          {result.problem && <p className="notice notice-error" role="alert">{result.problem}</p>}
        </Step>
      )}

      <Step number={result?.kind === 'otp-required' ? 5 : 4} title="Result" active={Boolean(report)}>
        {!report ? <p className="muted">Shown once there is an outcome, with both balances and the sender’s transfers.</p> : (
          <>
            <div className={`notice notice-${report.tone}`} role="status">
              <strong>{report.tone === 'success' ? 'Success' : report.tone === 'warning' ? 'Warning' : 'Error'}: {report.title}</strong>
              <ul>{report.lines.map((line) => <li key={line}>{line}</li>)}</ul>
            </div>
            {'after' in result! && <SentTransfers history={result.after.history} />}
          </>
        )}
        {result && !busy && (
          <div className="actions">
            {context && report?.canRecheck && <button type="button" className="primary" onClick={() => void run((deps) => waitForStatus(deps, context))}>{result.kind === 'timeout' ? 'Keep waiting' : 'Check again'}</button>}
            {result.kind !== 'otp-required' && <button type="button" onClick={newTransfer}>New transfer, same accounts</button>}
            <button type="button" onClick={startOver}>Start over</button>
          </div>
        )}
      </Step>
    </>
  )
}
