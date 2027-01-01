// @vitest-environment happy-dom
import { describe, expect, it, vi } from 'vitest'
import { createDrafts, memoryBackend } from './drafts'
import { carriesFiles, createSendFiles, letFilesFall, limitWords, memoryFiles, NotAttached, notAmong, pastedName, serviceFiles } from './sendFiles'
import type { Kept, Row } from './sendFiles'
import { pictureUrl, previewKind } from './attachments'
import { pagesUrl } from './source'

/* The files to send, against the service's answers (made up here), and what no window is needed to check. */

const ID = '0b6a2c1e-1111-4222-8333-444455556666'
const json = { id: ID, name: 'plan & more.pdf', type: 'application/pdf', size: 2048, kind: 'pdf' }
const quiet = () => new AbortController().signal

describe('the service’s files to send', () => {
  it('sends a file as it is, its name in the address, and takes the service’s word for what it is', async () => {
    const fetcher = vi.fn(async () => Response.json(json))
    const file = new File(['made-up'], 'plan & more.pdf')
    const signal = quiet()
    const kept = await serviceFiles(fetcher).keep(file, file.name, signal)
    expect(fetcher).toHaveBeenCalledWith('/api/outgoing?name=plan%20%26%20more.pdf', expect.objectContaining({ method: 'POST', body: file, signal }))
    expect(kept).toMatchObject({ id: ID, bytes: 2048, file: { id: `outgoing:${ID}`, name: 'plan & more.pdf', kind: 'pdf', size: '2 KB', url: `/api/outgoing/${ID}/content`, local: true } })
    // Its picture and its pages are drawn by the service, as a received PDF's are (#148).
    expect(previewKind(kept.file)).toBe('pdf')
    expect(pictureUrl(kept.file)).toBe(`/api/outgoing/${ID}/thumb`)
    expect(pagesUrl(kept.file.id)).toBe(`/api/outgoing/${ID}/pages`)
    expect(pagesUrl(kept.file.id, 2)).toBe(`/api/outgoing/${ID}/pages/2`)
    // The made-up mail's is in the page's memory only: no one draws it.
    expect(previewKind((await memoryFiles().keep(new File(['x'], 'a.pdf', { type: 'application/pdf' }), 'a.pdf', signal)).file)).toBe('none')
  })

  it('a picture to send is shown itself, with no thumbnail asked for', async () => {
    const { file } = await serviceFiles(async () => Response.json({ ...json, name: 'falls.jpg', type: 'image/jpeg', kind: 'photo' })).keep(new File(['x'], 'falls.jpg'), 'falls.jpg', quiet())
    expect(file).not.toHaveProperty('thumbUrl')
    expect(pictureUrl(file)).toBe(`/api/outgoing/${ID}/content`)
  })

  it('makes one of a received file by its id', async () => {
    const fetcher = vi.fn(async () => Response.json(json))
    await serviceFiles(fetcher).keepReceived({ id: 'gmail:a:1', name: 'x', kind: 'pdf', size: '', tags: [] }, quiet())
    expect(fetcher).toHaveBeenCalledWith('/api/outgoing?attachment=gmail%3Aa%3A1', expect.objectContaining({ method: 'POST' }))
  })

  it.each([
    [413, false],
    [404, false],
    [502, true],
    [507, true],
  ])('a %i is in the service’s words, trying again offered: %s', async (status, again) => {
    const files = serviceFiles(async () => Response.json({ error: 'Why, in words.' }, { status }))
    await expect(files.keep(new File(['x'], 'a'), 'a', quiet())).rejects.toMatchObject({ message: 'Why, in words.', again })
  })

  it('the service away can be tried again; a file that can’t be read can’t', async () => {
    const files = serviceFiles(async () => {
      throw new TypeError('network')
    })
    const file = new File(['x'], 'a')
    await expect(files.keep(file, 'a', quiet())).rejects.toMatchObject({ message: 'Mail couldn’t reach its service to attach this file.', again: true })
    vi.spyOn(file, 'slice').mockReturnValue({ arrayBuffer: () => Promise.reject(new Error('gone')) } as unknown as Blob)
    await expect(files.keep(file, 'a', quiet())).rejects.toMatchObject({ message: expect.stringContaining('can’t read this file'), again: false })
    // The desktop app's own handler answers then, as for a service away.
    const app = serviceFiles(async () => Response.json({ error: 'The Mail service did not answer (TypeError)' }, { status: 502 }))
    await expect(app.keep(file, 'a', quiet())).rejects.toMatchObject({ message: expect.stringContaining('can’t read this file'), again: false })
  })

  it('a limit not known, not to be had, or of no account, is none', async () => {
    expect(await serviceFiles(async () => Response.json({ bytes: 5, file: 9 })).limit('a@example.org')).toBe(5)
    expect(await serviceFiles(async () => Response.json({ bytes: null })).limit('a@example.org')).toBeNull()
    expect(await serviceFiles(async () => Response.json({ error: 'no' }, { status: 404 })).limit('a@example.org')).toBeNull()
    expect(await serviceFiles(() => Promise.reject(new TypeError())).limit('a@example.org')).toBeNull()
    expect(await serviceFiles(() => Promise.reject(new Error('asked'))).limit(null)).toBeNull()
  })

  it('a draft opened with the service away: its files stay named, and are looked for again', async () => {
    let away = true
    const backend = serviceFiles(async () => {
      if (away) throw new TypeError('network')
      return Response.json({ files: [json], missing: [] })
    })
    const list = createSendFiles({ backend, drafts: createDrafts({ backend: memoryBackend() }) }).open('d1', [ID])
    list.start()
    await vi.waitFor(() => expect(list.rows[0]).toMatchObject({ state: 'failed', again: true }))
    expect(list.ids()).toEqual([ID])
    away = false
    list.again(list.rows[0]!.key)
    await vi.waitFor(() => expect(list.rows[0]).toMatchObject({ state: 'kept', name: 'plan & more.pdf' }))
  })

  it('looked for again with the service away, one made of a received file stays named; tried again, it is fetched if let go of (#157)', async () => {
    let away = false
    let id = ID
    const backend = serviceFiles(async (url, init) => {
      if (away) throw new TypeError('network')
      return Response.json(init?.method === 'POST' ? { ...json, id } : { files: [], missing: [String(url).split('=')[1]] })
    })
    const received = () => ({ id: 'a:1', name: 'plan.pdf', kind: 'pdf' as const, size: '', tags: [] })
    const list = createSendFiles({ backend, drafts: createDrafts({ backend: memoryBackend() }), received }).open('d1', ['received:a:1'])
    list.start()
    await vi.waitFor(() => expect(list.ids()).toEqual([ID]))
    away = true
    list.lookAgain()
    expect(list.coming).toBe(true)
    await vi.waitFor(() => expect(list.rows[0]).toMatchObject({ state: 'failed', again: true }))
    expect([list.ids(), list.kept()]).toEqual([[ID], []])
    away = false
    id = ID.replace('0b6a', '1c7b')
    list.again(list.rows[0]!.key)
    await vi.waitFor(() => expect(list.kept()).toEqual([id]))
  })
})

