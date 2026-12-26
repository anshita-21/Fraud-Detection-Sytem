import { compareDecimals } from '../lib/decimal'
import { RawNumber, type JsonInput } from '../lib/json'
import type { ApiServiceId } from './services'

export type FormValues = Record<string, string>

export interface Field {
  name: string
  label: string
  in: 'path' | 'query' | 'body'
  kind: 'text' | 'email' | 'amount' | 'select'
  required: boolean
  options?: readonly string[]
  hint?: string
  /** Blocks sending. */
  validate?: (value: string) => string | null
  /** Shown, but does not block sending: the server would accept it. */
  warn?: (value: string) => string | null
  /** Offer ids seen earlier in this session. */
  suggest?: 'account' | 'transaction' | 'order'
}

export interface Endpoint {
  id: string
  service: ApiServiceId
  method: 'GET' | 'POST' | 'PUT'
  /** Template; {name} is filled from the path field of the same name. */
  path: string
  title: string
  summary: string
  returns: string
  accept: 'json' | 'text'
  fields: readonly Field[]
  /** Only for bodies that are not a flat object of the body fields. */
  buildBody?: (values: FormValues) => JsonInput
  notes?: readonly string[]
  issues?: readonly string[]
  testOnly?: boolean
  /** When set, the request cannot be built until the user confirms this statement. */
  confirm?: string
  /** What a success response does and does not prove. */
  successNote?: string
}

const positiveAmount = (value: string): string | null => {
  if (!/^(0|[1-9]\d*)(\.\d+)?$/.test(value)) return 'Enter a plain decimal such as 250.00, with no sign, commas or leading zeros.'
  return compareDecimals(value, '0') === 1 ? null : 'Must be greater than 0.'
}
const twoDecimals = (value: string): string | null =>
  /\.\d{3,}$/.test(value) ? 'Balances are stored with 2 decimals, so the extra digits may be rounded.' : null
const twelveDigits = (value: string): string | null =>
  /^\d{12}$/.test(value) ? null : 'Account numbers created by this backend are exactly 12 digits, including leading zeros.'
// "." and ".." would be collapsed by the browser and hit a different endpoint.
const pathSegment = (value: string): string | null => (/^\.{1,2}$/.test(value) ? 'Cannot be "." or "..".' : null)

const accountPath: Field = {
  name: 'accountNumber', label: 'Account number', in: 'path', kind: 'text', required: true,
  validate: pathSegment, warn: twelveDigits, suggest: 'account',
}
const transactionPath: Field = {
  name: 'transactionId', label: 'Transaction ID', in: 'path', kind: 'text', required: true,
  validate: pathSegment, suggest: 'transaction', hint: 'The id field of the transfer response, not referenceNumber.',
}
const amountQuery: Field = {
  name: 'amount', label: 'Amount', in: 'query', kind: 'amount', required: true, validate: positiveAmount, warn: twoDecimals,
  hint: 'The positive-only rule is this form’s; the server does not check it.',
}
const bodyAmount: Field = {
  name: 'amount', label: 'Amount', in: 'body', kind: 'amount', required: true, validate: positiveAmount, warn: twoDecimals,
}

