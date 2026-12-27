// @vitest-environment happy-dom
import { act, cleanup, createEvent, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { useState } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AddressField, NOT_AN_ADDRESS } from './addressField'
import { tokenNamed, tokensOf } from './addressTesting'
import { readField } from './addresses'
import { App, desk } from './app'
import { drafts } from './drafts'
import type { Suggested } from './people'

/** To as tokens (#671), driven as a person does: typed in, by key and by click. The safe rule is desk#461's. */

const ADA = { name: 'Ada Lindqvist', email: 'ada@example.org' }
const ADAM = { name: 'Berg, Adam', email: 'adam@example.net' }
const BARE = { name: null, email: 'adventures@example.com' }

const suggest = vi.fn<(typed: string, not: readonly string[], signal: AbortSignal) => Promise<readonly Suggested[]>>(async typed => (typed.toLowerCase().startsWith('ad') ? [ADA, ADAM, BARE] : []))
const submit = vi.fn()
const changes: string[] = []

function Form({ start = '' }) {
  const [value, setValue] = useState(start)
  return (
    <form onSubmit={e => { e.preventDefault(); submit() }}>
      <AddressField label="To" value={value} onChange={v => { changes.push(v); setValue(v) }} suggest={suggest} moveTo={[{ label: 'Cc', add: () => {} }]} />
      <output data-testid="value">{value}</output>
    </form>
  )
}
const field = () => screen.getByRole<HTMLInputElement>('combobox', { name: 'To' })
const value = () => screen.getByTestId('value').textContent
const options = () => [...document.querySelectorAll<HTMLElement>('.desk-token-suggestions [role=option]')]
const highlighted = () => options().find(o => o.getAttribute('aria-selected') === 'true')
const type = async (text: string) => {
  await act(async () => {
    const set = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!
    set.call(field(), text)
    field().setSelectionRange(text.length, text.length)
    fireEvent(field(), new Event('input', { bubbles: true }))
  })
}
/** Presses [key]; whether the field was left to act on it too. */
const key = (key: string, more: object = {}) => {
  const e = createEvent.keyDown(field(), { key, ...more })
  act(() => void fireEvent(field(), e))
  return !e.defaultPrevented
}

