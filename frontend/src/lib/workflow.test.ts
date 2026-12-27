import { describe, expect, it } from 'vitest'
import { stubFetch, type StubReply } from '../test/stubFetch'
import { sendRequest } from './http'
import { reportResult, runTransfer, submitOtp, type WorkflowDeps, type WorkflowResult } from './workflow'

const input = { sender: '000000000001', receiver: '000000000002', amount: '100.00', description: '' }

interface Behaviour {
  /** Status returned by each successive poll; the last one repeats. */
  polls: string[]
  /** Whether COMPLETED credits the receiver. */
  credits?: boolean
  transfer?: StubReply
  /** Status after a verify call, or an HTTP error. */
  verify?: string | StubReply
  /** Whether the refund of a FLAGGED transfer goes through. */
  refunds?: boolean
}

/** STUB of the banking backend with just enough state for the workflow. */
function stubBank({ polls, credits = true, transfer, verify, refunds = true }: Behaviour) {
  let sender = '1000.00'
  let receiver = '50.00'
  let status = 'PROCESSING'
  const queue = [...polls]
  const setStatus = (next: string) => {
    status = next
    if (next === 'COMPLETED' && credits) receiver = '150.00'
    if (next === 'FLAGGED' && refunds) sender = '1000.00'
  }
  const transaction = () => `{"id":"t-1","status":"${status}","amount":100.00,"receiverAccountNumber":"${input.receiver}","failureReason":${status === 'FLAGGED' ? `"wrong otp","refundPending":${!refunds},"refundedAt":${refunds ? '"2026-01-01T10:00:00"' : 'null'}` : 'null'}}`
  return stubFetch(({ url }) => {
    if (url.endsWith('/transfer')) {
      if (transfer) return transfer
      sender = '900.00'
      return { status: 201, body: transaction() }
    }
    if (url.includes('/verify')) {
      if (typeof verify === 'object') return verify
      setStatus(verify ?? 'COMPLETED')
      queue.splice(0, queue.length, status)
      return { body: transaction() }
    }
    if (url.includes('/transactions/account/')) return { body: `[${transaction()}]` }
    if (url.endsWith('/t-1')) {
      setStatus((queue.length > 1 ? queue.shift() : queue[0]) ?? status)
      return { body: transaction() }
    }
    const isSender = url.endsWith(input.sender)
    return { body: `{"accountNumber":"${isSender ? input.sender : input.receiver}","status":"ACTIVE","balance":${isSender ? sender : receiver}}` }
  })
}

const deps = (): WorkflowDeps => ({
  send: sendRequest, route: 'gateway', signal: new AbortController().signal, pollEveryMs: 5, statusTimeoutMs: 60, creditTimeoutMs: 40,
})
const report = (result: WorkflowResult) => {
  if (result.kind !== 'final' && result.kind !== 'timeout' && result.kind !== 'rejected') throw new Error(`No report for ${result.kind}`)
  return reportResult(result)
}

