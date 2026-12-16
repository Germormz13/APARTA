import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [react()],
  server: {
    host: '127.0.0.1',
    strictPort: true,
    proxy: {
      '/api': process.env.APARTA_API_DEV_ORIGIN || 'http://127.0.0.1:8080',
    },
  },
})
