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

  it('holds the webhook until confirmed, and asks again after each change or send', async () => {
    const calls = stubFetch(() => ({ body: 'webhook succeeded', type: 'text/plain' }))
    open('#/endpoint/payment-webhook')
    screen.getByText('TEST ONLY')
    type(/^Razorpay order ID/, 'order_1')
    type(/^Razorpay payment ID/, 'pay_1')
    const send = () => button('Send test webhook')
    const confirm = () => screen.getByRole<HTMLInputElement>('checkbox')
    expect(send().disabled).toBe(true)
    fireEvent.submit(send().closest('form')!)
    expect(calls).toHaveLength(0)

    fireEvent.click(confirm())
    type(/^Razorpay order ID/, 'order_2')
    expect(send().disabled).toBe(true)

    fireEvent.click(confirm())
    fireEvent.click(send())
    await screen.findByText('webhook succeeded')
    screen.getByText(/no order matched and nothing was updated/)
    expect(calls).toHaveLength(1)
    expect(confirm().checked).toBe(false)
  })
})
