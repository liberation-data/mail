// @vitest-environment happy-dom
import { act, cleanup, createEvent, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { useState } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AddressField } from './addressField'
import type { Suggested } from './people'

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
const chosen = () => options().find(o => o.getAttribute('aria-selected') === 'true')?.textContent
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

  it('shows them under the field, name and address, with none chosen, and says how many', async () => {
    render(<Form />)
    expect(field().getAttribute('aria-expanded')).toBe('false')
    await type('ad')
    expect(options().map(o => o.getAttribute('aria-label'))).toEqual(['Ada Lindqvist, ada@example.org', 'Berg, Adam, adam@example.net', 'adventures@example.com'])
    expect([...options()[0]!.querySelectorAll('mark')].map(m => m.textContent)).toEqual(['Ad', 'ad'])
    expect(chosen()).toBeUndefined()
    expect(field().getAttribute('role')).toBe('combobox')
    expect(field().getAttribute('aria-expanded')).toBe('true')
    expect(field().getAttribute('aria-controls')).toBe(screen.getByRole('listbox').id)
    expect(field().hasAttribute('aria-activedescendant')).toBe(false)
    expect(screen.getByRole('status').textContent).toBe('3 people suggested. Press Down Arrow to choose.')
    await type('adz')
    await type('zz')
    expect(options()).toHaveLength(0)
    expect(screen.getByRole('status').textContent).toBe('')
  })

  it('↓ and ↑ go through them, and back to none; Return takes the chosen one, and goes on to the next', async () => {
    render(<Form start="bo@example.net, " />)
    await type('bo@example.net, ad')
    expect(suggest).toHaveBeenLastCalledWith('ad', ['bo@example.net'], expect.anything())
    expect(key('ArrowDown')).toBe(false)
    expect(chosen()).toContain('ada@example.org')
    expect(field().getAttribute('aria-activedescendant')).toBe(options()[0]!.id)
    key('ArrowUp')
    expect(chosen()).toBeUndefined()
    key('ArrowUp')
    expect(chosen()).toBe('adventures@example.com')
    key('ArrowUp')
    expect(key('Enter')).toBe(false)
    expect(field().value).toBe('bo@example.net, "Berg, Adam" <adam@example.net>, ')
    expect(field().selectionStart).toBe(field().value.length)
    expect(options()).toHaveLength(0)
    expect(submit).not.toHaveBeenCalled()
  })

  it('Tab takes the chosen one and stays; with none chosen, Tab and Return do as they do without a list', async () => {
    render(<Form />)
    await type('ad')
    expect(key('Tab')).toBe(true)
    expect(field().value).toBe('ad')
    expect(options()).toHaveLength(0)
    await type('ada')
    expect(key('Enter')).toBe(true)
    expect(field().value).toBe('ada')
    await type('ad')
    key('ArrowDown')
    expect(key('Tab')).toBe(false)
    expect(field().value).toBe('Ada Lindqvist <ada@example.org>, ')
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
    expect(chosen()).toContain('ada@example.org')
    suggest.mockResolvedValueOnce([ADAM])
    await type('adam')
    expect(field().value).toBe('adam')
    expect(chosen()).toBeUndefined()
    expect(key('Enter')).toBe(true)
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
    expect(chosen()).toBeUndefined()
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
})
