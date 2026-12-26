# Banking API console

A local developer console for the banking backend in this repository. It has a form for each of the 12 REST
endpoints, service health checks, a guided transfer, and a list of known backend issues.

Development use only. The backend has no authentication, so keep the console on loopback.

## Install and run

Requires Node 20.18 or later in the 20.x line, or 22 and above.

```sh
npm ci
npm run dev        # http://127.0.0.1:5173
```

| Command | What it does |
| --- | --- |
| `npm run typecheck` | Strict TypeScript check |
| `npm test` | Unit and component tests; needs no backend |
| `npm run build` | Type check, then production build into `dist/` |
| `npm run preview` | Serves `dist/` with the same proxy, on the same port |

## Configuration

Defaults match the backend's ports. To change them, copy `.env.example` to `.env` and restart Vite. Shell
variables with the same names take priority.

| Variable | Default |
| --- | --- |
| `GATEWAY_URL` | `http://localhost:8080` |
| `ACCOUNT_URL` | `http://localhost:8081` |
| `TRANSACTION_URL` | `http://localhost:8082` |
| `PAYMENT_URL` | `http://localhost:8083` |
| `FRAUD_URL` | `http://localhost:8084` |
| `NOTIFICATION_URL` | `http://localhost:8085` |
| `CONSOLE_HOST` | `127.0.0.1` |
| `CONSOLE_PORT` | `5173` |

No secrets are needed. Never put the Razorpay secret here.

## Why there is a proxy

The account and transaction services do not allow browser requests from another origin. The page therefore calls
`/proxy/<service>/...` on its own origin, and Vite forwards the call. The console shows the real target URL.

- If the proxy cannot reach a service it replies 502 with an `x-dev-proxy-error` header, which the console shows
  as "unreachable". A 502 without that header came from the backend.
- The proxy only exists in `npm run dev` and `npm run preview`. Hosting `dist/` elsewhere will not work.
- It removes `Origin`, `Referer` and `Cookie`, and refuses requests made by other websites.

## Where things are

- `src/data/endpoints.ts`: endpoint catalogue used by the forms, the guided transfer and the tests
- `src/data/knownIssues.ts`: known issues; delete an entry when the backend is fixed and its links disappear
- `src/lib/workflow.ts`: guided transfer logic and the wording of its results
- `dev/proxy.ts`: proxy rules

Tests use a stubbed `fetch`. They check the console, not the backend.
