import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@geek-mall/business-enums': fileURLToPath(new URL('../../packages/business-enums/src/index.ts', import.meta.url)),
      '@geek-mall/shared-icons': fileURLToPath(new URL('../../packages/shared-icons/src/index.ts', import.meta.url)),
      '@geek-mall/shared-utils': fileURLToPath(new URL('../../packages/shared-utils/src/index.ts', import.meta.url))
    }
  },
  server: { host: '0.0.0.0' },
  test: { environment: 'jsdom' },
  build: { sourcemap: true }
})
