import { describe, expect, it, vi } from 'vitest'
import { ENDPOINTS, getEndpoint, validate } from '../data/endpoints'
import { stubFetch } from '../test/stubFetch'
import { toPaise } from './decimal'
import { buildHealthRequest, buildRequest, explainOutcome, parseBody, readProblem, sendRequest } from './http'

const account = { accountNumber: '001234567890' }
const money = { ...account, amount: '10.50' }
const cases: Record<string, [values: Record<string, string>, method: string, path: string, body: string | null]> = {
  'create-account': [
    { accountHolderName: 'A "B"', email: 'a@b.test', phone: '1', accountType: 'CURRENT', initialDeposit: '100.00' }, 'POST', '/api/v1/accounts',
    '{"accountHolderName":"A \\"B\\"","email":"a@b.test","phone":"1","accountType":"CURRENT","initialDeposit":100.00}',
  ],
  'get-account': [account, 'GET', '/api/v1/accounts/001234567890', null],
  'get-balance': [account, 'GET', '/api/v1/accounts/001234567890/balance', null],
  'block-account': [account, 'PUT', '/api/v1/accounts/001234567890/block', null],
  deduct: [money, 'PUT', '/api/v1/accounts/001234567890/deduct?amount=10.50', null],
  credit: [{ ...money, operationId: 'a b&1' }, 'PUT', '/api/v1/accounts/001234567890/credit?amount=10.50&operationId=a%20b%261', null],
  transfer: [
    { senderAccountNumber: '001234567890', receiverAccountNumber: '000000000002', amount: '9999999999999.10', description: '' }, 'POST', '/api/v1/transactions/transfer',
    '{"senderAccountNumber":"001234567890","receiverAccountNumber":"000000000002","amount":9999999999999.10}',
  ],
  'get-transaction': [{ transactionId: 'a/b c?' }, 'GET', '/api/v1/transactions/a%2Fb%20c%3F', null],
  'sent-history': [account, 'GET', '/api/v1/transactions/account/001234567890', null],
  'verify-otp': [{ transactionId: 't-1', otp: '012345' }, 'POST', '/api/v1/transactions/t-1/verify?otp=012345', null],
  'create-order': [{ ...money, description: 'x' }, 'POST', '/api/v1/payments/create-order', '{"accountNumber":"001234567890","amount":10.50,"description":"x"}'],
  'payment-webhook': [
    { event: 'payment.failed', orderId: 'order_1', paymentId: 'pay_1', amount: '9999999999999.99' }, 'POST', '/api/v1/payments/webhook',
    '{"event":"payment.failed","payload":{"payment":{"entity":{"id":"pay_1","order_id":"order_1","amount":999999999999999,"currency":"INR"}}}}',
  ],
}

