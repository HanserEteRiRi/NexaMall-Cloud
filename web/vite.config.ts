import { createRequire } from 'node:module'
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

const { gatewayOrigin }: { gatewayOrigin: string } = createRequire(import.meta.url)('./scripts/ports.mjs')

export default defineConfig({
  define: { 'import.meta.env.VITE_GATEWAY_ORIGIN': JSON.stringify(gatewayOrigin) },
  plugins: [vue(), {
    name: 'pc-gateway-origin',
    apply: (config, env) => env.command === 'build' && config.base !== '/account/',
    generateBundle() {
      this.emitFile({ type: 'asset', fileName: '.gateway-origin', source: gatewayOrigin })
    },
  }],
  build: { target: 'es2022', sourcemap: false },
})
