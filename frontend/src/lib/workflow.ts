import { getEndpoint, type FormValues } from '../data/endpoints'
import type { Route } from '../data/services'
import { compareDecimals, subtractDecimals } from './decimal'
import { buildRequest, describeOutcome, isSuccess, successObject, type Exchange, type PreparedRequest, type SendOptions } from './http'

export interface AccountSnapshot {
  accountNumber: string
  holder: string
  status: string
  /** Exact text from the response. */
  balance: string
}

export interface TransactionSnapshot {
  id: string
  status: string
  amount: string
  receiver: string
  failureReason: string | null
  createdAt: string
}

export interface TransferInput {
  sender: string
  receiver: string
  amount: string
  description: string
}

export type Stage = 'reading balances' | 'sending transfer' | 'waiting for status' | 'verifying OTP' | 'checking balances'

export interface WorkflowDeps {
  send: (request: PreparedRequest, options: SendOptions) => Promise<Exchange>
  route: Route
  signal: AbortSignal
  onStage?: (stage: Stage, transaction: TransactionSnapshot | null) => void
  pollEveryMs?: number
  statusTimeoutMs?: number
  creditTimeoutMs?: number
}

interface Context {
  input: TransferInput
  before: { sender: AccountSnapshot; receiver: AccountSnapshot }
  transaction: TransactionSnapshot
}

export interface Settlement {
  sender: AccountSnapshot | null
  receiver: AccountSnapshot | null
  history: TransactionSnapshot[] | null
}

export type WorkflowResult =
  | { kind: 'not-sent'; reason: string }
  | { kind: 'rejected'; detail: string; delivered: boolean; before: Context['before']; after: Settlement; input: TransferInput }
  | { kind: 'otp-required'; context: Context; problem: string | null }
  | { kind: 'timeout'; context: Context; waitedMs: number; lastError: string | null; after: Settlement }
  | { kind: 'final'; context: Context; after: Settlement }
  | { kind: 'cancelled' }

const text = (value: unknown): string => (value === null || value === undefined ? '' : String(value))

export function readAccount(exchange: Exchange): AccountSnapshot | null {
  const body = successObject(exchange)
  if (!body || !body.accountNumber) return null
  return { accountNumber: text(body.accountNumber), holder: text(body.accountHolderName), status: text(body.status), balance: text(body.balance) }
}

function toTransaction(body: Record<string, unknown>): TransactionSnapshot | null {
  if (!body.id || !body.status) return null
  return {
    id: text(body.id), status: text(body.status), amount: text(body.amount), receiver: text(body.receiverAccountNumber),
    failureReason: text(body.failureReason) || null, createdAt: text(body.createdAt),
  }
}

function readTransaction(exchange: Exchange): TransactionSnapshot | null {
  const body = successObject(exchange)
  return body && toTransaction(body)
}

function readHistory(exchange: Exchange): TransactionSnapshot[] | null {
  if (!isSuccess(exchange) || exchange.outcome.kind !== 'response' || exchange.outcome.body.kind !== 'json') return null
  const list = exchange.outcome.body.value
  if (!Array.isArray(list)) return null
  return list.flatMap((item: unknown) => {
    const transaction = item && typeof item === 'object' ? toTransaction(item as Record<string, unknown>) : null
    return transaction ? [transaction] : []
  })
}

const sleep = (ms: number, signal: AbortSignal): Promise<void> =>
  new Promise((resolve) => {
    if (signal.aborted) return resolve()
    const done = () => {
      clearTimeout(timer)
      signal.removeEventListener('abort', done)
      resolve()
    }
    const timer = setTimeout(done, ms)
    signal.addEventListener('abort', done)
  })

const call = (deps: WorkflowDeps, id: string, values: FormValues, timeoutMs?: number, confirmed = false): Promise<Exchange> =>
  deps.send(buildRequest(getEndpoint(id), values, deps.route, confirmed), { signal: deps.signal, timeoutMs })

const getAccount = (deps: WorkflowDeps, accountNumber: string, timeoutMs?: number) =>
  call(deps, 'get-account', { accountNumber }, timeoutMs)

async function settle(deps: WorkflowDeps, input: TransferInput): Promise<Settlement> {
  const sender = readAccount(await getAccount(deps, input.sender))
  const receiver = readAccount(await getAccount(deps, input.receiver))
  const history = readHistory(await call(deps, 'sent-history', { accountNumber: input.sender }))
  return { sender, receiver, history }
}

