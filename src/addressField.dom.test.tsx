// @vitest-environment happy-dom
import { act, cleanup, createEvent, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { useState } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AddressField } from './addressField'
import { App, desk } from './app'
import { drafts } from './drafts'
import { suggested } from './people'
import type { Suggested } from './people'
import { brandsOf } from './senderCheck'

/** The list of people under To and Cc, driven as a person does: typed in, by key and by click. */

const ADA = { name: 'Ada Lindqvist', email: 'ada@example.org' }
const ADAM = { name: 'Berg, Adam', email: 'adam@example.net' }
const BARE = { name: null, email: 'adventures@example.com' }

const suggest = vi.fn<(typed: string, not: readonly string[], signal: AbortSignal) => Promise<readonly Suggested[]>>(async typed => (typed.toLowerCase().startsWith('ad') ? [ADA, ADAM, BARE] : []))
const submit = vi.fn()

function Form({ start = '' }) {
  const [value, setValue] = useState(start)
  return (
    <form onSubmit={e => { e.preventDefault(); submit() }}>
      <AddressField label="To" value={value} onChange={setValue} suggest={suggest} />
    </form>
  )
}
const field = () => screen.getByLabelText<HTMLInputElement>('To')
const options = () => screen.queryAllByRole('option')
const chosen = () => options().find(o => o.getAttribute('aria-selected') === 'true')?.querySelector('.people-text')?.textContent
const type = async (value: string, caret = value.length) => {
  await act(async () => {
    const set = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!
    set.call(field(), value)
    field().setSelectionRange(caret, caret)
    fireEvent(field(), new Event('input', { bubbles: true }))
  })
}
/** Presses [key]; whether the field was left to act on it too. */
const key = (key: string, more: object = {}) => {
  const e = createEvent.keyDown(field(), { key, ...more })
  fireEvent(field(), e)
  return !e.defaultPrevented
}

