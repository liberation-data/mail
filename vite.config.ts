/// <reference types="vitest/config" />
import { execFileSync } from 'node:child_process'
import { existsSync, readFileSync } from 'node:fs'
import react from '@vitejs/plugin-react'
import { loadEnv } from 'vite'
import { defineConfig } from 'vitest/config'
import { colorSchemeScript } from '@liberation-data/desk'
// The changes the page may ask of the service, the same as in the desktop app.
import protocol from './electron/app-protocol.cjs'

/** The commit this is built from and its day, for a Mail run from source to say (src/version.ts); null without git. */
export function commit(dir = new URL('.', import.meta.url)): { hash: string; date: string } | null {
  // The source as a zip, perhaps unpacked inside another repository, whose commit git would give.
  if (!existsSync(new URL('.git', dir))) return null
  try {
    // No signature, which git's log.showSignature prints before the commit.
    const [hash, date] = execFileSync('git', ['log', '-1', '--no-show-signature', '--format=%h %cs'], { cwd: dir, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim().split(' ')
    return hash && date ? { hash, date } : null
  } catch {
    return null // no git, or no commit it can read
  }
}

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, '.', 'MAIL_')
  // The version a packaged Mail shows: package.json's, which a release build sets from its tag (.github/workflows/release.yml).
  const { version } = JSON.parse(readFileSync(new URL('./package.json', import.meta.url), 'utf8')) as { version: string }
  return {
    define: { __MAIL_VERSION__: JSON.stringify(version), __MAIL_COMMIT__: JSON.stringify(commit()) },
    plugins: [
      react(),
      {
        // The remembered scheme on the page before it paints, so a dark desk never flashes light.
        name: 'mail-color-scheme',
        transformIndexHtml: () => [{ tag: 'script', children: colorSchemeScript('system'), injectTo: 'head-prepend' }],
      },
    ],
    test: {
      // One temp folder for the run, removed when it ends, a killed run's by the next (#305): electron/test-temp.mjs.
      globalSetup: ['./electron/test-temp.mjs'],
      // No test connects to another computer (#323).
      setupFiles: ['./test/thisComputerOnly.cjs', './test/patience.ts', './test/firstLookSeen.ts'],
      // A busy computer takes many times as long, and a test's first import of the app counts too: only one that never ends is to fail.
      testTimeout: 30_000,
      // A beforeEach draws the page and waits for it too.
      hookTimeout: 30_000,
    },
    build: {
      // Mail's page, and the desktop app's splash while the Mail service starts (start.tsx, #51, #57).
      rolldownOptions: { input: { main: 'index.html', start: 'start.html' } },
    },
    server: {
      port: 5199,
      strictPort: true,
      // The Mail service (service/), for VITE_MAIL_SOURCE=service: see src/source.ts. The desktop app's dev mode
      // (npm run electron:dev) runs its own Vite, pointed at the service it started (MAIL_SERVICE_URL).
      proxy: {
        '/api': {
          target: env.MAIL_SERVICE_URL || 'http://127.0.0.1:5198',
          changeOrigin: true,
          // A change the page may ask (a send, naming or signing out of an account: pageWrite) carries the app's secret
          // (MAIL_SERVICE_SECRET, from npm run electron:dev), and only one from this page: another site's page that
          // asks here has another Origin and goes on without it, so is refused.
          configure: proxy => {
            proxy.on('proxyReq', (proxyReq, req) => {
              const own = (() => {
                try {
                  return new URL(req.headers.origin ?? '').host === req.headers.host
                } catch {
                  return false // no Origin, or "null" from a sandboxed page
                }
              })()
              const pathname = (req.url ?? '').split('?')[0] ?? ''
              if (env.MAIL_SERVICE_SECRET && protocol.pageWrite(req.method ?? '', pathname) && own) {
                proxyReq.setHeader('X-Mail-Secret', env.MAIL_SERVICE_SECRET)
              } else {
                proxyReq.removeHeader('X-Mail-Secret')
              }
            })
          },
        },
      },
    },
  }
})
