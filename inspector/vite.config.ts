import type { ClientRequest, IncomingMessage } from 'node:http'
import { defineConfig } from 'vite'

const target = process.env.INSPECTOR_TARGET || 'http://127.0.0.1:13003'
const server = {
  host: '127.0.0.1',
  port: 5173,
  strictPort: true,
  cors: false,
} as const

function forwardLocalOrigin(out: ClientRequest, req: IncomingMessage) {
  const { host, origin } = req.headers
  if ((host === 'localhost:5173' || host === '127.0.0.1:5173') && origin === 'http://' + host) {
    out.setHeader('Origin', target)
  }
}

export default defineConfig({
  base: './',
  plugins: [
    {
      name: 'local-ui-fonts',
      enforce: 'pre',
      transform(css, id) {
        if (id.endsWith('/fluent-winui-theme/dist/base.css')) {
          return css.replace(/@font-face\{[^}]*https?:[^}]*\}/g, '')
        }
      },
    },
  ],
  build: {
    license: { fileName: 'assets/licenses.txt' },
    rolldownOptions: {
      onLog(level, log, forward) {
        if (log.code === 'MODULE_LEVEL_DIRECTIVE' && log.message.includes('use client')) return
        forward(level, log)
      },
    },
  },
  server: {
    ...server,
    proxy: {
      '/api': {
        target,
        changeOrigin: true,
        ws: true,
        configure(proxy) {
          proxy.on('proxyReq', forwardLocalOrigin)
          proxy.on('proxyReqWs', forwardLocalOrigin)
        },
      },
    },
  },
})
