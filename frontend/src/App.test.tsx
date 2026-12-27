import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, describe, expect, it } from 'vitest'
import { App } from './App'
import { stubFetch } from './test/stubFetch'

afterEach(cleanup)

const open = (hash: string) => {
  window.location.hash = hash
  render(<App />)
}
const type = (label: RegExp, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } })
const button = (name: string) => screen.getByRole<HTMLButtonElement>('button', { name })

describe('console (stubbed fetch)', () => {
  it('sends through the gateway by default and directly after switching', async () => {
    const calls = stubFetch(() => ({ body: '900.00' }))
    open('#/endpoint/get-balance')
    type(/^Account number/, '001234567890')
    fireEvent.click(button('Get balance'))
    await screen.findByText('900.00')
    const response = () => within(screen.getByRole('region', { name: 'Response' }))
    response().getByText('Via gateway')

    fireEvent.click(screen.getByLabelText('Direct to service'))
    fireEvent.click(button('Get balance'))
    await screen.findByText('900.00')
    response().getByText('Direct to account service')
    expect(calls.map((call) => call.url)).toEqual([
      '/proxy/gateway/api/v1/accounts/001234567890/balance',
      '/proxy/account/api/v1/accounts/001234567890/balance',
    ])
  })

  it('does not send an invalid form', async () => {
    const calls = stubFetch(() => ({}))
    open('#/endpoint/transfer')
    fireEvent.click(button('Start transfer'))
    await screen.findByText('Error: Amount is required.')
    expect(calls).toHaveLength(0)
  })

  it('says when a service is unreachable', async () => {
    stubFetch(() => ({ unreachable: 'ECONNREFUSED' }))
    open('#/endpoint/get-account')
    type(/^Account number/, '001234567890')
    fireEvent.click(button('Get account'))
    await screen.findByText('API gateway is unreachable')
  })

  it.each(['deduct', 'credit'])('always sends %s to the account service', async (id) => {
    const calls = stubFetch(() => ({ body: 'done', type: 'text/plain' }))
    open(`#/endpoint/${id}`)
    screen.getByText(/the gateway does not route it/)
    type(/^Account number/, '001234567890')
    type(/^Amount/, '10.50')
    expect(screen.getByLabelText<HTMLInputElement>('Through gateway').checked).toBe(true)
    fireEvent.click(button(id === 'deduct' ? 'Deduct balance' : 'Credit balance'))
    await screen.findByText('done')
    // Form, response and request badges.
    expect(screen.getAllByText('Direct to account service')).toHaveLength(3)
    expect(calls.map((call) => call.url)).toEqual([`/proxy/account/api/v1/accounts/001234567890/${id}?amount=10.50`])
  })

  it('shows the detail, code and field errors of a problem reply above the raw body', async () => {
    const body = '{"detail":"Request is invalid","code":"VALIDATION_FAILED","status":400,"errors":{"phone":"phone is too long"}}'
    stubFetch(() => ({ status: 400, type: 'application/problem+json', body }))
    open('#/endpoint/get-account')
    type(/^Account number/, '001234567890')
    fireEvent.click(button('Get account'))
    await screen.findByText('Request is invalid')
    screen.getByText('VALIDATION_FAILED')
    screen.getByText(/^: phone is too long/)
    screen.getByText(/"code": "VALIDATION_FAILED"/)
  })

  it('lists the known limitations', () => {
    stubFetch(() => ({}))
    open('#/limitations')
    screen.getByRole('heading', { name: 'Known limitations' })
    screen.getByRole('heading', { name: 'No user login or ownership checks' })
  })

  it('holds the webhook until confirmed, and asks again after each change or send', async () => {
    const calls = stubFetch(() => ({ body: 'webhook succeeded', type: 'text/plain' }))
    open('#/endpoint/payment-webhook')
    screen.getByText('TEST ONLY')
    type(/^Razorpay order ID/, 'order_1')
    type(/^Razorpay payment ID/, 'pay_"é"')
    type(/^Amount/, '10.5')
    type(/^Signature/, 'ab'.repeat(32))
    const send = () => button('Send test webhook')
    const confirm = () => screen.getByRole<HTMLInputElement>('checkbox')
    expect(send().disabled).toBe(true)
    fireEvent.submit(send().closest('form')!)
    expect(calls).toHaveLength(0)

    fireEvent.click(confirm())
    type(/^Razorpay order ID/, 'order_2')
    expect(send().disabled).toBe(true)

    fireEvent.click(confirm())
    const shownBefore = screen.getByLabelText('Exact body').textContent
    fireEvent.click(send())
    await screen.findByText('webhook succeeded')
    expect(calls).toHaveLength(1)
    expect(calls[0]!.headers['X-Razorpay-Signature']).toBe('ab'.repeat(32))
    expect(calls[0]!.body).toBe('{"event":"payment.captured","payload":{"payment":{"entity":{"id":"pay_\\"é\\"","order_id":"order_2","amount":1050,"currency":"INR"}}}}')
    expect(shownBefore).toBe(calls[0]!.body)
    expect(screen.getByRole('region', { name: 'Request' }).querySelector('pre')!.textContent).toBe(calls[0]!.body)
    expect(confirm().checked).toBe(false)
  })
})
