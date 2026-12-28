import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

const apiTarget = process.env.TRIPMIND_API_TARGET ?? 'http://127.0.0.1:8080';
const proxy = { '/api/': { target: apiTarget } };

// В браузер уходит только относительный путь. Vite не загружает .env из каталога проекта.
export default defineConfig({
  plugins: [react()],
  envDir: false,
  publicDir: false,
  server: { host: '127.0.0.1', strictPort: true, proxy },
  preview: { host: '127.0.0.1', strictPort: true, proxy },
});