describe('request building', () => {
  it('has a case for all 12 endpoints', () => {
    expect(Object.keys(cases).sort()).toEqual(ENDPOINTS.map((endpoint) => endpoint.id).sort())
    expect(ENDPOINTS).toHaveLength(12)
  })

  it.each(Object.entries(cases))('%s', (id, [values, method, path, body]) => {
    const request = buildRequest(getEndpoint(id), values, 'gateway', true)
    expect(request).toMatchObject({ method, path, via: id === 'deduct' || id === 'credit' ? 'account' : 'gateway' })
    // Compared as text, ignoring layout, so lost digits or trailing zeros would show.
    expect(request.body && request.body.replace(/\n\s*/g, '').replace(/": /g, '":')).toBe(body)
    expect(request.headers['Content-Type']).toBe(body ? 'application/json' : undefined)
    expect(buildRequest(getEndpoint(id), values, 'direct', true)).toMatchObject({ path, via: getEndpoint(id).service })
  })

  it('sends the signature only when one is entered', () => {
    const values = cases['payment-webhook']![0]
    const headers = (signature: string) => buildRequest(getEndpoint('payment-webhook'), { ...values, 'X-Razorpay-Signature': signature }, 'direct', true).headers
    expect(headers('')).not.toHaveProperty('X-Razorpay-Signature')
    expect(headers('abc')).toHaveProperty('X-Razorpay-Signature', 'abc')
    expect(() => headers('a\nb')).toThrow('without spaces')
  })

  it('converts rupees to paise exactly', () => {
    expect(['0.01', '1.1', '19.99', '250', '90071992547409.93'].map(toPaise)).toEqual(['1', '110', '1999', '25000', '9007199254740993'])
    expect(toPaise('1.001')).toBeNull()
  })

  it('always checks health directly', () => {
    expect(buildHealthRequest('fraud')).toMatchObject({ route: 'direct', via: 'fraud', path: '/actuator/health' })
  })

  it('refuses invalid or unconfirmed requests', () => {
    expect(() => buildRequest(getEndpoint('get-account'), { accountNumber: '..' }, 'gateway')).toThrow()
    expect(() => buildRequest(getEndpoint('payment-webhook'), cases['payment-webhook']![0], 'gateway')).toThrow('confirmation')
  })
})

describe('validation', () => {
  const errors = (patch: Record<string, string>) => Object.keys(validate(getEndpoint('create-account'), { ...cases['create-account']![0], ...patch }))
  it.each([
    [{}, []],
    [{ accountHolderName: '  ' }, ['accountHolderName']],
    [{ email: 'nope' }, ['email']],
    [{ accountType: 'GOLD' }, ['accountType']],
    [{ initialDeposit: '0.00' }, ['initialDeposit']],
    [{ initialDeposit: '-5' }, ['initialDeposit']],
    [{ initialDeposit: '1e3' }, ['initialDeposit']],
    [{ initialDeposit: '0.01' }, []],
    [{ initialDeposit: '0.001' }, ['initialDeposit']],
    [{ initialDeposit: '10000000000000' }, ['initialDeposit']],
  ])('%j', (patch, expected) => expect(errors(patch)).toEqual(expected))
})

describe('response parsing', () => {
  it('keeps number digits and leading zeros', () => {
    const body = parseBody('{"accountNumber":"001","balance":9007199254740993.10,"list":[],"n":null}', 'application/json')
    expect(body).toEqual({
      kind: 'json', value: { accountNumber: '001', balance: '9007199254740993.10', list: [], n: null },
      text: '{\n  "accountNumber": "001",\n  "balance": 9007199254740993.10,\n  "list": [],\n  "n": null\n}',
    })
  })
  it('handles a bare number, plain text, mislabelled text and an empty body', () => {
    expect(parseBody('900.00', 'application/json')).toEqual({ kind: 'number', text: '900.00' })
    expect(parseBody('Account blocked successfully', 'text/plain')).toEqual({ kind: 'text', text: 'Account blocked successfully' })
    expect(parseBody('webhook succeeded', 'application/json')).toEqual({ kind: 'text', text: 'webhook succeeded' })
    expect(parseBody('', null)).toEqual({ kind: 'empty' })
  })
})

describe('sending (stubbed fetch)', () => {
  const request = buildRequest(getEndpoint('get-balance'), account, 'direct')
  it('tells a backend 502 from an unreachable service', async () => {
    stubFetch(() => ({ status: 502, body: '{"status":502}' }))
    expect((await sendRequest(request)).outcome).toMatchObject({ kind: 'response', status: 502 })
    stubFetch(() => ({ unreachable: 'ECONNREFUSED' }))
    expect((await sendRequest(request)).outcome).toMatchObject({ kind: 'unreachable', delivered: false })
    stubFetch(() => ({ unreachable: 'ECONNRESET' }))
    expect((await sendRequest(request)).outcome).toMatchObject({ kind: 'unreachable', delivered: 'unknown' })
  })
  it('reads problem replies, and leaves other errors alone', async () => {
    stubFetch(() => ({ status: 409, type: 'application/problem+json', body: '{"detail":"Email already in use.","code":"DUPLICATE_EMAIL","errors":{"email":"taken"}}' }))
    const exchange = await sendRequest(request)
    expect(readProblem(exchange)).toEqual({ detail: 'Email already in use.', code: 'DUPLICATE_EMAIL', errors: [['email', 'taken']], transactionId: null })
    expect(explainOutcome(exchange)).toBe('Email already in use (HTTP 409, DUPLICATE_EMAIL) [email: taken]')
    stubFetch(() => ({ status: 500, body: '{"status":500,"error":"Internal Server Error"}' }))
    expect(readProblem(await sendRequest(request))).toBeNull()
  })
  it('reports a missing proxy, a network error and a timeout', async () => {
    vi.stubGlobal('fetch', async () => new Response('<html>'))
    expect((await sendRequest(request)).outcome.kind).toBe('console-offline')
    vi.stubGlobal('fetch', async () => { throw new TypeError('Failed to fetch') })
    expect((await sendRequest(request)).outcome.kind).toBe('console-offline')
    vi.stubGlobal('fetch', (_: string, init: RequestInit) => new Promise((_resolve, reject) => init.signal!.addEventListener('abort', () => reject(new Error('aborted')))))
    expect((await sendRequest(request, { timeoutMs: 5 })).outcome).toEqual({ kind: 'timeout', afterMs: 5 })
  })
})