it('one removed while it is looked for, or as it couldn’t be, is put back, and looked for again; one gone isn’t (#158)', async () => {
  const kept: Kept = { id: ID, bytes: 3, file: { id: `outgoing:${ID}`, name: 'plan.pdf', kind: 'pdf', size: '3 B', tags: [] } }
  const backend = memoryFiles()
  const answers: { ok(v: { files: Kept[]; missing: string[] }): void; no(e: Error): void }[] = []
  const read = vi.spyOn(backend, 'read').mockImplementation(() => new Promise((ok, no) => void answers.push({ ok, no })))
  const list = createSendFiles({ backend, drafts: createDrafts({ backend: memoryBackend() }) }).open('d1', [ID])
  list.start()
  let putBack = list.remove(list.rows[0]!.key)!
  // Found while it was off: it is asked for again as it comes back.
  answers[0]!.ok({ files: [kept], missing: [] })
  await Promise.resolve()
  putBack()
  expect(list.rows).toMatchObject([{ state: 'coming', id: ID }])
  expect(read).toHaveBeenCalledTimes(2)
  answers[1]!.no(new Error('away'))
  await vi.waitFor(() => expect(list.rows[0]!.state).toBe('failed'))
  putBack = list.remove(list.rows[0]!.key)!
  putBack()
  expect(list.rows).toMatchObject([{ state: 'failed', again: true, id: ID }])
  list.again(list.rows[0]!.key)
  answers[2]!.ok({ files: [], missing: [ID] })
  await vi.waitFor(() => expect(list.rows[0]!.state).toBe('gone'))
  expect(list.remove(list.rows[0]!.key)).toBeNull()
})