describe('guided transfer (stubbed fetch)', () => {
  it('reports success only for COMPLETED with a matching credit', async () => {
    stubBank({ polls: ['PROCESSING', 'COMPLETED'] })
    const result = await runTransfer(deps(), input)
    expect(report(result)).toMatchObject({ tone: 'success' })
    expect(report(result).lines).toContain('Receiver balance went from 50.00 to 150.00 (+100.00).')
  })

  it('does not call COMPLETED a success when the credit never arrives', async () => {
    stubBank({ polls: ['COMPLETED'], credits: false })
    expect(report(await runTransfer(deps(), input))).toMatchObject({ tone: 'warning', canRecheck: true })
  })

  it('stops after the time limit and says the sender was debited', async () => {
    stubBank({ polls: ['PROCESSING'] })
    const result = await runTransfer(deps(), input)
    expect(result.kind).toBe('timeout')
    expect(report(result)).toMatchObject({ tone: 'warning', title: 'Not finished: still PROCESSING', canRecheck: true })
    expect(report(result).lines.join()).toContain('The sender has been debited')
  })

  it('keeps polling after a 202 PENDING', async () => {
    const pending = { status: 202, body: '{"id":"t-1","status":"PENDING"}' }
    stubBank({ polls: ['PENDING', 'PROCESSING', 'COMPLETED'], transfer: pending })
    expect(report(await runTransfer(deps(), input)).tone).toBe('success')
    stubBank({ polls: ['PENDING'], transfer: pending })
    const waiting = report(await runTransfer(deps(), input))
    expect(waiting).toMatchObject({ tone: 'warning', title: 'Not finished: still PENDING', canRecheck: true })
    expect(waiting.lines.join()).not.toContain('has been debited')
  })

  it('says a FAILED transfer took no money', async () => {
    stubBank({ polls: ['FAILED'], transfer: { status: 202, body: '{"id":"t-1","status":"PENDING"}' } })
    expect(report(await runTransfer(deps(), input))).toMatchObject({ tone: 'error', title: 'Transfer FAILED: the debit was refused' })
  })

  it('does not claim a refund that is still pending', async () => {
    stubBank({ polls: ['FLAGGED'], refunds: false })
    const flagged = report(await runTransfer(deps(), input))
    expect(flagged).toMatchObject({ title: 'Transfer FLAGGED, refund still pending', canRecheck: true })
    expect(flagged.lines).toContain('The sender has not been refunded yet. The backend is still retrying the refund.')
  })

  it('pauses for an OTP, then completes', async () => {
    const calls = stubBank({ polls: ['PROCESSING', 'PENDING_VERIFICATION'] })
    const paused = await runTransfer(deps(), input)
    if (paused.kind !== 'otp-required') throw new Error(paused.kind)
    expect(calls.some((call) => call.url.includes('/verify'))).toBe(false)
    expect(report(await submitOtp(deps(), paused.context, '123456')).tone).toBe('success')
  })

  it('reports FLAGGED with the refund after a wrong OTP', async () => {
    stubBank({ polls: ['PENDING_VERIFICATION'], verify: 'FLAGGED' })
    const paused = await runTransfer(deps(), input)
    if (paused.kind !== 'otp-required') throw new Error(paused.kind)
    const flagged = report(await submitOtp(deps(), paused.context, '000000'))
    expect(flagged).toMatchObject({ tone: 'error', title: 'Transfer FLAGGED, sender refunded', canRecheck: false })
    expect(flagged.lines).toContain('Sender balance is unchanged at 1000.00.')
  })

  it('stays on the OTP step when verification errors', async () => {
    stubBank({ polls: ['PENDING_VERIFICATION'], verify: { status: 500, body: '{"status":500}' } })
    const paused = await runTransfer(deps(), input)
    if (paused.kind !== 'otp-required') throw new Error(paused.kind)
    expect(await submitOtp(deps(), paused.context, '123456')).toMatchObject({ kind: 'otp-required', problem: expect.stringContaining('HTTP 500') })
  })

  it('says a malformed OTP did not use the attempt', async () => {
    stubBank({ polls: ['PENDING_VERIFICATION'], verify: { status: 400, body: '{"detail":"OTP must be 6 digits","code":"VALIDATION_FAILED"}' } })
    const paused = await runTransfer(deps(), input)
    if (paused.kind !== 'otp-required') throw new Error(paused.kind)
    const again = await submitOtp(deps(), paused.context, '123456')
    expect(again).toMatchObject({ problem: expect.stringMatching(/^Verification did not go through: OTP must be 6 digits .*was not used\.$/) })
  })

  it('does not verify a transfer that is no longer waiting', async () => {
    const calls = stubBank({ polls: ['PENDING_VERIFICATION', 'COMPLETED'] })
    const paused = await runTransfer(deps(), input)
    if (paused.kind !== 'otp-required') throw new Error(paused.kind)
    await submitOtp(deps(), paused.context, '123456')
    expect(calls.some((call) => call.url.includes('/verify'))).toBe(false)
  })

  it('separates a refused transfer from an unknown outcome and one that was never delivered', async () => {
    stubBank({ polls: [], transfer: { status: 422, body: '{"detail":"Insufficient balance","code":"INSUFFICIENT_BALANCE","transactionId":"t-9"}' } })
    const refused = report(await runTransfer(deps(), input))
    expect(refused.title).toBe('Transfer refused: Insufficient balance (HTTP 422, INSUFFICIENT_BALANCE)')
    expect(refused.lines[0]).toContain('Transaction t-9')
    stubBank({ polls: [], transfer: { status: 500, body: '{"status":500}' } })
    expect(report(await runTransfer(deps(), input)).title).toContain('outcome is unknown: HTTP 500')
    stubBank({ polls: [], transfer: { status: 503, body: '{"detail":"No money was moved","code":"ACCOUNT_SERVICE_UNAVAILABLE"}' } })
    expect(report(await runTransfer(deps(), input)).title).not.toContain('outcome is unknown')
    stubBank({ polls: [], transfer: { status: 503, body: '{"detail":"Try again later","code":"SERVICE_UNAVAILABLE"}' } })
    expect(report(await runTransfer(deps(), input)).title).toContain('outcome is unknown')
    stubBank({ polls: [], transfer: { unreachable: 'ECONNREFUSED' } })
    expect(report(await runTransfer(deps(), input)).title).toContain('Transfer not sent')
  })
})
