#!/usr/bin/env node
// electron-updater in one file, electron/electron-updater.bundle.cjs, for updater.cjs to load: the packaged app carries
// no node_modules. Only what Mail uses of it, for a Mac and Windows, with the licence of each package in it at the top.
// Part of npm run build:electron. On Linux, where Mail installs nothing, it makes none and takes away an earlier one, so
// the Linux packages have none (each platform's are built on it); --any-system makes it there too, for package:win.
import { readFileSync, readdirSync, rmSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { build } from 'vite'

const root = join(import.meta.dirname, '..')
const out = 'electron-updater.bundle.cjs'
const entry = '\0updater'

if (process.platform === 'linux' && !process.argv.includes('--any-system')) {
  rmSync(join(root, 'electron', out), { force: true })
  console.log('electron-updater is left out on Linux')
  process.exit(0)
}

/** The packages whose code went in, each with its licence file's text. */
function licences(modules) {
  const dirs = new Set(modules.map(id => /^(.*[\\/]node_modules[\\/](?:@[^\\/]+[\\/])?[^\\/]+)[\\/]/.exec(id)?.[1]).filter(Boolean))
  return [...dirs].sort().map(dir => {
    const { name, version, license, author } = JSON.parse(readFileSync(join(dir, 'package.json'), 'utf8'))
    const file = readdirSync(dir).find(f => /^licen[cs]e/i.test(f))
    const text = file ? readFileSync(join(dir, file), 'utf8').trim() : `By ${author?.name ?? author}. Licence: ${license} (the package carries no licence file)`
    return `${name} ${version} (${license})\n\n${text}`
  })
}

const result = await build({
  root,
  configFile: false,
  logLevel: 'warn',
  plugins: [
    {
      name: 'mail-updater',
      resolveId: id => (id === entry ? id : null),
      load: id => (id === entry ? "export { MacUpdater } from 'electron-updater/out/MacUpdater.js'\nexport { NsisUpdater } from 'electron-updater/out/NsisUpdater.js'\n" : null),
      generateBundle(_, files) {
        const chunk = files[out]
        const packages = licences(chunk.moduleIds)
        if (packages.length < 5) this.error('The packages in the bundle could not be named')
        chunk.code = `/*!\n${`electron-updater and what it uses, bundled by electron/bundle-updater.mjs.\n\n${packages.join(`\n\n${'-'.repeat(80)}\n\n`)}`.replaceAll('*/', '* /')}\n*/\n${chunk.code}`
      },
    },
  ],
  ssr: { noExternal: true },
  build: {
    ssr: true,
    target: 'node24',
    outDir: 'electron',
    emptyOutDir: false,
    copyPublicDir: false,
    minify: true,
    rolldownOptions: { input: entry, external: ['electron'], output: { format: 'cjs', entryFileNames: out, codeSplitting: false } },
  },
})
if (!result) throw new Error('No bundle')
console.log(`electron/${out}: ${Math.round(statSync(join(root, 'electron', out)).size / 1024)} KB`)
