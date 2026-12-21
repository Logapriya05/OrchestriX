import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'

// The dev server forwards /api to the Spring Boot backend, so the browser sees one
// origin and the backend needs no CORS configuration for local development.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api': process.env.ORCHESTRIX_API_URL ?? 'http://localhost:8080',
    },
  },
})
