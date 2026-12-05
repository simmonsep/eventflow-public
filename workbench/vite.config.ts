import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// The build lands in the Spring Boot static directory, so one process serves the API and the
// workbench. Build output is not committed: it is a build artefact, and the runbook builds it.
export default defineConfig({
  plugins: [react()],
  build: {
    outDir: '../src/main/resources/static',
    emptyOutDir: true,
  },
  server: {
    proxy: {
      '/api': 'http://127.0.0.1:3180',
    },
  },
})
