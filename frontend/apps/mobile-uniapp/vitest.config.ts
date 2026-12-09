import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

const UNI_CUSTOM_ELEMENTS = new Set([
  'view',
  'text',
  'image',
  'scroll-view',
  'picker',
  'checkbox',
  'radio',
  'switch',
  'navigator'
])

export default defineConfig({
  plugins: [
    vue({
      template: {
        compilerOptions: {
          isCustomElement: (tag) => UNI_CUSTOM_ELEMENTS.has(tag)
        }
      }
    })
  ],
  test: {
    environment: 'jsdom'
  }
})
