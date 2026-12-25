// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render } from '@testing-library/react'
import type { ComponentProps } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type * as ReaderModule from './reader'
import type { ThreadJson } from './source'

/*
 * Issue #520, on real mail's path, against a made-up service: the reader draws a conversation chosen after the list shows
 * it chosen (readerFollows.dom.test.tsx), and its bodies are asked for as it is chosen, not only once the reader draws it,
 * which would have put off the fetch by that wait.
 */

const ADA = 'ada@example.org'
const id = (n: number) => `gmail:${ADA}:t:${n}`

/** Each conversation the reader is drawn with, and whether its bodies had been asked for by then. */
const drawn: [string | undefined, boolean][] = []
let asked: string[] = []
vi.mock('./reader', async original => {
  const reader = await original<typeof ReaderModule>()
  return {
    ...reader,
    Reader: (props: ComponentProps<typeof ReaderModule.Reader>) => {
      const t = props.thread?.id
      drawn.push([t, Boolean(t) && asked.some(a => a === `/api/threads/${t}/bodies`)])
      return <reader.Reader {...props} />
    },
  }
})

const thread = (n: number): ThreadJson => {
  const from = { email: `news${n}@example.com`, name: `News ${n}` }
  const to = [{ email: ADA, name: null }]
  const at = new Date(Date.UTC(2026, 11, 19, 8) - n * 60_000).toISOString()
  return {
    id: id(n), subject: `News ${n}`, mailbox: 'inbox', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, account: ADA, conversation: id(n),
    latest: { id: `${id(n)}:m`, from, to, at, snippet: 'News' },
    messages: [{ id: `${id(n)}:m`, from, to, cc: [], at, snippet: 'News', subject: `News ${n}`, hasAttachments: false }],
  } as ThreadJson
}

describe('a conversation chosen, with the service', () => {
  beforeEach(() => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    localStorage.clear()
    localStorage.setItem('mail.firstLook', 'seen 2')
    asked = []
    drawn.length = 0
    vi.stubGlobal('EventSource', class { addEventListener() {} close() {} })
    vi.stubGlobal('fetch', vi.fn(async (input: string) => {
      const url = decodeURIComponent(input)
      asked.push(url)
      if (url === '/api/accounts') return Response.json({ accounts: [{ id: `gmail:${ADA}`, email: ADA, name: null, state: 'signed-in' }], canSignIn: true, signIn: null })
      if (url.startsWith('/api/threads?')) return Response.json({ me: ADA, mine: [ADA], threads: url.includes('place=inbox') ? [thread(1), thread(2)] : [], next: null, total: url.includes('place=inbox') ? 2 : 0, totals: {} })
      const bodies = /^\/api\/threads\/(.+)\/bodies$/.exec(url)
      if (bodies) return Response.json({ messages: [{ id: `${bodies[1]}:m`, text: 'News', html: null, remoteImages: false, fetched: true }] })
      if (url === '/api/drafts') return Response.json({ drafts: [] })
      return new Response('{}', { status: 404 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })

  it('asks for its bodies before the reader draws it', async () => {
    vi.resetModules()
    const { loadFromService } = await import('./source')
    const app = await import('./app')
    render(<app.App />)
    await act(async () => void (await loadFromService()))
    await act(() => new Promise(r => setTimeout(r, 30)))
    const row = document.querySelector<HTMLElement>(`[data-thread="${id(2)}"]`)!
    drawn.length = 0
    fireEvent.click(row)
    const first = drawn.find(([t]) => t === id(2))
    expect(first).toEqual([id(2), true])
  })
})