describe('To, Cc and Bcc as tokens (#671)', () => {
  afterEach(() => {
    cleanup()
    suggest.mockClear()
    submit.mockClear()
    changes.length = 0
  })

  it('opens what it holds as tokens: the name on each, the address on hover, and the text as it was', () => {
    render(<Form start={'Ada Lindqvist <ada@example.org>, "Berg, Adam" <adam@example.net>, bo@example.net'} />)
    expect(tokensOf(field())).toEqual(['Ada Lindqvist <ada@example.org>', '"Berg, Adam" <adam@example.net>', 'bo@example.net'])
    expect(tokenNamed(field(), 'Ada Lindqvist').title).toBe('Ada Lindqvist <ada@example.org>')
    expect(tokenNamed(field(), 'Berg, Adam')).toBeTruthy()
    expect(tokenNamed(field(), 'bo@example.net').title).toBe('')
    // Nothing done, nothing changed: the draft's text is the same.
    expect(changes).toEqual([])
  })

  it('a name that is another address is never a token’s label: the address it goes to is', () => {
    render(<Form start={'"support@harbourbank.example" <x@elsewhere.example>, "Ada" <ada@example.org>'} />)
    expect(tokenNamed(field(), 'x@elsewhere.example')).toBeTruthy()
    expect(tokenNamed(field(), 'support@harbourbank.example')).toBeUndefined()
    expect(tokenNamed(field(), 'Ada')).toBeTruthy()
  })

  it('suggests people with nothing highlighted, so Return makes a token of exactly what was typed', async () => {
    render(<Form />)
    await type('ad')
    await waitFor(() => expect(options()).toHaveLength(3))
    expect(highlighted()).toBeUndefined()
    expect(field().getAttribute('aria-activedescendant')).toBeNull()
    expect(options()[0]!.textContent).toBe('Ada LindqvistAda Lindqvist <ada@example.org>')
    // The field's own addresses aren't suggested again.
    expect(suggest).toHaveBeenLastCalledWith('ad', [], expect.any(AbortSignal))
    expect(key('Enter')).toBe(false)
    expect(tokensOf(field())).toEqual(['ad'])
    expect(value()).toBe('ad')
    expect(options()).toHaveLength(0)
    expect(submit).not.toHaveBeenCalled()
  })

  it('↓ highlights one, and Return takes it; the next is typed after it', async () => {
    render(<Form start="bo@example.net" />)
    await type('ad')
    await waitFor(() => expect(options()).toHaveLength(3))
    expect(suggest).toHaveBeenLastCalledWith('ad', ['bo@example.net'], expect.any(AbortSignal))
    key('ArrowDown')
    key('ArrowDown')
    expect(highlighted()!.textContent).toContain('adam@example.net')
    key('ArrowUp')
    expect(highlighted()!.textContent).toContain('ada@example.org')
    key('Enter')
    expect(tokensOf(field())).toEqual(['bo@example.net', 'Ada Lindqvist <ada@example.org>'])
    expect(value()).toBe('bo@example.net, Ada Lindqvist <ada@example.org>')
  })

  it('↑ from the first goes back to the text as typed; Return then takes the text', async () => {
    render(<Form />)
    await type('ad')
    await waitFor(() => expect(options()).toHaveLength(3))
    key('ArrowDown')
    key('ArrowUp')
    expect(highlighted()).toBeUndefined()
    key('Enter')
    expect(tokensOf(field())).toEqual(['ad'])
  })

  it('typing on clears the highlight: what is taken is never a suggestion for other text', async () => {
    render(<Form />)
    await type('ad')
    await waitFor(() => expect(options()).toHaveLength(3))
    key('ArrowDown')
    await type('ada@example.com')
    expect(highlighted()).toBeUndefined()
    key('Enter')
    expect(tokensOf(field())).toEqual(['ada@example.com'])
  })

  it.each([['Tab'], [','], [';']])('%s with nothing highlighted makes a token of the text as typed', async k => {
    render(<Form />)
    await type('ad')
    await waitFor(() => expect(options()).toHaveLength(3))
    key(k)
    expect(tokensOf(field())).toEqual(['ad'])
  })

  it('Tab with one highlighted takes it, and goes on as Tab does', async () => {
    render(<Form />)
    await type('ad')
    await waitFor(() => expect(options()).toHaveLength(3))
    key('ArrowDown')
    expect(key('Tab')).toBe(true)
    expect(tokensOf(field())).toEqual(['Ada Lindqvist <ada@example.org>'])
  })

  it('a click takes one; hovering highlights nothing', async () => {
    render(<Form />)
    await type('ad')
    await waitFor(() => expect(options()).toHaveLength(3))
    fireEvent.mouseEnter(options()[1]!)
    fireEvent.mouseMove(options()[1]!)
    expect(highlighted()).toBeUndefined()
    act(() => void fireEvent.click(options()[1]!))
    expect(tokensOf(field())).toEqual(['"Berg, Adam" <adam@example.net>'])
    expect(tokenNamed(field(), 'Berg, Adam')).toBeTruthy()
  })

  it('Escape closes the list and keeps the text', async () => {
    render(<Form />)
    await type('ad')
    await waitFor(() => expect(options()).toHaveLength(3))
    act(() => void fireEvent.keyDown(field(), { key: 'Escape' }))
    expect(options()).toHaveLength(0)
    expect(field().value).toBe('ad')
    expect(tokensOf(field())).toEqual([])
  })

  it('text not yet a token is in the value, so a draft keeps it and Send reads it', async () => {
    render(<Form start="bo@example.net" />)
    await type('ada@exa')
    expect(value()).toBe('bo@example.net, ada@exa')
    expect(tokensOf(field())).toEqual(['bo@example.net'])
  })

  it('a comma inside a quoted name being typed is the name’s, not the end of a token', async () => {
    render(<Form />)
    await type('"Reed')
    expect(key(',')).toBe(true)
    await type('"Reed, Priya" <priya@example.net>')
    expect(tokensOf(field())).toEqual([])
    key(',')
    expect(tokensOf(field())).toEqual(['"Reed, Priya" <priya@example.net>'])
    expect(tokenNamed(field(), 'Reed, Priya')).toBeTruthy()
  })

  it('a comma inside a bracket being typed is the bracket’s: a token never takes the next one in unsent', async () => {
    render(<Form />)
    await type('ada@example.org (Ada')
    expect(key(',')).toBe(true)
    expect(tokensOf(field())).toEqual([])
    await type('ada@example.org (Ada)')
    key(',')
    await type('bo@example.net (Bo)')
    key('Enter')
    expect(tokensOf(field())).toEqual(['ada@example.org (Ada)', 'bo@example.net (Bo)'])
    expect(readField(value()!).emails).toEqual(['ada@example.org', 'bo@example.net'])
  })

  it('a bracket left open in what it opens with is closed on its token, so it never takes a token after it in unsent', async () => {
    for (const [start, closed, sent] of [
      ['<ada@example.org', '<ada@example.org>', ['ada@example.org', 'bo@example.net']],
      ['ada@example.org (Ada', 'ada@example.org (Ada)', ['ada@example.org', 'bo@example.net']],
      ['"Calder, Tess', '"Calder, Tess"', ['bo@example.net']],
    ] as const) {
      render(<Form start={start} />)
      // The text Send reads is closed as the token is, before any edit: the two read alike.
      expect(tokensOf(field())).toEqual([closed])
      expect(value()).toBe(closed)
      // Said up once, and not again: the value come back closed is the field's own.
      expect(changes).toEqual([closed])
      await type('Bo <bo@example.net>')
      key('Enter')
      expect(tokensOf(field())).toHaveLength(2)
      expect(readField(value()!).emails).toEqual(sent)
      cleanup()
      changes.length = 0
    }
  })

  it('closes a value made elsewhere once, and says nothing of one already closed or of text being typed', async () => {
    function Loaded() {
      const [v, setV] = useState('')
      return (
        <>
          <AddressField label="To" value={v} onChange={x => { changes.push(x); setV(x) }} suggest={suggest} />
          <button type="button" onClick={() => setV('bo@example.net, <ada@example.org')}>Open</button>
          <button type="button" onClick={() => setV('cy@example.net')}>Other</button>
          <output data-testid="value">{v}</output>
        </>
      )
    }
    render(<Loaded />)
    expect(changes).toEqual([])
    act(() => void fireEvent.click(screen.getByRole('button', { name: 'Other' })))
    expect(changes).toEqual([])
    act(() => void fireEvent.click(screen.getByRole('button', { name: 'Open' })))
    expect(changes).toEqual(['bo@example.net, <ada@example.org>'])
    expect(tokensOf(field())).toEqual(['bo@example.net', '<ada@example.org>'])
    await type('"Reed, Pri')
    expect(changes).toEqual(['bo@example.net, <ada@example.org>', 'bo@example.net, <ada@example.org>, "Reed, Pri'])
    expect(tokensOf(field())).toEqual(['bo@example.net', '<ada@example.org>'])
  })

  it('one that isn’t an address is still a token, marked, with its reason', async () => {
    render(<Form />)
    await type('ada')
    key('Enter')
    const token = tokenNamed(field(), 'ada')
    expect(token.dataset.invalid).toBe('true')
    const reason = token.getAttribute('aria-describedby')!.split(' ').map(id => document.getElementById(id)?.textContent).join(' ')
    expect(reason).toBe(`ada: ${NOT_AN_ADDRESS}`)
  })

  it('a list pasted from another mail app makes a token of each', async () => {
    render(<Form />)
    const paste = createEvent.paste(field(), { clipboardData: { getData: () => 'Ada Lindqvist <ada@example.org>; bo@example.net\n"Berg, Adam" <adam@example.net>' } })
    act(() => void fireEvent(field(), paste))
    expect(tokensOf(field())).toEqual(['Ada Lindqvist <ada@example.org>', 'bo@example.net', '"Berg, Adam" <adam@example.net>'])
  })

  it('removing a token takes the whole address; there are no commas to leave behind', () => {
    render(<Form start="Ada Lindqvist <ada@example.org>, bo@example.net" />)
    act(() => void fireEvent.click(screen.getByRole('button', { name: 'Remove Ada Lindqvist' })))
    expect(value()).toBe('bo@example.net')
    expect(tokensOf(field())).toEqual(['bo@example.net'])
  })

  it('a double-click edits a token as its whole text, and Return puts it back', () => {
    render(<Form start="Ada Lindqvist <ada@exmaple.org>" />)
    act(() => void fireEvent.doubleClick(tokenNamed(field(), 'Ada Lindqvist')))
    const edit = screen.getByRole<HTMLInputElement>('combobox', { name: 'Edit Ada Lindqvist' })
    expect(edit.value).toBe('Ada Lindqvist <ada@exmaple.org>')
    fireEvent.change(edit, { target: { value: 'Ada Lindqvist <ada@example.org>' } })
    act(() => void fireEvent.keyDown(edit, { key: 'Enter' }))
    expect(value()).toBe('Ada Lindqvist <ada@example.org>')
  })

  it('a token’s menu copies its address, removes it, and moves it to another field', () => {
    render(<Form start="Ada Lindqvist <ada@example.org>" />)
    act(() => void fireEvent.contextMenu(tokenNamed(field(), 'Ada Lindqvist')))
    expect(screen.getAllByRole('menuitem').map(i => i.textContent)).toEqual(['Copy Address', 'Remove', 'Move to Cc'])
    act(() => void fireEvent.click(screen.getByRole('menuitem', { name: 'Move to Cc' })))
    expect(value()).toBe('')
  })
})

it('in Compose, someone taken is in the draft kept', async () => {
  render(<App />)
  act(() => desk.setRoute(desk.openInstance('compose', { route: 'new' }), 'new'))
  await type('te')
  await waitFor(() => expect(options()).toHaveLength(1))
  key('ArrowDown')
  key('Enter')
  expect(tokensOf(field())).toEqual(['Tess Calder <tess@harbourside.example>'])
  await waitFor(() => expect(drafts.items.map(d => d.to)).toEqual(['Tess Calder <tess@harbourside.example>']))
  cleanup()
})
