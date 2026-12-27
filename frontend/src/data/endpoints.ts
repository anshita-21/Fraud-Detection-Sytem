import { compareDecimals, toPaise } from '../lib/decimal'
import { RawNumber, type JsonInput } from '../lib/json'
import type { ApiServiceId } from './services'

export type FormValues = Record<string, string>

export interface Field {
  name: string
  label: string
  in: 'path' | 'query' | 'body' | 'header'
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
  /** Why the gateway does not route this endpoint. When set, it is always sent straight to its service. */
  directOnly?: string
  /** The body is signed: it is written on one line and shown before sending, so a signature can be computed over it. */
  signedBody?: boolean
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
const moneyAmount = (value: string): string | null =>
  positiveAmount(value) ?? (/^\d{1,13}(\.\d{1,2})?$/.test(value) ? null : 'Use at most 13 digits before the decimal point and 2 after it.')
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
  name: 'amount', label: 'Amount', in: 'query', kind: 'amount', required: true, validate: moneyAmount,
}
const operationId: Field = {
  name: 'operationId', label: 'Operation ID', in: 'query', kind: 'text', required: false,
  validate: (value) => (value.length <= 100 ? null : 'Use at most 100 characters.'),
  hint: 'Repeating a request with the same ID changes the balance only once. If empty, the server generates one.',
}
const internalOnly = 'This is an internal step of a transfer, so the gateway does not route it.'
const bodyAmount: Field = {
  name: 'amount', label: 'Amount', in: 'body', kind: 'amount', required: true, validate: moneyAmount,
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
    notes: ['An email that is already in use is refused with 409 DUPLICATE_EMAIL.'],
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
    summary: 'Sets the account status to BLOCKED, so it can no longer send transfers or be chosen as a receiver.', returns: '200 with plain text', accept: 'text', fields: [accountPath],
    confirm: 'I understand this API has no unblock endpoint.',
  },
  {
    id: 'deduct', service: 'account', method: 'PUT', path: '/api/v1/accounts/{accountNumber}/deduct', title: 'Deduct balance',
    summary: 'Internal step of a transfer: takes money from one account without recording a transaction.', returns: '200 with plain text', accept: 'text',
    fields: [accountPath, amountQuery, operationId], directOnly: internalOnly,
    notes: [
      'The account must be ACTIVE. The amount can be up to the full balance and must fit within the daily limit.',
      'Reusing an operation ID with a different account, type or amount is refused with 409 OPERATION_CONFLICT.',
    ],
  },
  {
    id: 'credit', service: 'account', method: 'PUT', path: '/api/v1/accounts/{accountNumber}/credit', title: 'Credit balance',
    summary: 'Internal step of a transfer: adds money to one account without recording a transaction.', returns: '200 with plain text', accept: 'text',
    fields: [accountPath, amountQuery, operationId], directOnly: internalOnly,
    notes: ['Reusing an operation ID with a different account, type or amount is refused with 409 OPERATION_CONFLICT.'],
  },
  {
    id: 'transfer', service: 'transaction', method: 'POST', path: '/api/v1/transactions/transfer', title: 'Start transfer',
    summary: 'Saves the transfer, debits the sender and asks for a fraud check over Kafka.', returns: '201 with the transaction, or 202 if the debit is not confirmed yet', accept: 'json',
    fields: [
      { name: 'senderAccountNumber', label: 'Sender account number', in: 'body', kind: 'text', required: true, warn: twelveDigits, suggest: 'account' },
      { name: 'receiverAccountNumber', label: 'Receiver account number', in: 'body', kind: 'text', required: true, warn: twelveDigits, suggest: 'account' },
      bodyAmount,
      { name: 'description', label: 'Description', in: 'body', kind: 'text', required: false },
    ],
    notes: [
      'The receiver must exist, be ACTIVE and differ from the sender.',
      'If the debit is refused, the transfer is saved as FAILED and the error includes its transactionId.',
    ],
    successNote: 'The transfer was accepted, not completed. PROCESSING means the sender has been debited. PENDING means the debit is not confirmed yet and is being retried, so do not send the transfer again. Get the transaction to follow its status.',
  },
  {
    id: 'get-transaction', service: 'transaction', method: 'GET', path: '/api/v1/transactions/{transactionId}', title: 'Get transaction',
    summary: 'Reads the current status of one transfer.', returns: '200 with the transaction', accept: 'json', fields: [transactionPath],
    notes: ['FLAGGED with refundPending true means the refund is still being retried. The sender has been refunded only once refundedAt is set.'],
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
    notes: [
      'The OTP is in the notification service’s log and is valid for 5 minutes.',
      'There is one attempt. A wrong OTP marks the transfer FLAGGED, starts a refund and blocks the sender’s account.',
      'An expired OTP also marks it FLAGGED and starts a refund, but does not block the account.',
      'An OTP that is not 6 digits is refused with 400 and does not use the attempt. A transfer that is not waiting for an OTP is refused with 409 INVALID_STATE.',
    ],
    confirm: 'I understand that a wrong OTP blocks the sender.',
    successNote: 'Check the status field: 200 is also returned when the OTP was wrong or expired and the transfer was FLAGGED. If refundPending is true, the refund has not happened yet.',
  },
  {
    id: 'create-order', service: 'payment', method: 'POST', path: '/api/v1/payments/create-order', title: 'Create payment order',
    summary: 'Creates an order at Razorpay and stores it with status CREATED.', returns: '201 with the order', accept: 'json',
    fields: [
      { name: 'accountNumber', label: 'Account number', in: 'body', kind: 'text', required: true, warn: twelveDigits, suggest: 'account' },
      { ...bodyAmount, hint: 'In rupees.' },
      { name: 'description', label: 'Description', in: 'body', kind: 'text', required: false },
    ],
    notes: ['This makes the backend call the real Razorpay API with its own configured keys. The console never needs them.', 'Without keys it answers 503 PAYMENT_NOT_CONFIGURED. If Razorpay fails, it answers 502 PAYMENT_PROVIDER_ERROR.', 'There is no endpoint to read a payment back.'],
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
      { name: 'paymentId', label: 'Razorpay payment ID', in: 'body', kind: 'text', required: true, hint: 'Any made-up value such as pay_test_1.' },
      { ...bodyAmount, hint: 'In rupees; sent as whole paise with currency INR. For payment.captured it must equal the order’s amount.' },
      {
        name: 'X-Razorpay-Signature', label: 'Signature', in: 'header', kind: 'text', required: false,
        hint: 'HMAC-SHA256 of the exact body shown below, in hex, computed outside this console. Never enter the webhook secret here.',
        validate: (value) => (/^[\x21-\x7e]+$/.test(value) ? null : 'Use plain characters without spaces.'),
        warn: (value) => (/^[0-9a-f]{64}$/.test(value) ? null : 'A signature is 64 lower-case hex digits. If this is the webhook secret, remove it.'),
      },
    ],
    buildBody: (values) => ({
      event: values.event ?? '',
      payload: { payment: { entity: { id: values.paymentId ?? '', order_id: values.orderId ?? '', amount: new RawNumber(toPaise(values.amount ?? '') ?? ''), currency: 'INR' } } },
    }),
    signedBody: true,
    notes: [
      'Without a signature the call works only when payment-service runs with RAZORPAY_ALLOW_UNSIGNED_WEBHOOKS=true and has no webhook secret. A configured secret is always enforced.',
      '401 INVALID_SIGNATURE: the signature is missing or wrong. 503 WEBHOOK_NOT_CONFIGURED: there is no secret and unsigned calls are not allowed.',
      '404 ORDER_NOT_FOUND: no stored order has this ID. 422 AMOUNT_MISMATCH: the amount or currency differs from the order. 400: the body is malformed.',
    ],
    confirm: 'I understand this changes the stored payment status although no real money moves.',
    successNote: 'The event was accepted for a stored order. A repeated event, or a failure for an order that is already COMPLETED, is also accepted but changes nothing.',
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
