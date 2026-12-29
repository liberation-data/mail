// Whether a script was the one node was started with, for its "run as a command" part (#717):
//   if (runDirectly(import.meta)) { ... }
// node gives a module's own path with links followed, and process.argv[1] as it was typed, so a plain comparison is
// false through a link (a linked checkout, a linked script or folder) and the script quietly does nothing, exiting 0.
// Both sides are resolved here. Not packaged: the app's own files are .cjs.
import { realpathSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

const resolved = path => {
  try {
    return realpathSync(path)
  } catch {
    return null
  }
}

/** True when `meta` (a module's import.meta) is the script node was started with; false when node was started with none. */
export function runDirectly(meta, argv = process.argv) {
  if (!argv[1]) return false
  const self = resolved(meta.filename ?? fileURLToPath(meta.url))
  return self !== null && self === resolved(argv[1])
}
