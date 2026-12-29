import { useEffect, useRef, useState } from 'react'

/*
 * Pictures the service has to make for a tile, from a file it may first have to download (#658): a few at a time, and
 * only those in view, so a grid of old photos never holds up what a person asks for, nor downloads what nobody looks at.
 */

/** How many are asked for at once: under the six requests a browser has open to one server, so others always have room. */
export const TILES_AT_ONCE = 3

/** Turns for [most] at once, in the order asked. */
export function createTurns(most: number) {
  let taken = 0
  const waiting: (() => void)[] = []
  const next = () => {
    while (taken < most && waiting.length) {
      taken++
      waiting.shift()!()
    }
  }
  return {
    /** [start] is run at its turn, now or later. Gives what ends it: the turn passed on, or its place in the queue given up. */
    take(start: () => void): () => void {
      let state: 'waiting' | 'taken' | 'done' = 'waiting'
      const go = () => {
        state = 'taken'
        start()
      }
      waiting.push(go)
      next()
      return () => {
        if (state === 'waiting') waiting.splice(waiting.indexOf(go), 1)
        else if (state === 'taken') taken--
        state = 'done'
        next()
      }
    },
  }
}

const turns = createTurns(TILES_AT_ONCE)
/** Those that came while Mail is open: shown at once when their tile is drawn again. */
const here = new Set<string>()

/** For tests: as Mail starts. */
export const forgetTilePictures = () => here.clear()

/** Whether a picture's address is one the service makes as it is asked for ([madeThumbUrl] in attachments.ts). */
export const isMadeNow = (src: string) => src.endsWith('/thumb?make=1')

/** A picture at [src] that has to be made first: says that it is loading until it comes. [onError]: it can't be had. */
export function TilePicture({ src, className, alt, onError }: { readonly src: string; readonly className: string; readonly alt: string; readonly onError: () => void }) {
  const [state, setState] = useState<'waiting' | 'asked' | 'here'>(() => (here.has(src) ? 'here' : 'waiting'))
  const place = useRef<HTMLSpanElement>(null)
  const done = useRef<() => void>(undefined)
  useEffect(() => {
    // Another tile's of the same picture may have come since this one was drawn.
    if (here.has(src)) return setState('here')
    const ask = () => {
      done.current ??= turns.take(() => setState('asked'))
    }
    const end = () => {
      done.current?.()
      done.current = undefined
    }
    if (typeof IntersectionObserver === 'undefined') {
      ask()
      return end
    }
    // Scrolled out of view before its turn, it gives up its place; asked for already, it comes.
    const seen = new IntersectionObserver(entries => {
      if (entries.at(-1)!.isIntersecting) ask()
      else if (!asked.current) end()
    }, { rootMargin: '200px' })
    if (place.current) seen.observe(place.current)
    return () => {
      seen.disconnect()
      end()
    }
  }, [src])
  const asked = useRef(false)
  useEffect(() => {
    asked.current = state === 'asked'
  }, [state])
  const over = (came: boolean) => {
    done.current?.()
    done.current = undefined
    if (came) {
      here.add(src)
      setState('here')
    } else onError()
  }
  const picture = state !== 'waiting' && <img src={src} className={state === 'here' ? `${className} photo` : 'coming'} alt={state === 'here' ? alt : ''} decoding="async" onLoad={() => over(true)} onError={() => over(false)} />
  if (state === 'here') return picture
  return (
    <span ref={place} className={`${className} photo-coming`} role="img" aria-label={alt ? `${alt}, loading` : 'Loading'}>
      <span aria-hidden="true">Loading…</span>
      {picture}
    </span>
  )
}