/** After COMPLETED the credit is asynchronous, so give the receiver's balance a bounded time to change. */
async function settleCompleted(deps: WorkflowDeps, context: Context): Promise<Settlement> {
  const deadline = Date.now() + (deps.creditTimeoutMs ?? 10_000)
  for (;;) {
    const receiver = readAccount(await getAccount(deps, context.input.receiver, Math.max(1, deadline - Date.now())))
    const changed = receiver && compareDecimals(receiver.balance, context.before.receiver.balance) !== 0
    if (changed || deps.signal.aborted || Date.now() + (deps.pollEveryMs ?? 2_000) >= deadline) return settle(deps, context.input)
    await sleep(deps.pollEveryMs ?? 2_000, deps.signal)
  }
}

async function conclude(deps: WorkflowDeps, context: Context): Promise<WorkflowResult | null> {
  const { status } = context.transaction
  if (status === 'PENDING_VERIFICATION') return { kind: 'otp-required', context, problem: null }
  if (status !== 'COMPLETED' && status !== 'FAILED' && status !== 'FLAGGED') return null
  deps.onStage?.('checking balances', context.transaction)
  const after = status === 'COMPLETED' ? await settleCompleted(deps, context) : await settle(deps, context.input)
  return deps.signal.aborted ? { kind: 'cancelled' } : { kind: 'final', context, after }
}

/** Polls until the status needs a decision or the time limit passes. Also used for "keep waiting". */
export async function waitForStatus(deps: WorkflowDeps, start: Context): Promise<WorkflowResult> {
  const every = deps.pollEveryMs ?? 2_000
  const limit = deps.statusTimeoutMs ?? 30_000
  const startedAt = Date.now()
  let context = start
  let lastError: string | null = null
  for (;;) {
    if (deps.signal.aborted) return { kind: 'cancelled' }
    deps.onStage?.('waiting for status', context.transaction)
    const remaining = limit - (Date.now() - startedAt)
    if (remaining <= 0) break
    const exchange = await call(deps, 'get-transaction', { transactionId: context.transaction.id }, remaining)
    const transaction = readTransaction(exchange)
    lastError = transaction ? null : describeOutcome(exchange)
    if (transaction) context = { ...context, transaction }
    const result = await conclude(deps, context)
    if (result) return result
    await sleep(Math.min(every, Math.max(0, limit - (Date.now() - startedAt))), deps.signal)
  }
  const waitedMs = Date.now() - startedAt
  deps.onStage?.('checking balances', context.transaction)
  const after = await settle(deps, context.input)
  return deps.signal.aborted ? { kind: 'cancelled' } : { kind: 'timeout', context, waitedMs, lastError, after }
}

export async function runTransfer(deps: WorkflowDeps, input: TransferInput): Promise<WorkflowResult> {
  deps.onStage?.('reading balances', null)
  const senderExchange = await getAccount(deps, input.sender)
  const sender = readAccount(senderExchange)
  if (deps.signal.aborted) return { kind: 'cancelled' }
  if (!sender) return { kind: 'not-sent', reason: `The sender account could not be read: ${describeOutcome(senderExchange)}.` }
  const receiverExchange = await getAccount(deps, input.receiver)
  const receiver = readAccount(receiverExchange)
  if (deps.signal.aborted) return { kind: 'cancelled' }
  if (!receiver) return { kind: 'not-sent', reason: `The receiver account could not be read: ${describeOutcome(receiverExchange)}.` }
  const before = { sender, receiver }

  deps.onStage?.('sending transfer', null)
  const exchange = await call(deps, 'transfer', {
    senderAccountNumber: input.sender, receiverAccountNumber: input.receiver, amount: input.amount, description: input.description,
  })
  const transaction = readTransaction(exchange)
  if (!transaction) {
    if (deps.signal.aborted) return { kind: 'cancelled' }
    const delivered = !(exchange.outcome.kind === 'unreachable' && exchange.outcome.delivered === false)
    deps.onStage?.('checking balances', null)
    return { kind: 'rejected', detail: describeOutcome(exchange), delivered, before, after: await settle(deps, input), input }
  }
  const context = { input, before, transaction }
  return (await conclude(deps, context)) ?? waitForStatus(deps, context)
}

export async function submitOtp(deps: WorkflowDeps, context: Context, otp: string): Promise<WorkflowResult> {
  // The server does not guard against verifying a transfer in another state, so check first.
  const check = readTransaction(await call(deps, 'get-transaction', { transactionId: context.transaction.id }))
  if (deps.signal.aborted) return { kind: 'cancelled' }
  if (!check) return { kind: 'otp-required', context, problem: 'The status could not be re-read, so the OTP was not sent.' }
  if (check.status !== 'PENDING_VERIFICATION') return waitForStatus(deps, { ...context, transaction: check })

  deps.onStage?.('verifying OTP', check)
  const exchange = await call(deps, 'verify-otp', { transactionId: check.id, otp }, undefined, true)
  if (deps.signal.aborted) return { kind: 'cancelled' }
  // On an error the server may still have acted, so trust a fresh read over the failed response.
  const latest = readTransaction(exchange) ?? readTransaction(await call(deps, 'get-transaction', { transactionId: check.id })) ?? check
  const next = { ...context, transaction: latest }
  if (latest.status === 'PENDING_VERIFICATION') {
    return { kind: 'otp-required', context: next, problem: `Verification did not go through: ${describeOutcome(exchange)}. The transfer is still PENDING_VERIFICATION.` }
  }
  return (await conclude(deps, next)) ?? waitForStatus(deps, next)
}

