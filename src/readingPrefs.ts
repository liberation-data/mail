import { useSyncExternalStore } from 'react'

/**
 * How a conversation is laid out, kept on this computer with the window's other choices (pane sizes). Newest first is
 * the default: the message you came for sits under the subject with nothing to scroll; oldest first reads like a
 * conversation, and opens scrolled to what is new.
 */
const KEY = 'mail.newestFirst'
const listeners = new Set<() => void>()

function stored(): boolean {
  try {
    return localStorage.getItem(KEY) !== '0'
  } catch {
    return true
  }
}

export function newestFirst(): boolean {
  return stored()
}

export function setNewestFirst(on: boolean): void {
  try {
    localStorage.setItem(KEY, on ? '1' : '0')
  } catch {
    // Storage refused (a private window): the choice lasts until the page closes.
  }
  for (const l of listeners) l()
}

export function useNewestFirst(): boolean {
  return useSyncExternalStore(
    l => {
      listeners.add(l)
      return () => listeners.delete(l)
    },
    stored,
    () => true,
  )
}

/** A conversation's messages in the order the reader shows them: newest first, or as written. */
export function inReadingOrder<T>(messages: readonly T[], newest: boolean): readonly T[] {
  return newest ? [...messages].reverse() : messages
}

/**
 * Settings › Privacy › Load pictures from the web, in every message, as Apple Mail's "Load remote content": off by
 * default, as a sender can tell when a picture of theirs is fetched. Kept on this computer.
 */
const IMAGES_KEY = 'mail.loadImages'
const imagesListeners = new Set<() => void>()

function imagesStored(): boolean {
  try {
    return localStorage.getItem(IMAGES_KEY) === '1'
  } catch {
    return false
  }
}

export function setLoadImages(on: boolean): void {
  try {
    localStorage.setItem(IMAGES_KEY, on ? '1' : '0')
  } catch {
    // Storage refused: the choice lasts until the page closes.
  }
  for (const l of imagesListeners) l()
}

export function useLoadImages(): boolean {
  return useSyncExternalStore(
    l => {
      imagesListeners.add(l)
      return () => imagesListeners.delete(l)
    },
    imagesStored,
    () => false,
  )
}
