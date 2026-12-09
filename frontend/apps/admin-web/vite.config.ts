import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  server: { host: '0.0.0.0' },
  build: { manifest: true },
  test: { environment: 'jsdom', server: { deps: { inline: ['element-plus'] } } }
})