export const ENDPOINTS: readonly Endpoint[] = [
  {
    id: 'create-account', service: 'account', method: 'POST', path: '/api/v1/accounts', title: 'Create account',
    summary: 'Opens an ACTIVE account and generates its 12-digit number.', returns: '201 with the account', accept: 'json',
    fields: [
      { name: 'accountHolderName', label: 'Account holder name', in: 'body', kind: 'text', required: true },
      {
        name: 'email', label: 'Email', in: 'body', kind: 'email', required: true, hint: 'Must be unique across accounts.',
        validate: (value) => (/^[^\s@]+@[^\s@]+$/.test(value) ? null : 'Enter an email address such as name@example.test.'),
      },
      { name: 'phone', label: 'Phone', in: 'body', kind: 'text', required: true },
      { name: 'accountType', label: 'Account type', in: 'body', kind: 'select', required: true, options: ['SAVINGS', 'CURRENT', 'FIXED'] },
      { ...bodyAmount, name: 'initialDeposit', label: 'Initial deposit' },
    ],
    notes: ['A duplicate email is rejected with a generic 500, not a 409.'],
    issues: ['D17'],
  },
  {
    id: 'get-account', service: 'account', method: 'GET', path: '/api/v1/accounts/{accountNumber}', title: 'Get account',
    summary: 'Reads one account, including status and balance.', returns: '200 with the account', accept: 'json', fields: [accountPath],
  },
  {
    id: 'get-balance', service: 'account', method: 'GET', path: '/api/v1/accounts/{accountNumber}/balance', title: 'Get balance',
    summary: 'Reads the balance alone.', returns: '200 with a bare JSON number', accept: 'json', fields: [accountPath],
  },
  {
    id: 'block-account', service: 'account', method: 'PUT', path: '/api/v1/accounts/{accountNumber}/block', title: 'Block account',
    summary: 'Sets the account status to BLOCKED, so it can no longer be debited.', returns: '200 with plain text', accept: 'text', fields: [accountPath],
    confirm: 'I understand this API has no unblock endpoint.',
  },
  {
    id: 'deduct', service: 'account', method: 'PUT', path: '/api/v1/accounts/{accountNumber}/deduct', title: 'Deduct balance',
    summary: 'Internal step of a transfer: takes money from one account without recording a transaction.', returns: '200 with plain text', accept: 'text',
    fields: [accountPath, amountQuery],
    notes: ['The account must be ACTIVE and the amount strictly less than the balance.'], issues: ['D13', 'D14'],
  },
  {
    id: 'credit', service: 'account', method: 'PUT', path: '/api/v1/accounts/{accountNumber}/credit', title: 'Credit balance',
    summary: 'Internal step of a transfer: adds money to one account without recording a transaction.', returns: '200 with plain text', accept: 'text',
    fields: [accountPath, amountQuery], issues: ['D13', 'D14'],
  },
  {
    id: 'transfer', service: 'transaction', method: 'POST', path: '/api/v1/transactions/transfer', title: 'Start transfer',
    summary: 'Debits the sender, saves the transfer as PROCESSING and asks for a fraud check over Kafka.', returns: '201 with the transaction', accept: 'json',
    fields: [
      { name: 'senderAccountNumber', label: 'Sender account number', in: 'body', kind: 'text', required: true, warn: twelveDigits, suggest: 'account' },
      { name: 'receiverAccountNumber', label: 'Receiver account number', in: 'body', kind: 'text', required: true, warn: twelveDigits, suggest: 'account' },
      bodyAmount,
      { name: 'description', label: 'Description', in: 'body', kind: 'text', required: false },
    ],
    notes: ['The server does not check that the receiver exists or differs from the sender.'], issues: ['D1', 'D2', 'D15'],
    successNote: 'The transfer was accepted, not completed. The sender has been debited; poll the transaction for its status.',
  },
  {
    id: 'get-transaction', service: 'transaction', method: 'GET', path: '/api/v1/transactions/{transactionId}', title: 'Get transaction',
    summary: 'Reads the current status of one transfer.', returns: '200 with the transaction', accept: 'json', fields: [transactionPath], issues: ['D1'],
  },
  {
    id: 'sent-history', service: 'transaction', method: 'GET', path: '/api/v1/transactions/account/{accountNumber}', title: 'Sent transfers',
    summary: 'Lists transfers sent by an account, newest first.', returns: '200 with a list', accept: 'json', fields: [accountPath],
    notes: ['Received transfers are not included, so a receiver sees an empty list.'],
  },
  {
    id: 'verify-otp', service: 'transaction', method: 'POST', path: '/api/v1/transactions/{transactionId}/verify', title: 'Verify OTP',
    summary: 'Completes a transfer that is PENDING_VERIFICATION.', returns: '200 with the transaction', accept: 'json',
    fields: [
      transactionPath,
      { name: 'otp', label: 'OTP', in: 'query', kind: 'text', required: true, validate: (value) => (/^\d{6}$/.test(value) ? null : 'Enter the 6 digits.') },
    ],
    notes: ['There is one attempt. By design, a wrong OTP refunds the sender, marks the transfer FLAGGED and blocks the sender’s account.'],
    issues: ['D4', 'D5', 'D8'],
    confirm: 'The transfer is PENDING_VERIFICATION, and I understand a wrong OTP blocks the sender.',
    successNote: 'Check the status field: 200 is also returned when the OTP was wrong or expired and the transfer was FLAGGED.',
  },
  {
    id: 'create-order', service: 'payment', method: 'POST', path: '/api/v1/payments/create-order', title: 'Create payment order',
    summary: 'Creates an order at Razorpay and stores it with status CREATED.', returns: '201 with the order', accept: 'json',
    fields: [
      { name: 'accountNumber', label: 'Account number', in: 'body', kind: 'text', required: true, warn: twelveDigits, suggest: 'account' },
      {
        ...bodyAmount,
        warn: (value) => (compareDecimals(value, '21474836.47') === 1
          ? 'Above 21474836.47 the server’s conversion to paise overflows and sends a wrong amount.'
          : /\.\d{3,}$/.test(value) ? 'Digits beyond 2 decimals are cut off before the order is sent to Razorpay.' : null),
      },
      { name: 'description', label: 'Description', in: 'body', kind: 'text', required: false },
    ],
    notes: ['This makes the backend call the real Razorpay API with its own configured keys. The console never needs them.', 'There is no endpoint to read a payment back.'],
    issues: ['D7'],
    successNote: 'Order created, not paid. No money has moved.',
  },
  {
    id: 'payment-webhook', service: 'payment', method: 'POST', path: '/api/v1/payments/webhook', title: 'Simulate webhook',
    summary: 'Sends the event Razorpay would send after a payment attempt.', returns: '200 with plain text', accept: 'text', testOnly: true,
    fields: [
      { name: 'event', label: 'Event', in: 'body', kind: 'select', required: true, options: ['payment.captured', 'payment.failed'] },
      {
        name: 'orderId', label: 'Razorpay order ID', in: 'body', kind: 'text', required: true, suggest: 'order',
        hint: 'razorpayOrderId from the create-order response.', warn: (value) => (value.startsWith('order_') ? null : 'Razorpay order IDs start with order_.'),
      },
      { name: 'paymentId', label: 'Razorpay payment ID', in: 'body', kind: 'text', required: true, hint: 'Any made-up value such as pay_test_1. Stored only for payment.captured.' },
    ],
    buildBody: (values) => ({
      event: values.event ?? '',
      payload: { payment: { entity: { id: values.paymentId ?? '', order_id: values.orderId ?? '' } } },
    }),
    issues: ['D6', 'D12'],
    confirm: 'I understand this changes the stored payment status although no real money moves.',
    successNote: '200 only means the request was received. The same reply is sent when no order matched and nothing was updated.',
  },
]

