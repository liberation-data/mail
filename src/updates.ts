/*
 * New versions of the desktop app (electron/updates.cjs), as the page knows them: null in a browser tab, and where the
 * app looks for none (from source).
 */
import { useSyncExternalStore } from 'react'

export interface Update {
  readonly version: string
  /** Downloaded and installed on a restart (a Mac, Windows), a command to copy (an rpm or a deb), or a link. */
  readonly how: 'restart' | 'command' | 'download'
  readonly command: string | null
  readonly download: string
  /** The release's page: what is new. */
  readonly page: string
  /** With `restart`: 'stuck' when the version, downloaded, couldn't be installed. */
  readonly stage: 'downloading' | 'failed' | 'ready' | 'restarting' | 'stuck' | null
  readonly percent: number | null
}

export interface UpdatesState {
  /** This Mail's. */
  readonly version: string
  readonly automatic: boolean
  /** A check the person asked for is under way. */
  readonly checking: boolean
  readonly checkedAt: number | null
  readonly error: 'unreachable' | null
  readonly update: Update | null
  /**
   * Mail quit to install this version, and started again still older (#715): the update failed. Said once, with its
   * release page, from where it can be downloaded.
   */
  readonly notUpdated: { readonly version: string; readonly page: string } | null
  /** Whether to say so in Mail's window: not once it is put away. */
  readonly announce: boolean
}

export interface NativeUpdates {
  readonly state: () => UpdatesState
  readonly onState: (listener: (state: UpdatesState) => void) => () => void
  readonly check: () => void
  readonly setAutomatic: (on: boolean) => void
  readonly putAway: () => void
  readonly restart: () => void
}

export const nativeUpdates = (): NativeUpdates | null => (globalThis as { mailNative?: { updates?: NativeUpdates | null } }).mailNative?.updates ?? null

/** What the app last said: kept, as each state() crossing from the app is a new object, which React would draw for ever. */
let known: UpdatesState | null = null
const current = (): UpdatesState | null => (known ??= nativeUpdates()?.state() ?? null)

function watch(draw: () => void): () => void {
  // What changed while nothing here was drawn.
  known = null
  const off = nativeUpdates()?.onState(state => {
    known = state
    draw()
  })
  return () => {
    off?.()
    known = null
  }
}

export const useUpdates = (): UpdatesState | null => useSyncExternalStore(watch, current)
