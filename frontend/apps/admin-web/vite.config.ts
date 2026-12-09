import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

function manualChunks(id: string): string | undefined {
  const normalized = id.replace(/\\/g, '/')
  const marker = '/node_modules/'
  const idx = normalized.lastIndexOf(marker)
  if (idx === -1) {
    return undefined
  }
  const pkgPath = normalized.slice(idx + marker.length)
  if (pkgPath.startsWith('@phosphor-icons/')) {
    return 'vendor-icons'
  }
  if (
    pkgPath.startsWith('vue/') ||
    pkgPath.startsWith('@vue/') ||
    pkgPath.startsWith('vue-router/') ||
    pkgPath.startsWith('pinia/') ||
    pkgPath.startsWith('vue-demi/')
  ) {
    return 'vendor-vue'
  }
  if (
    pkgPath.startsWith('element-plus/') ||
    pkgPath.startsWith('@element-plus/') ||
    pkgPath.startsWith('@popperjs/') ||
    pkgPath.startsWith('@vueuse/') ||
    pkgPath.startsWith('lodash-es/') ||
    pkgPath.startsWith('lodash-unified/') ||
    pkgPath.startsWith('dayjs/') ||
    pkgPath.startsWith('async-validator/') ||
    pkgPath.startsWith('@ctrl/') ||
    pkgPath.startsWith('normalize-wheel-es/') ||
    pkgPath.startsWith('memoize-one/') ||
    pkgPath.startsWith('escape-html/')
  ) {
    return 'vendor-element-plus'
  }
  return 'vendor-misc'
}

export default defineConfig({
  plugins: [vue()],
  server: { host: '0.0.0.0' },
  build: {
    chunkSizeWarningLimit: 900,
    rollupOptions: {
      output: {
        manualChunks
      }
    }
  },
  test: { environment: 'jsdom' }
})
