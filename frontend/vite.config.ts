/// <reference types="vitest/config" />
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// https://vite.dev/config/
export default defineConfig({
  plugins: [react()],
  server: {
    // contracts/ (repo root) holds files shared with the backend and AI service; a test reads it.
    fs: { allow: ['..'] },
  },
  test: {
    environment: 'jsdom',
    include: ['src/**/*.{test,spec}.{ts,tsx}'], // e2e/ belongs to Playwright
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
    css: false,
  },
})
