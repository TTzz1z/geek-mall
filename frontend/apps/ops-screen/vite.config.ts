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
  if (pkgPath.startsWith('zrender/')) {
    return 'vendor-zrender'
  }
  if (pkgPath.startsWith('echarts/')) {
    return 'vendor-echarts'
  }
  if (pkgPath.startsWith('@phosphor-icons/')) {
    return 'vendor-icons'
  }
  if (pkgPath.startsWith('@vue/') || pkgPath.startsWith('vue/')) {
    return 'vendor-vue'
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