describe('people suggested as an address is typed', () => {
  afterEach(() => {
    cleanup()
    suggest.mockClear()
    submit.mockClear()
  })

  it('shows them under the field, name and address, the first chosen, and says how many and whom Return takes', async () => {
    render(<Form />)
    expect(field().getAttribute('aria-expanded')).toBe('false')
    await type('ad')
    expect(options().map(o => o.getAttribute('aria-label'))).toEqual(['Ada Lindqvist, ada@example.org', 'Berg, Adam, adam@example.net', 'adventures@example.com'])
    expect([...options()[0]!.querySelectorAll('mark')].map(m => m.textContent)).toEqual(['Ad', 'ad'])
    expect(chosen()).toContain('ada@example.org')
    expect(field().getAttribute('role')).toBe('combobox')
    expect(field().getAttribute('aria-expanded')).toBe('true')
    expect(field().getAttribute('aria-controls')).toBe(screen.getByRole('listbox').id)
    expect(field().getAttribute('aria-activedescendant')).toBe(options()[0]!.id)
    await waitFor(() => expect(screen.getByRole('status').textContent).toBe('3 people suggested. Return takes Ada Lindqvist; Down Arrow chooses another.'))
    await type('adz')
    await type('zz')
    expect(options()).toHaveLength(0)
    expect(screen.getByRole('status').textContent).toBe('')
  })

  it('shows each one’s photo in your contacts (#481), else their initials', async () => {
    const photo = `/api/pictures/${'f'.repeat(64)}`
    suggest.mockResolvedValueOnce([{ ...ADA, photo }, ADAM])
    render(<Form />)
    await type('ad')
    expect(options()[0]!.querySelector('img.avatar-picture')!.getAttribute('src')).toBe(photo)
    expect(options()[1]!.querySelector('img')).toBeNull()
    expect(options()[1]!.querySelector('.avatar')!.textContent).not.toBe('')
    // A picture, hidden from screen readers: the row says who it is in words.
    expect(options()[0]!.querySelector('.avatar')!.getAttribute('aria-hidden')).toBe('true')
  })

  it('says what someone was found by, when their name isn’t it, and takes them by their name', async () => {
    suggest.mockResolvedValueOnce([{ name: 'Mum', email: 'mum@example.org', unshown: 'Anna Berg', foundBy: 'Anna Berg' }])
    render(<Form />)
    await type('anna')
    expect(options()[0]!.querySelector('.people-text')!.textContent).toBe('Mum (Anna Berg)mum@example.org')
    expect(options()[0]!.getAttribute('aria-label')).toBe('Mum, Anna Berg, mum@example.org')
    // The name is the row's own text, so the row runs its way: a <bdi> takes no direction from one within it.
    expect(options()[0]!.querySelector('bdi.people-name')!.firstChild!.textContent).toBe('Mum')
    expect([...options()[0]!.querySelectorAll('mark')].map(m => m.textContent)).toEqual(['Anna'])
    key('Enter')
    expect(field().value).toBe('Mum <mum@example.org>, ')
  })

  it('↓ and ↑ go through them, and through none; Return takes the chosen one, and goes on to the next', async () => {
    render(<Form start="bo@example.net, " />)
    await type('bo@example.net, ad')
    expect(suggest).toHaveBeenLastCalledWith('ad', ['bo@example.net'], expect.anything())
    expect(chosen()).toContain('ada@example.org')
    expect(key('ArrowDown')).toBe(false)
    expect(chosen()).toContain('adam@example.net')
    expect(field().getAttribute('aria-activedescendant')).toBe(options()[1]!.id)
    key('ArrowUp')
    key('ArrowUp')
    expect(chosen()).toBeUndefined()
    expect(field().hasAttribute('aria-activedescendant')).toBe(false)
    key('ArrowUp')
    expect(chosen()).toBe('adventures@example.com')
    key('ArrowUp')
    expect(key('Enter')).toBe(false)
    expect(field().value).toBe('bo@example.net, "Berg, Adam" <adam@example.net>, ')
    expect(field().selectionStart).toBe(field().value.length)
    expect(options()).toHaveLength(0)
    expect(submit).not.toHaveBeenCalled()
  })

  it('Tab takes the chosen one and stays; with none chosen, Tab moves on and Return only closes the list', async () => {
    render(<Form />)
    await type('ad')
    expect(key('Tab')).toBe(false)
    expect(field().value).toBe('Ada Lindqvist <ada@example.org>, ')
    await type('ad')
    key('ArrowUp')
    expect(key('Tab')).toBe(true)
    expect(field().value).toBe('ad')
    expect(options()).toHaveLength(0)
    await type('ada')
    key('ArrowUp')
    expect(key('Enter')).toBe(false)
    expect(field().value).toBe('ada')
    expect(options()).toHaveLength(0)
    expect(submit).not.toHaveBeenCalled()
  })

  it('a click takes one, and the field keeps the keyboard', async () => {
    render(<Form />)
    field().focus()
    await type('ad, cy@example.net', 2)
    const press = createEvent.mouseDown(options()[0]!)
    fireEvent(options()[0]!, press)
    expect(press.defaultPrevented).toBe(true)
    fireEvent.mouseUp(options()[0]!)
    fireEvent.click(options()[0]!)
    expect(field().value).toBe('Ada Lindqvist <ada@example.org>, cy@example.net')
    expect(field().selectionStart).toBe('Ada Lindqvist <ada@example.org>, '.length)
    expect(document.activeElement).toBe(field())
  })

  it('someone goes in as typing does, in place of what was typed, so that Undo takes them back', async () => {
    const insert = vi.fn((_: string, _ui: boolean, text: string) => {
      const { value, selectionStart: from, selectionEnd: to } = field()
      expect(value.slice(from!, to!)).toBe('ad')
      void type(value.slice(0, from!) + text + value.slice(to!), from! + text.length)
      return true
    })
    Object.assign(document, { execCommand: insert })
    try {
      render(<Form />)
      await type('bo@example.net, ad, cy@example.net', 18)
      const asked = suggest.mock.calls.length
      await act(async () => void key('Enter'))
      expect(insert).toHaveBeenCalledExactlyOnceWith('insertText', false, 'Ada Lindqvist <ada@example.org>')
      expect(field().value).toBe('bo@example.net, Ada Lindqvist <ada@example.org>, cy@example.net')
      expect(field().selectionStart).toBe('bo@example.net, Ada Lindqvist <ada@example.org>, '.length)
      expect(suggest).toHaveBeenCalledTimes(asked)
    } finally {
      Reflect.deleteProperty(document, 'execCommand')
    }
  })

  it('Escape closes the list and nothing else hears it; the next Escape is the window’s', async () => {
    const heard = vi.fn()
    render(<div onKeyDown={heard}><Form /></div>)
    await type('ad')
    expect(key('Escape')).toBe(false)
    expect(options()).toHaveLength(0)
    expect(field().value).toBe('ad')
    expect(heard).not.toHaveBeenCalled()
    expect(key('Escape')).toBe(true)
    expect(heard).toHaveBeenCalledTimes(1)
    // ↓ opens it again.
    await act(async () => void key('ArrowDown'))
    expect(options()).toHaveLength(3)
  })

  it('typing on keeps every letter and forgets a choice no longer there; one still there stays chosen', async () => {
    render(<Form />)
    await type('ad')
    key('ArrowDown')
    await type('ada')
    expect(field().value).toBe('ada')
    expect(chosen()).toContain('adam@example.net')
    suggest.mockResolvedValueOnce([ADA, BARE])
    await type('adam')
    expect(field().value).toBe('adam')
    // Adam isn't there: the first is chosen again.
    expect(chosen()).toContain('ada@example.org')
  })

  it('a late answer to what was typed before is dropped', async () => {
    render(<Form />)
    let late: (p: readonly Suggested[]) => void = () => {}
    suggest.mockReturnValueOnce(new Promise(r => (late = r)))
    await type('b')
    await type('ad')
    expect(suggest.mock.calls[0]![2].aborted).toBe(true)
    await act(async () => late([BARE]))
    expect(options()).toHaveLength(3)
    // Nor does one come up in a field left meanwhile.
    suggest.mockReturnValueOnce(new Promise(r => (late = r)))
    await type('ada')
    fireEvent.blur(field())
    await act(async () => late([BARE]))
    expect(options()).toHaveLength(0)
  })

  it('closes as the field is left, as something else is pressed, and as the caret goes elsewhere', async () => {
    render(<Form />)
    act(() => field().focus())
    const closes = async (how: () => void) => {
      await type('')
      await type('ad')
      expect(options()).toHaveLength(3)
      act(how)
      expect(options()).toHaveLength(0)
    }
    await closes(() => void fireEvent.pointerDown(document.body))
    await closes(() => {
      field().setSelectionRange(0, 0)
      fireEvent.keyUp(field(), { key: 'Home' })
    })
    await closes(() => void fireEvent.blur(field()))
  })

  it('an input method’s own keys are left to it', async () => {
    render(<Form />)
    await type('ad')
    expect(key('ArrowDown', { isComposing: true })).toBe(true)
    expect(chosen()).toContain('ada@example.org')
    key('ArrowDown')
    // Safari's Return that ends a composition comes after it, and is told by its code alone.
    expect(key('Enter', { keyCode: 229 })).toBe(true)
    expect(field().value).toBe('ad')
  })

  it('a choice made for other letters is never taken while the answer is on its way, nor comes back with the old letters', async () => {
    render(<Form />)
    await type('ad')
    key('ArrowDown')
    suggest.mockReturnValue(new Promise(() => {}))
    await type('bo')
    expect(options()).toHaveLength(0)
    expect(key('Enter')).toBe(true)
    expect(field().value).toBe('bo')
    suggest.mockReset().mockImplementation(async typed => (typed === 'ad' ? [ADA, ADAM, BARE] : []))
    await type('ad')
    key('ArrowDown')
    await type('adx')
    await type('ad')
    expect(options()).toHaveLength(3)
    expect(chosen()).toContain('ada@example.org')
  })

  it('someone found by a name that isn’t shown stays, and stays chosen, while more of that name is typed', async () => {
    render(<Form />)
    // Her own domain bears her whole name, and this address is at another.
    const ada = suggested('Ada Lindqvist', 'al87@mailhost.example', brandsOf(['adalindqvist.example']))
    expect(ada.name).toBeNull()
    suggest.mockResolvedValueOnce([ada])
    await type('ada')
    suggest.mockReturnValueOnce(new Promise(() => {}))
    await type('ada l')
    expect(chosen()).toBe('al87@mailhost.example')
    suggest.mockReturnValueOnce(new Promise(() => {}))
    await type('ada b')
    expect(options()).toHaveLength(0)
    suggest.mockResolvedValueOnce([ada])
    await type('ada')
    key('Enter')
    expect(field().value).toBe('al87@mailhost.example, ')
  })

  it('the list stays as it is from ↓ on: an answer still to come changes nothing under it', async () => {
    render(<Form />)
    await type('ad')
    let late: (p: readonly Suggested[]) => void = () => {}
    suggest.mockReturnValueOnce(new Promise(r => (late = r)))
    await type('ada')
    expect(options()).toHaveLength(2)
    key('ArrowDown')
    expect(chosen()).toContain('adam@example.net')
    await act(async () => late([ADA]))
    expect(key('Enter')).toBe(false)
    expect(field().value).toBe('"Berg, Adam" <adam@example.net>, ')
  })

  it('Return held down takes someone and doesn’t go on to send', async () => {
    render(<Form />)
    await type('ad')
    key('ArrowDown')
    expect(key('Enter')).toBe(false)
    expect(key('Enter', { repeat: true })).toBe(false)
    expect(key('Enter')).toBe(true)
  })

  it('↓ that asks for the list leaves the caret where it is, before others in the field', async () => {
    render(<Form />)
    await type('ad, cy@example.net', 2)
    key('Escape')
    await act(async () => expect(key('ArrowDown')).toBe(false))
    expect(options()).toHaveLength(3)
    await type('')
    expect(key('ArrowDown')).toBe(true)
  })

  it('says how many once the typing pauses, not at every letter', async () => {
    vi.useFakeTimers()
    try {
      render(<Form />)
      const heard: string[] = []
      for (const [typed, answer] of [['a', [ADA, ADAM, BARE]], ['ad', [ADA, ADAM]], ['ada', [ADA]]] as const) {
        suggest.mockResolvedValueOnce(answer)
        await type(typed)
        await act(() => vi.advanceTimersByTimeAsync(150))
        heard.push(screen.getByRole('status').textContent!)
      }
      expect(heard).toEqual(['', '', ''])
      await act(() => vi.advanceTimersByTimeAsync(1000))
      expect(screen.getByRole('status').textContent).toBe('1 person suggested. Return takes Ada Lindqvist.')
    } finally {
      vi.useRealTimers()
    }
  })

  it('Ctrl+Return or ⌘Return with one chosen is not a choice: it is the window’s', async () => {
    render(<Form />)
    await type('ad')
    key('ArrowDown')
    expect(key('Enter', { ctrlKey: true })).toBe(true)
    expect(key('Enter', { metaKey: true })).toBe(true)
    expect(field().value).toBe('ad')
  })

  it('an address typed whole isn’t suggested back, but for the name it goes with', async () => {
    render(<Form />)
    suggest.mockResolvedValueOnce([{ name: null, email: 'ada@example.org' }])
    await type('ada@example.org')
    expect(options()).toHaveLength(0)
    suggest.mockResolvedValueOnce([ADA])
    await type('Ada@example.org')
    await waitFor(() => expect(options()).toHaveLength(1))
  })

  it('an address typed whole is kept by Return: no one else is chosen for it, but its own name is', async () => {
    render(<Form />)
    suggest.mockResolvedValueOnce([ADA])
    await type('ada@example.or')
    expect(options()).toHaveLength(1)
    expect(chosen()).toBeUndefined()
    await waitFor(() => expect(screen.getByRole('status').textContent).toBe('1 person suggested. Press Down Arrow to choose.'))
    expect(key('Enter')).toBe(false)
    expect(field().value).toBe('ada@example.or')
    expect(options()).toHaveLength(0)
    suggest.mockResolvedValueOnce([ADA])
    await type('Ada@example.org')
    expect(chosen()).toContain('ada@example.org')
    expect(key('Enter')).toBe(false)
    expect(field().value).toBe('Ada Lindqvist <ada@example.org>, ')
    expect(submit).not.toHaveBeenCalled()
  })

  it('typed on to a whole address before the answer comes, the list still shown chooses no one else for it', async () => {
    render(<Form />)
    await type('ad')
    expect(chosen()).toContain('ada@example.org')
    suggest.mockReturnValueOnce(new Promise(() => {}))
    await type('ada@example.or')
    expect(options().map(o => o.querySelector('.people-text')?.textContent)).toEqual(['Ada Lindqvistada@example.org'])
    expect(chosen()).toBeUndefined()
    expect(key('Enter')).toBe(false)
    expect(field().value).toBe('ada@example.or')
  })

  it('past a comma the list of the word before is gone, and Return and Tab take no one', async () => {
    render(<Form />)
    await type('ad')
    expect(options()).toHaveLength(3)
    await type('ad, ')
    expect(options()).toHaveLength(0)
    expect(key('Tab')).toBe(true)
    key('Enter')
    expect(field().value).toBe('ad, ')
  })
})

it('in Compose, someone taken is in the draft kept', async () => {
  render(<App />)
  act(() => desk.setRoute(desk.openInstance('compose', { route: 'new' }), 'new'))
  await type('te')
  await waitFor(() => expect(screen.getByRole('listbox', { name: 'People' }).children).toHaveLength(1))
  act(() => void key('Enter'))
  expect(field().value).toBe('Tess Calder <tess@harbourside.example>, ')
  await waitFor(() => expect(drafts.items.map(d => d.to)).toEqual(['Tess Calder <tess@harbourside.example>, ']))
  cleanup()
})
