import { useEffect, useState, useSyncExternalStore } from 'react'
import type { MediaKind } from './others'
import { MEDIA_MOST, MEDIA_PAGE, mediaPage, mediaUrl, subscribeMail } from './source'
import type { MediaJson } from './source'

/**
 * Real mail's Media narrowed to a kind or words: what the window asks the service (`GET /api/media`) and when, kept
 * out of React so it can be tested. The window only tells it what happens (`set`, `close`, `mailSeen`,
 * `scrolledToEnd`) and shows `found()`. One request at a time; other words or leaving Media abort it, and its
 * answer is dropped.
 */
export interface MediaQuery {
  /** Media shows, narrowed to [kind] and [words]: asked a moment after typing stops (MEDIA_WAIT). The same again: nothing. */
  set(kind: MediaKind, words: string): void
  /** Media is left or no longer narrowed: nothing more is asked, and `found()` is null until `set` again. */
  close(): void
  /** Mail came or changed: asked again, for as many files as were found, once what is asking now has answered. */
  mailSeen(): void
  /** The grid was scrolled to its end: the next page, now or once what is asking now has answered (nothing if that is the next page). */
  scrolledToEnd(): void
  /** What the service found for the kind and words set, or null (not yet, or none set). */
  found(): MediaFound | null
  subscribe(listener: () => void): () => void
}

/** Media's search as the service last answered it: for which kind and words, the files found in order, and where the next page starts. */
export interface MediaFound {
  readonly kind: MediaKind
  readonly query: string
  readonly ids: readonly string[]
  readonly next: string | null
  /** The last page came back with fewer files than asked for, yet not the end: the service stopped reading. */
  readonly short: boolean
}

/** How long after the kind or words change they are asked for (ms): typing on doesn't ask on each key. */
export const MEDIA_WAIT = 180

/**
 * The service reads only so many files for a page, so a rare word's page can come back short (even empty) before
 * the end: then the next is asked for at once, as no scrolling would ask for it (the grid isn't full, or the person
 * is already at its end).
 */
export const mediaShort = (found: MediaFound | null): boolean =>
  found != null && found.next != null && (found.short || found.ids.length < MEDIA_PAGE)

/**
 * A first page, or the same search asked again ([was], as many files as it had, [limit]): scrolled past the most a
 * page holds, the files below the page stay, and the next page is the one after them, so the grid keeps its place.
 */
export function firstPage(kind: MediaKind, query: string, was: MediaFound | null, page: MediaJson, limit: number): MediaFound {
  let ids = page.files.map(f => f.id)
  let next = page.next
  if (was && was.ids.length > limit && next != null) {
    const at = was.ids.indexOf(ids.at(-1) ?? '')
    if (at >= 0) {
      ids = [...new Set([...ids, ...was.ids.slice(at + 1)])]
      next = was.next
    }
  }
  const short = next != null && next === page.next && page.files.length < limit
  return { kind, query, ids, next, short }
}

/** [found] with its next page after it, each file once. */
export const nextPage = (found: MediaFound, page: MediaJson): MediaFound => ({
  ...found,
  ids: [...new Set([...found.ids, ...page.files.map(f => f.id)])],
  next: page.next,
  short: page.next != null && page.files.length < MEDIA_PAGE,
})

export function createMediaQuery(fetcher: typeof fetch): MediaQuery {
  let target: { kind: MediaKind; query: string } | null = null
  // The last answer, kept while Media is left, so coming back to the same kind and words shows it at once.
  let last: MediaFound | null = null
  let shown: MediaFound | null = null
  let waiting: ReturnType<typeof setTimeout> | null = null
  let asking: AbortController | null = null
  // What is asking is the next page: a scroll to the end meanwhile is answered by it.
  let paging = false
  // Told while asking: what to ask for once it answers.
  let mailAfter = false
  let moreAfter = false
  const listeners = new Set<() => void>()

  const publish = () => {
    const now = target && last?.kind === target.kind && last.query === target.query ? last : null
    if (now === shown) return
    shown = now
    for (const l of listeners) l()
  }

  const stop = () => {
    if (waiting) clearTimeout(waiting)
    waiting = null
    asking?.abort()
    asking = null
    paging = false
    mailAfter = moreAfter = false
  }

  const ask = (request: (signal: AbortSignal) => Promise<MediaFound>) => {
    const abort = new AbortController()
    asking = abort
    paging = false
    request(abort.signal).then(
      found => {
        if (asking !== abort) return
        asking = null
        paging = false
        last = found
        publish()
        go()
      },
      e => {
        if (asking !== abort) return
        asking = null
        paging = false
        // Not asked again till more mail comes or the grid is scrolled: a service that's down isn't asked in a loop.
        mailAfter = moreAfter = false
        console.warn('Media search failed.', e)
      },
    )
  }

  const search = () => {
    const { kind, query } = target!
    const was = shown
    const limit = was ? Math.min(MEDIA_MOST, Math.max(MEDIA_PAGE, was.ids.length)) : MEDIA_PAGE
    ask(async signal => firstPage(kind, query, was, await mediaPage(fetcher, mediaUrl(kind, query, null, limit), signal), limit))
  }

  const more = (found: MediaFound) => {
    ask(async signal => nextPage(found, await mediaPage(fetcher, mediaUrl(found.kind, found.query, found.next), signal)))
    paging = true
  }

  /** What to ask next, when nothing is asking: a short page's next, then mail seen meanwhile, then a scroll's next page. */
  const go = () => {
    if (!target || asking || waiting) return
    if (!shown) {
      // The first answer failed: mail seen asks again.
      if (mailAfter) {
        mailAfter = false
        search()
      }
      return
    }
    if (mediaShort(shown)) return more(shown)
    if (mailAfter) {
      mailAfter = false
      return search()
    }
    if (moreAfter) {
      moreAfter = false
      if (shown.next != null) more(shown)
    }
  }

  return {
    set(kind, words) {
      const query = words.trim()
      if (target?.kind === kind && target.query === query) return
      stop()
      target = { kind, query }
      publish()
      waiting = setTimeout(() => {
        waiting = null
        // Mail seen while typing is in this answer already.
        mailAfter = false
        search()
      }, MEDIA_WAIT)
    },
    close() {
      stop()
      target = null
      publish()
    },
    mailSeen() {
      if (!target) return
      mailAfter = true
      go()
    },
    scrolledToEnd() {
      if (!target || !shown?.next || paging) return
      moreAfter = true
      go()
    },
    found: () => shown,
    subscribe(listener) {
      listeners.add(listener)
      return () => listeners.delete(listener)
    },
  }
}

/** [query] told of mail as it comes (`connectEvents`, at most every MAIL_SEEN_EVERY) till the returned stop. */
export const followMail = (query: MediaQuery): (() => void) => {
  const stop = subscribeMail(() => query.mailSeen())
  return () => void stop()
}

/**
 * A window's own narrowed Media, told of mail, and what it found as that changes: one per window, as Desk shows
 * several Mail windows in one renderer, each narrowing its own Media.
 */
export function useNarrowedMedia(): [MediaQuery, MediaFound | null] {
  const [query] = useState(() => createMediaQuery((input, init) => fetch(input, init)))
  useEffect(() => followMail(query), [query])
  return [query, useSyncExternalStore(query.subscribe, query.found)]
}
