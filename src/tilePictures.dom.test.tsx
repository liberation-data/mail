// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { act, cleanup, fireEvent, render } from '@testing-library/react'
import { StrictMode, useLayoutEffect } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Attachment } from './data'
import { createTurns, forgetTilePictures, isMadeNow, TILES_AT_ONCE } from './tilePictures'
import { FileThumb } from './ui'

/* The pictures the service makes as they come into view (#658). */

const photo = (n: number): Attachment => ({ id: `f${n}`, name: `IMG_${n}.jpg`, kind: 'photo', size: '2 MB', tags: [], url: `/api/attachments/f${n}/content`, local: false })
const made = (n: number) => `/api/attachments/f${n}/thumb?make=1`

/** What is watched for coming into view, and what tells of it. */
let watched: Map<Element, (into: boolean) => void>
beforeEach(() => {
  watched = new Map()
  vi.stubGlobal('IntersectionObserver', class {
    #tell: (e: { isIntersecting: boolean }[]) => void
    #mine: Element[] = []
    constructor(tell: (e: { isIntersecting: boolean }[]) => void) { this.#tell = tell }
    observe(e: Element) { this.#mine.push(e); watched.set(e, into => this.#tell([{ isIntersecting: into }])) }
    disconnect() { for (const e of this.#mine) watched.delete(e) }
  })
})
afterEach(() => {
  cleanup()
  forgetTilePictures()
  vi.unstubAllGlobals()
})

const Grid = ({ of }: { of: readonly number[] }) => <>{of.map(n => <div key={n} id={`t${n}`}><FileThumb file={photo(n)} className="tile-picture" /></div>)}</>
const tile = (n: number) => document.querySelector(`#t${n}`)!
const into = (n: number, there = true) => act(() => watched.get(tile(n).firstElementChild!)?.(there))
const asked = () => [...document.querySelectorAll('img')].map(i => i.getAttribute('src'))

describe('turns', () => {
  it('go to so many at once, in order, and one given up is passed over', () => {
    const turns = createTurns(2)
    const went: number[] = []
    const ends = [1, 2, 3, 4].map(n => turns.take(() => went.push(n)))
    expect(went).toEqual([1, 2])
    ends[2]!()
    expect(went).toEqual([1, 2])
    ends[0]!()
    expect(went).toEqual([1, 2, 4])
    // Ended again: no turn is freed twice.
    ends[0]!()
    turns.take(() => went.push(5))
    expect(went).toEqual([1, 2, 4])
    ends[1]!()
    expect(went).toEqual([1, 2, 4, 5])
  })
})

describe('a tile with no thumbnail yet', () => {
  it('is asked for once in view, a few at a time, and says that it is loading until it comes', () => {
    render(<Grid of={[1, 2, 3, 4, 5]} />)
    expect(asked()).toEqual([])
    expect(tile(1).textContent).toBe('Loading…')
    expect(tile(1).querySelector('[role=img]')!.getAttribute('aria-label')).toBe('Loading')
    for (const n of [1, 2, 3, 4]) into(n)
    expect(asked()).toEqual([1, 2, 3].map(made))
    expect(TILES_AT_ONCE).toBe(3)
    fireEvent.load(tile(2).querySelector('img')!)
    expect(tile(2).textContent).toBe('')
    expect(tile(2).querySelector('img')!.className).toBe('tile-picture photo')
    expect(asked()).toEqual([1, 2, 3, 4].map(made))
    expect(tile(5).querySelector('img')).toBeNull()
  })

  it('scrolled away before its turn is not asked for; one asked for already comes', () => {
    render(<Grid of={[1, 2, 3, 4, 5]} />)
    for (const n of [1, 2, 3, 4, 5]) into(n)
    into(4, false)
    into(1, false)
    fireEvent.load(tile(2).querySelector('img')!)
    expect(asked()).toEqual([1, 2, 3, 5].map(made))
    into(4)
    fireEvent.load(tile(1).querySelector('img')!)
    expect(asked()).toContain(made(4))
  })

  it('that can’t be had shows its kind, and its turn goes on', () => {
    render(<Grid of={[1, 2, 3, 4]} />)
    for (const n of [1, 2, 3, 4]) into(n)
    fireEvent.error(tile(1).querySelector('img')!)
    expect(tile(1).textContent).toBe('JPG')
    expect(asked()).toContain(made(4))
  })

  it('gone from the page gives its turn up, and one that came is there at once the next time', () => {
    const { rerender } = render(<Grid of={[1, 2, 3, 4]} />)
    for (const n of [1, 2, 3, 4]) into(n)
    fireEvent.load(tile(3).querySelector('img')!)
    rerender(<Grid of={[4]} />)
    expect(asked()).toEqual([made(4)])
    rerender(<Grid of={[3, 4]} />)
    expect(tile(3).querySelector('img')!.className).toBe('tile-picture photo')
    rerender(<Grid of={[3, 4, 5, 6]} />)
    into(5)
    into(6)
    expect(asked()).toEqual([3, 4, 5, 6].map(made))
  })

  it('whose file gains a thumbnail while it loads shows that, and its turn goes on', () => {
    const files = [1, 2, 3, 4].map(photo)
    const Files = ({ of }: { of: readonly Attachment[] }) => <>{of.map((f, i) => <div key={f.id} id={`t${i + 1}`}><FileThumb file={f} className="tile-picture" /></div>)}</>
    const { rerender } = render(<Files of={files} />)
    for (const n of [1, 2, 3, 4]) into(n)
    rerender(<Files of={[{ ...files[0]!, thumbUrl: '/api/attachments/f1/thumb' }, ...files.slice(1)]} />)
    expect(asked()).toEqual(['/api/attachments/f1/thumb', ...[2, 3, 4].map(made)])
    expect(tile(1).textContent).toBe('')
  })

  it('drawn twice over, as in StrictMode, takes one turn, and with nothing to tell what is in view is asked for at once', () => {
    render(<StrictMode><Grid of={[1, 2, 3, 4, 5]} /></StrictMode>)
    for (const n of [1, 2, 3, 4, 5]) into(n)
    expect(asked()).toEqual([1, 2, 3].map(made))
    fireEvent.load(tile(1).querySelector('img')!)
    expect(asked()).toEqual([1, 2, 3, 4].map(made))
    cleanup()
    vi.stubGlobal('IntersectionObserver', undefined)
    render(<Grid of={[6, 7, 8, 9]} />)
    expect(asked()).toEqual([6, 7, 8].map(made))
    fireEvent.error(tile(6).querySelector('img')!)
    expect(asked()).toEqual([7, 8, 9].map(made))
  })

  it('whose picture came in another tile just as it was drawn shows it', () => {
    const Comes = () => {
      useLayoutEffect(() => void fireEvent.load(tile(1).querySelector('img')!), [])
      return null
    }
    const { rerender } = render(<Grid of={[1]} />)
    into(1)
    rerender(<><Grid of={[1]} /><div id="again"><FileThumb file={photo(1)} className="again" /></div><Comes /></>)
    expect(document.querySelector('#again img')?.className).toBe('again photo')
  })

  it('says so in the middle of its place, in a message’s files too', () => {
    const style = document.head.appendChild(document.createElement('style'))
    style.textContent = readFileSync('src/mail.css', 'utf8')
    try {
      for (const className of ['tile-picture', 'row-thumb', 'file-picture']) {
        const { container, unmount } = render(<FileThumb file={photo(1)} className={className} />)
        expect(getComputedStyle(container.firstElementChild!).display, className).toBe('grid')
        unmount()
      }
    } finally {
      style.remove()
    }
  })

  it('is only one the service makes: a thumbnail kept, or a file to send, loads as ever', () => {
    expect(isMadeNow(made(1))).toBe(true)
    render(<><FileThumb file={{ ...photo(1), thumbUrl: '/api/attachments/f1/thumb' }} className="a" /><FileThumb file={{ ...photo(2), url: '/api/outgoing/o/content' }} className="b" /></>)
    expect(asked()).toEqual(['/api/attachments/f1/thumb', '/api/outgoing/o/content'])
  })
})
