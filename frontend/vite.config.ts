import react from '@vitejs/plugin-react'
import { loadEnv } from 'vite'
import { defineConfig } from 'vitest/config'
import { devProxy, resolveTargets } from './dev/proxy'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, import.meta.dirname, ['GATEWAY_', 'ACCOUNT_', 'TRANSACTION_', 'PAYMENT_', 'FRAUD_', 'NOTIFICATION_', 'CONSOLE_'])
  const listen = {
    host: env.CONSOLE_HOST || '127.0.0.1',
    port: Number(env.CONSOLE_PORT || 5173),
    strictPort: true,
  }
  return {
    plugins: [react(), devProxy(resolveTargets(env))],
    server: listen,
    preview: listen,
    test: {
      environment: 'happy-dom',
      include: ['src/**/*.test.{ts,tsx}', 'dev/**/*.test.ts'],
      restoreMocks: true,
      unstubGlobals: true,
    },
  }
})
