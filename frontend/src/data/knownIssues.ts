export interface KnownIssue {
  id: string
  area: 'Transfer' | 'OTP' | 'Accounts' | 'Payments' | 'Setup'
  title: string
  effect: string
  cause: string
}

/**
 * Backend defects found by reading the source, not by running it.
 * Delete an entry once the backend is fixed: every link to it in the console disappears with it.
 */
export const KNOWN_ISSUES: readonly KnownIssue[] = [
  { id: 'D1', area: 'Transfer', title: 'Transfers stay PROCESSING', effect: 'The sender is debited, but the transfer never completes and the receiver is not credited.', cause: 'The fraud service method that should consume transaction.initiated has no @KafkaListener, so the fraud check never starts.' },
  { id: 'D2', area: 'Transfer', title: 'Fraud check cannot read the transfer event', effect: 'Even with D1 fixed, the check fails and the transfer stays PROCESSING.', cause: 'It reads accountNumber although the event has senderAccountNumber, casts a numeric amount to text, and calls the account service on port 8001 instead of 8081.' },
  { id: 'D3', area: 'Transfer', title: 'Receiver is not credited after completion', effect: 'A transfer can be COMPLETED while the receiver’s balance is unchanged.', cause: 'The account service reads receiverAccount although the event has receiverAccountNumber, and casts a numeric amount to text. The error is only logged.' },
  { id: 'D11', area: 'Transfer', title: 'A repeated clean result completes a transfer twice', effect: 'The receiver could be credited more than once.', cause: 'The status guard in processCleanResult is inverted and does not return.' },
  { id: 'D15', area: 'Transfer', title: 'Receiver is not checked, and the steps are not atomic', effect: 'Money can be sent to an account that does not exist. A failure after the debit leaves the sender short with no transfer recorded.', cause: 'transfer does not look up the receiver, and the debit, database write and Kafka message are separate steps.' },
  { id: 'D4', area: 'OTP', title: 'OTP verification always fails', effect: 'The verify endpoint returns 500, so a transfer waiting for an OTP cannot finish.', cause: 'The URL template says {transactionIdr} but the method parameter is transactionId.' },
  { id: 'D5', area: 'OTP', title: 'The OTP is never shown', effect: 'The notification log does not contain the OTP. It can only be read from Redis, under the key verification:otp followed directly by the transaction ID, for 5 minutes.', cause: 'NotificationService calls String.format without its arguments, which throws.' },
  { id: 'D8', area: 'OTP', title: 'Verifying the wrong transfer refunds it', effect: 'Once D4 is fixed, verifying a transfer that is not waiting for an OTP refunds the sender, even if it had completed.', cause: 'verifyOTP does not check the transfer status before treating a missing OTP as expired.' },
  { id: 'D16', area: 'OTP', title: 'Balance rule uses the balance after the debit', effect: 'The 90% rule can ask for an OTP on transfers of roughly half the original balance or more. The daily limit is stored but never enforced.', cause: 'The fraud check reads the balance after the transfer has already been deducted.' },
  { id: 'D13', area: 'Accounts', title: 'No authentication, and amounts are not checked', effect: 'Anyone who can reach the service can change balances. A negative deduct adds money.', cause: 'deduct and credit accept any amount, and no endpoint requires a login.' },
  { id: 'D14', area: 'Accounts', title: 'Simultaneous balance changes can be lost', effect: 'Two changes to one account at the same time may leave only one applied.', cause: 'Balances are read, changed and written back without a lock or version check.' },
  { id: 'D17', area: 'Accounts', title: 'Every business error is a generic 500', effect: 'Not found, duplicate email, insufficient balance and blocked account look the same in the response.', cause: 'There is no exception handler. The reason is only in the service log.' },
  { id: 'D7', area: 'Payments', title: 'Order creation is expected to fail', effect: 'Razorpay is expected to reject the order. This has not been tested against Razorpay.', cause: 'The service sends the currency as USD/INR, which is not a valid currency code, while its response would say INR.' },
  { id: 'D6', area: 'Payments', title: 'Payment notifications are not delivered', effect: 'Nothing appears in the notification log after a payment event.', cause: 'The payment service publishes to Payment.completed and Payment.failed; the notification service listens to payment.completed and payment.failed.' },
  { id: 'D12', area: 'Payments', title: 'Webhook signature is not checked', effect: 'Anyone who can reach the service can mark an order as paid.', cause: 'A webhook secret is configured but never used.' },
  { id: 'D10', area: 'Setup', title: 'Database user is not created', effect: 'Account, transaction and payment services cannot connect to a fresh docker-compose database.', cause: 'The services log in as fds_app, but docker-compose only creates the MySQL root user.' },
]

export const findIssue = (id: string): KnownIssue | undefined => KNOWN_ISSUES.find((issue) => issue.id === id)