export interface Report {
  tone: 'success' | 'warning' | 'error'
  title: string
  lines: string[]
  issues: string[]
}

function balanceLine(who: string, before: AccountSnapshot, after: AccountSnapshot | null): string {
  if (!after) return `${who} balance was ${before.balance} before the transfer and could not be re-read.`
  const change = subtractDecimals(after.balance, before.balance)
  if (change === null) return `${who} balance: ${before.balance} before, ${after.balance} after.`
  if (compareDecimals(change, '0') === 0) return `${who} balance is unchanged at ${after.balance}.`
  return `${who} balance went from ${before.balance} to ${after.balance} (${change.startsWith('-') ? '' : '+'}${change}).`
}

function moved(before: AccountSnapshot, after: AccountSnapshot | null): string | null {
  return after && subtractDecimals(after.balance, before.balance)
}

/** Turns what was observed into words. Success requires COMPLETED and a matching receiver credit. */
export function reportResult(result: Extract<WorkflowResult, { kind: 'rejected' | 'timeout' | 'final' }>): Report {
  const before = result.kind === 'rejected' ? result.before : result.context.before
  const input = result.kind === 'rejected' ? result.input : result.context.input
  const { after } = result
  const lines = [balanceLine('Sender', before.sender, after.sender), balanceLine('Receiver', before.receiver, after.receiver)]
  if (after.sender && after.sender.status !== before.sender.status) lines.push(`Sender account status is now ${after.sender.status}.`)

  if (result.kind === 'rejected') {
    const senderChange = moved(before.sender, after.sender)
    if (!result.delivered) return { tone: 'error', title: `Transfer not sent: ${result.detail}`, lines, issues: [] }
    lines.unshift(
      senderChange !== null && compareDecimals(senderChange, '0') === 0
        ? 'No transaction was returned and the sender was not debited at the time of this check.'
        : 'No transaction was returned, but the debit happens before the transfer is saved, so money may have moved. Check the sent transfers before trying again.',
    )
    return { tone: 'error', title: `Transfer failed or its outcome is unknown: ${result.detail}`, lines, issues: ['D17', 'D15'] }
  }

  const { status, failureReason } = result.context.transaction
  if (result.kind === 'timeout') {
    const debit = moved(before.sender, after.sender)
    const debited = debit !== null && compareDecimals(debit, `-${input.amount}`) === 0
    lines.unshift(
      `The last status seen was ${status}, after waiting ${Math.round(result.waitedMs / 1000)} s.`,
      debited
        ? 'The sender has already been debited. The transfer has not been confirmed.'
        : 'The backend debits the sender before it returns a transfer, so treat the sender as debited. The transfer has not been confirmed.',
    )
    if (result.lastError) lines.push(`The most recent status check failed: ${result.lastError}.`)
    return { tone: 'warning', title: `Not completed: still ${status}`, lines, issues: ['D1', 'D2'] }
  }

  if (status === 'COMPLETED') {
    const credit = moved(before.receiver, after.receiver)
    if (credit !== null && compareDecimals(credit, input.amount) === 0) {
      return { tone: 'success', title: 'Transfer COMPLETED and receiver credited', lines, issues: [] }
    }
    const unchanged = credit !== null && compareDecimals(credit, '0') === 0
    if (credit !== null && !unchanged) lines.push(`The receiver was expected to change by +${input.amount}. Other activity on the account could explain the difference.`)
    return {
      tone: 'warning',
      title: credit === null ? 'Transfer COMPLETED, receiver credit not checked' : unchanged ? 'Transfer COMPLETED, but no receiver credit seen yet' : 'Transfer COMPLETED, but the receiver balance does not match',
      lines, issues: unchanged ? ['D3'] : ['D11', 'D14'],
    }
  }
  if (failureReason) lines.unshift(`Reason given by the backend: ${failureReason}`)
  if (status === 'FLAGGED') lines.push('If the OTP was wrong, the sender’s account is blocked asynchronously, so its status may change shortly.')
  return { tone: 'error', title: `Transfer ${status}, not completed`, lines, issues: [] }
}

export type { Context as WorkflowContext }
