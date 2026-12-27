export interface Limitation {
  id: string
  title: string
  detail: string
}

/** Behaviour that is still true of the backend. Delete an entry when it stops being true. */
export const LIMITATIONS: readonly Limitation[] = [
  { id: 'no-login', title: 'No user login or ownership checks', detail: 'Anyone who can reach the backend can read any account, send money from it or block it. Keep every service on a private network.' },
  { id: 'log-only', title: 'Notifications are only logged', detail: 'No email or SMS is sent. OTPs and other messages appear in the notification service’s log.' },
  { id: 'double-submit', title: 'Sending a transfer twice makes two transfers', detail: 'There is no duplicate check on the transfer request. If the outcome is unknown, look at the sent transfers before trying again.' },
  { id: 'payment-balance', title: 'A paid order does not add money to an account', detail: 'The payment status changes and an alert is logged, but no account is credited.' },
  { id: 'sent-only', title: 'Transfer history lists sent transfers only', detail: 'An account that has only received money has an empty list. Its balance still shows the credit.' },
  { id: 'late-credit', title: 'COMPLETED comes shortly before the receiver is credited', detail: 'The credit is a separate step that runs after the status changes. It is retried if it fails, and a retry cannot credit twice.' },
  { id: 'old-credentials', title: 'Credentials in old Git history must be rotated', detail: 'Earlier commits contain a database password and Razorpay keys. Removing them from the current files does not make them safe, so replace them at the source.' },
]
