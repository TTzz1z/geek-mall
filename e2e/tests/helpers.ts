import { mkdirSync } from 'node:fs'
import { join } from 'node:path'

export const SCREENSHOT_DIR =
  process.env.E2E_SCREENSHOT_DIR || 'D:\\Temp\\Codex\\geekmall-upgrade-20261208\\batch-10\\playwright'

export function screenshotPath(filename: string): string {
  mkdirSync(SCREENSHOT_DIR, { recursive: true })
  return join(SCREENSHOT_DIR, filename)
}

export function uniqueUsername(prefix: string): string {
  const rand = Math.random().toString(36).slice(2, 6)
  return `${prefix}_${Date.now().toString(36)}_${rand}`.slice(0, 28)
}
