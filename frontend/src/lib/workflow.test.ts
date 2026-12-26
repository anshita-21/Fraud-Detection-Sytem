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
}

/** STUB of the banking backend with just enough state for the workflow. */
function stubBank({ polls, credits = true, transfer, verify }: Behaviour) {
  let sender = '1000.00'
  let receiver = '50.00'
  let status = 'PROCESSING'
  const queue = [...polls]
  const setStatus = (next: string) => {
    status = next
    if (next === 'COMPLETED' && credits) receiver = '150.00'
    if (next === 'FLAGGED') sender = '1000.00'
  }
  const transaction = () => `{"id":"t-1","status":"${status}","amount":100.00,"receiverAccountNumber":"${input.receiver}","failureReason":${status === 'FLAGGED' ? '"wrong otp"' : 'null'}}`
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
    expect(report(await runTransfer(deps(), input))).toMatchObject({ tone: 'warning', issues: ['D3'] })
  })

  it('stops after the time limit and says the sender was debited', async () => {
    stubBank({ polls: ['PROCESSING'] })
    const result = await runTransfer(deps(), input)
    expect(result.kind).toBe('timeout')
    expect(report(result)).toMatchObject({ tone: 'warning', title: 'Not completed: still PROCESSING', issues: ['D1', 'D2'] })
    expect(report(result).lines).toContain('The sender has already been debited. The transfer has not been confirmed.')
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
    expect(flagged).toMatchObject({ tone: 'error', title: 'Transfer FLAGGED, not completed' })
    expect(flagged.lines).toContain('Sender balance is unchanged at 1000.00.')
  })

  it('stays on the OTP step when verification errors', async () => {
    stubBank({ polls: ['PENDING_VERIFICATION'], verify: { status: 500, body: '{"status":500}' } })
    const paused = await runTransfer(deps(), input)
    if (paused.kind !== 'otp-required') throw new Error(paused.kind)
    expect(await submitOtp(deps(), paused.context, '123456')).toMatchObject({ kind: 'otp-required', problem: expect.stringContaining('HTTP 500') })
  })

  it('does not verify a transfer that is no longer waiting', async () => {
    const calls = stubBank({ polls: ['PENDING_VERIFICATION', 'COMPLETED'] })
    const paused = await runTransfer(deps(), input)
    if (paused.kind !== 'otp-required') throw new Error(paused.kind)
    await submitOtp(deps(), paused.context, '123456')
    expect(calls.some((call) => call.url.includes('/verify'))).toBe(false)
  })

  it('separates a rejected transfer from one that was never delivered', async () => {
    stubBank({ polls: [], transfer: { status: 500, body: '{"status":500}' } })
    expect(report(await runTransfer(deps(), input)).title).toContain('outcome is unknown: HTTP 500')
    stubBank({ polls: [], transfer: { unreachable: 'ECONNREFUSED' } })
    expect(report(await runTransfer(deps(), input)).title).toContain('Transfer not sent')
  })
})
