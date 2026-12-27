export type ServiceId = 'gateway' | 'account' | 'transaction' | 'payment' | 'fraud' | 'notification'
export type ApiServiceId = 'account' | 'transaction' | 'payment'
export type Route = 'gateway' | 'direct'
export type Targets = Record<ServiceId, string>

export interface ServiceInfo {
  id: ServiceId
  name: string
  role: string
  gatewayPath: string | null
  gatewayNote?: string
  api: string
}

export const SERVICES: ServiceInfo[] = [
  { id: 'gateway', name: 'API gateway', role: 'Routes and rate-limits account, transaction and payment calls.', gatewayPath: null, api: 'No endpoints of its own' },
  { id: 'account', name: 'Account service', role: 'Accounts and balances.', gatewayPath: '/api/v1/accounts/**', gatewayNote: 'Except deduct and credit', api: '6 endpoints' },
  { id: 'transaction', name: 'Transaction service', role: 'Transfers, their status and OTP verification.', gatewayPath: '/api/v1/transactions/**', api: '4 endpoints' },
  { id: 'payment', name: 'Payment service', role: 'Razorpay orders and the payment webhook.', gatewayPath: '/api/v1/payments/**', api: '2 endpoints' },
  { id: 'fraud', name: 'Fraud detection service', role: 'Kafka consumer that decides whether a transfer needs an OTP.', gatewayPath: null, api: 'No REST API' },
  { id: 'notification', name: 'Notification service', role: 'Kafka consumer that writes notifications to its log.', gatewayPath: null, api: 'No REST API' },
]

export const serviceName = (id: ServiceId): string => SERVICES.find((service) => service.id === id)?.name ?? id
