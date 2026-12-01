import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 개발: npm run dev → http://localhost:5173, /api는 백엔드(8080)로 전달.
// 운영: npm run build 결과(dist)를 백엔드 static 리소스로 넣어 같은 출처에서 제공한다 (CSP default-src 'self').
export default defineConfig({
  plugins: [vue()],
  server: {
    proxy: {
      '/api': 'http://127.0.0.1:8080',
      '/actuator': 'http://127.0.0.1:8080',
    },
  },
  build: {
    outDir: 'dist',
    chunkSizeWarningLimit: 800,
  },
})