export function getEndpoint(id: string): Endpoint {
  const endpoint = ENDPOINTS.find((item) => item.id === id)
  if (!endpoint) throw new Error(`Unknown endpoint: ${id}`)
  return endpoint
}

export function initialValues(endpoint: Endpoint): FormValues {
  return Object.fromEntries(endpoint.fields.map((field) => [field.name, field.options?.[0] ?? '']))
}

export function fieldError(field: Field, value: string): string | null {
  if (!value.trim()) return field.required ? `${field.label} is required.` : null
  if (field.options && !field.options.includes(value)) return `Choose one of ${field.options.join(', ')}.`
  return field.validate?.(value) ?? null
}

export function validate(endpoint: Endpoint, values: FormValues): Record<string, string> {
  const errors: Record<string, string> = {}
  for (const field of endpoint.fields) {
    const error = fieldError(field, values[field.name] ?? '')
    if (error) errors[field.name] = error
  }
  return errors
}

export function buildFlatBody(endpoint: Endpoint, values: FormValues): JsonInput {
  const body: { [key: string]: JsonInput } = {}
  for (const field of endpoint.fields) {
    const value = values[field.name] ?? ''
    if (field.in !== 'body' || (!field.required && !value.trim())) continue
    body[field.name] = field.kind === 'amount' ? new RawNumber(value) : value
  }
  return body
}