describe('a draft’s files, which may have gone with its account (#864)', () => {
  /** A list with plan.pdf attached; its service then loses what it had, and answers each look as it is told to. */
  const lost = async () => {
    const backend = memoryFiles()
    const keep = vi.spyOn(backend, 'keep')
    const list = createSendFiles({ backend, drafts: createDrafts({ backend: memoryBackend() }) })
    const files = list.open('d1', [])
    files.add([{ file: new File(['abc'], 'plan.pdf'), name: 'plan.pdf' }])
    await vi.waitFor(() => expect(files.kept()).toHaveLength(1))
    const id = files.kept()[0]!
    const looks: (() => void)[] = []
    const read = vi.spyOn(backend, 'read').mockImplementation(ids => new Promise(ok => void looks.push(() => ok({ files: [], missing: [...ids] }))))
    return { list, files, id, keep, read, looks }
  }
  const quietly = () => new Promise(r => setTimeout(r, 20))

  it('are on their way from the start, looked for once the draft is saved, and uploaded again', async () => {
    const { files, id, read, looks } = await lost()
    let saved = () => {}
    files.lookAgain(new Promise<void>(ok => (saved = ok)))
    expect([files.coming, files.ids(), files.kept()]).toEqual([true, [id], []])
    await quietly()
    expect(read).not.toHaveBeenCalled()
    saved()
    await vi.waitFor(() => expect(looks).toHaveLength(1))
    // Signed out of again meanwhile: looked for again, though this look hasn't ended.
    files.lookAgain(Promise.resolve())
    await vi.waitFor(() => expect(looks).toHaveLength(2))
    looks.forEach(answer => answer())
    await vi.waitFor(() => expect(files.kept()).toHaveLength(1))
    expect(files.kept()).not.toEqual([id])
  })

  it('one taken off before is looked for as it is put back', async () => {
    const { files, id, looks } = await lost()
    const putBack = files.remove(files.rows[0]!.key)!
    files.lookAgain(Promise.resolve())
    putBack()
    expect(files.coming).toBe(true)
    looks[0]!()
    await vi.waitFor(() => expect(files.kept()).toHaveLength(1))
    expect(files.kept()).not.toEqual([id])
  })

  it('dropped as they are looked for, none is uploaded, and nothing is told of them', async () => {
    const { list, files, keep, looks } = await lost()
    const told = vi.fn()
    files.watch(told)
    files.lookAgain(Promise.resolve())
    await vi.waitFor(() => expect(looks).toHaveLength(1))
    list.drop('d1')
    looks[0]!()
    await quietly()
    expect(keep).toHaveBeenCalledTimes(1)
    expect(told).not.toHaveBeenCalled()
  })
})

it('a received file dragged on a forward whose files aren’t known yet is on it once, when they are; no more are taken than fit (#158)', async () => {
  const file = { id: 'gmail:me@example.org:m:1:a:1', name: 'falls.jpg', kind: 'photo' as const, size: '3 KB', tags: [] }
  const other = { ...file, id: 'a-2', name: 'form.pdf' }
  const lists = createSendFiles({ backend: memoryFiles(), drafts: createDrafts({ backend: memoryBackend() }), received: id => (id === file.id ? file : undefined) })
  const list = lists.open('d1', ['forwarded:'])
  expect(list.addDragged(file.id)).toBeNull()
  expect(list.forwards).toBe(true)
  expect(list.ids()).toEqual([`received:${file.id}`, 'forwarded:'])
  expect(list.addReceived([file, other])).toBeNull()
  expect(list.rows.map(r => r.name)).toEqual(['falls.jpg', 'form.pdf'])
  const full = lists.open('d2', Array.from({ length: 100 }, (_, n) => `unfinished:${n}`))
  const told = vi.fn()
  full.watch(told)
  expect(full.addDragged(file.id)).toBe('A message can have 100 files at most. One wasn’t attached.')
  expect(full.rows).toHaveLength(100)
  expect(told).not.toHaveBeenCalled()
})

it('quitting waits for a file on its way, but not for ever', async () => {
  const backend = memoryFiles()
  vi.spyOn(backend, 'keep').mockImplementation(() => new Promise(() => {}))
  const files = createSendFiles({ backend, drafts: createDrafts({ backend: memoryBackend() }) })
  const list = files.open('d1', [])
  expect(files.coming).toBe(false)
  list.add([{ file: new File(['x'], 'a'), name: 'a' }])
  expect(files.coming).toBe(true)
  const from = Date.now()
  await files.settled(100)
  expect(Date.now() - from).toBeLessThan(1000)
  expect(list.ids()).toEqual(['unfinished:a'])
  // Cancelled, nothing is waited for.
  list.remove(list.rows[0]!.key)
  expect(files.coming).toBe(false)
})

it('a forwarded message’s file is known among a draft’s by its name as the service keeps it', () => {
  const file = (name: string) => ({ id: `a:${name}`, name, kind: 'photo' as const, size: '', tags: [] })
  const row = (name: string): Row => ({ key: name, name, state: 'kept' })
  const written = ['Cafe\u0301.png', 'at  9\u202fam.png', 'C:\\pics\\plan.png', 'a\u200eb.png'].map(file)
  expect(notAmong(written, ['Caf\u00e9.png', 'at 9 am.png', 'plan.png', 'ab.png'].map(row))).toEqual([])
  expect(notAmong(written, [row('other.png')])).toEqual(written)
})

it('Undo of removing a forwarded message’s file, attached again from it since, puts it on once (#149)', async () => {
  const picture = { id: 'a:1', name: 'plan.png', kind: 'photo' as const, size: '4 KB', tags: [] }
  const lists = createSendFiles({ backend: memoryFiles(), drafts: createDrafts({ backend: memoryBackend() }) })
  const list = lists.open('d1', [])
  const attached = async () => {
    list.addReceived([picture])
    await vi.waitFor(() => expect(list.coming).toBe(false))
  }
  await attached()
  let putBack = list.remove(list.rows[0]!.key)!
  putBack()
  expect(list.rows).toHaveLength(1)
  putBack = list.remove(list.rows[0]!.key)!
  await attached()
  putBack()
  expect(list.rows).toHaveLength(1)
  // In a draft opened again it is known by its name only.
  const again = lists.open('d2', list.ids())
  again.start()
  putBack = again.remove(again.rows[0]!.key)!
  again.addReceived([picture])
  putBack()
  expect(again.rows).toHaveLength(1)
})

it('a file just over the limit is never said to be at it; one gone or refused isn’t counted', () => {
  const MB = 1024 * 1024
  const row = (bytes: number, state: Row['state'] = 'kept'): Row => ({ key: String(bytes), name: 'a', state, bytes })
  expect(limitWords([row(25 * MB + 1)], 25 * MB, 'me@example.org')).toEqual({ over: true, words: 'This file is 25.1 MB. me@example.org can send 25 MB at most. Remove it, and send a link to it instead.' })
  expect(limitWords([row(25 * MB)], 25 * MB, null)).toEqual({ over: false, words: '25 MB of the 25 MB this account can send.' })
  expect(limitWords([row(30 * MB, 'gone')], 25 * MB, null)).toBeNull()
  expect(limitWords([row(1 * MB), row(220 * MB, 'failed')], 25 * MB, null)).toBeNull()
  expect(limitWords([row(30 * MB)], null, null)).toBeNull()
})

it('a file dropped on a message’s page, a document of its own, is let fall there; text isn’t touched', () => {
  const page = document.implementation.createHTMLDocument('')
  const stop = letFilesFall(page)
  const drop = (types: string[]) => {
    const e = Object.assign(new Event('drop', { bubbles: true, cancelable: true }), { dataTransfer: { types, dropEffect: 'copy' } })
    page.body.dispatchEvent(e)
    return e.defaultPrevented
  }
  expect(drop(['Files'])).toBe(true)
  expect(drop(['text/plain'])).toBe(false)
  stop()
  expect(drop(['Files'])).toBe(false)
})

it('a drag begun in Mail, a picture’s in a message among them, is no file to attach, and opens nothing where it is let fall', () => {
  const page = document.implementation.createHTMLDocument('')
  letFilesFall(page)
  const types = ['text/uri-list', 'text/html', 'Files']
  const dataTransfer = { types, dropEffect: 'copy', setData: (type: string) => void types.push(type) } as unknown as DataTransfer
  expect(carriesFiles(dataTransfer)).toBe(true)
  const tell = (type: string) => {
    const e = Object.assign(new Event(type, { bubbles: true, cancelable: true }), { dataTransfer })
    page.body.dispatchEvent(e)
    return e.defaultPrevented
  }
  expect(tell('dragstart')).toBe(false)
  expect(carriesFiles(dataTransfer)).toBe(false)
  expect(tell('drop')).toBe(true)
})

it('only a picture with no name of its own is given one', () => {
  expect(pastedName(new File([], 'IMG_4471.jpg'), [])).toBe('IMG_4471.jpg')
  expect(pastedName(new File([], 'image.png'), ['Pasted picture.png'])).toBe('Pasted picture 2.png')
  expect(pastedName(new File([], '', { type: 'image/jpeg' }), [])).toBe('Pasted picture.jpeg')
  expect(new NotAttached('x', true)).toBeInstanceOf(Error)
})
