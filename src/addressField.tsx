import { useEffect, useId, useImperativeHandle, useLayoutEffect, useRef, useState } from 'react'
import type { KeyboardEvent, Ref } from 'react'
import { createPortal } from 'react-dom'
import { TextField } from '@liberation-data/desk/react'
import { addressesIn, addressText, isTyped, marked, suggestPeople, taking, typingAt } from './people'
import type { Suggested } from './people'
import { knownPeople } from './data'
import { Avatar } from './ui'

/*
 * A field of addresses (To, Cc) that suggests people from the mail as one is typed (#152): a combobox, as ARIA has it,
 * over Desk's TextField, with Desk's pop-up list. The field keeps the keyboard and stays plain text. As in Apple Mail, the
 * first one shown is chosen, and Return or Tab takes whoever is chosen; ↓ and ↑ choose another, or none. An address
 * typed whole is kept as typed: no one is chosen for it but that address itself, with its name. Return in the field
 * never sends the message (#230): with the list showing it takes the one chosen, or only closes the list.
 */

/** How far the list keeps from its field and from the window's edges. */
const GAP = 4
const MARGIN = 8
/** How long the typing rests before the count is read out. */
const PAUSE = 600
/** Less room than this below, and more above: the list goes above. */
const ENOUGH = 120

interface Found {
  readonly people: readonly Suggested[]
  readonly typed: string
}

export function AddressField({ label, value, onChange, placeholder, error, ref, suggest = suggestPeople }: {
  readonly label: string
  readonly value: string
  readonly onChange: (value: string) => void
  readonly placeholder?: string
  /** What is wrong with what is in it, or what stops it going, said beside it (#235). */
  readonly error?: string | undefined
  /** The field itself, for Compose to take the keyboard to. */
  readonly ref?: Ref<HTMLInputElement>
  readonly suggest?: (typed: string, not: readonly string[], signal: AbortSignal) => Promise<readonly Suggested[]>
}) {
  const id = useId()
  const input = useRef<HTMLInputElement>(null)
  useImperativeHandle(ref, () => input.current!, [])
  const list = useRef<HTMLUListElement>(null)
  const [found, setFound] = useState<Found | null>(null)
  /**
   * The address of the one chosen: it stays chosen if it is in the next answer too. Null: none, chosen with ↓ or ↑.
   * Undefined: the person hasn't chosen, and the first shown is (`first`).
   */
  const [chosen, setChosen] = useState<string | null | undefined>(undefined)
  const asking = useRef<AbortController>(undefined)
  /** Where the caret was when it was last typed in: moved since, the list is of something else. */
  const typedAt = useRef(0)
  const people = found?.people ?? []
  const active = chosen === undefined ? first(people, found?.typed ?? '') : people.findIndex(p => p.email === chosen)

  const close = () => {
    asking.current?.abort()
    setFound(null)
    setChosen(undefined)
  }
  useEffect(() => () => asking.current?.abort(), [])
  /** Shows [people] for what was [typed]; someone chosen and not among them is chosen no more, and the first is again. */
  const show = (people: readonly Suggested[], typed: string) => {
    setFound(people.length ? { people, typed } : null)
    setChosen(was => (people.some(p => p.email === was) ? was : undefined))
  }

  const ask = async (text: string, caret: number) => {
    asking.current?.abort()
    typedAt.current = caret
    const at = typingAt(text, caret)
    if (!at) return close()
    const asked = (asking.current = new AbortController())
    // Until the answer, only those of the list who are still who is typed: Return takes no one else.
    show(people.filter(p => isTyped(p, at.typed)), at.typed)
    const answer = (await suggest(at.typed, addressesIn(text, at), asked.signal)).filter(p => addressText(p).toLowerCase() !== at.typed.toLowerCase())
    if (!asked.signal.aborted) show(answer, at.typed)
  }

  /** Where the caret goes once the text taken is in the field. */
  const caret = useRef<number | null>(null)
  useLayoutEffect(() => {
    if (caret.current !== null) input.current?.setSelectionRange(caret.current, caret.current)
    caret.current = null
  }, [value])
  /** Whether the text is going in, and not being typed. */
  const inserting = useRef(false)
  const take = (who: Suggested) => {
    const field = input.current
    const at = field && typingAt(field.value, field.selectionStart ?? field.value.length)
    close()
    if (!field || !at) return
    const put = taking(field.value, at, who)
    field.focus()
    field.setSelectionRange(put.from, put.to)
    caret.current = put.caret
    // As if typed, so the browser's Undo takes it back.
    inserting.current = true
    const typed = typeof document.execCommand === 'function' && document.execCommand('insertText', false, put.text)
    inserting.current = false
    if (!typed) onChange(field.value.slice(0, put.from) + put.text + field.value.slice(put.to))
  }

  const open = people.length > 0
  const onKeyDown = (e: KeyboardEvent) => {
    // A key that ends or steps through an input method's own list is that list's.
    if (e.nativeEvent.isComposing || e.keyCode === 229 || e.ctrlKey || e.metaKey || e.altKey || e.shiftKey) return
    // Return held down took someone: it doesn't go on to take another, nor to anything else.
    if (e.key === 'Enter' && e.repeat) return e.preventDefault()
    const step = e.key === 'ArrowDown' ? 1 : e.key === 'ArrowUp' ? -1 : 0
    if (!open) {
      const field = input.current
      if (step !== 1 || !field || !typingAt(field.value, field.selectionStart ?? 0)) return
      // Else it takes the caret to the field's end.
      e.preventDefault()
      void ask(field.value, field.selectionStart ?? 0)
      return
    }
    if (step) {
      e.preventDefault()
      // The list stays as it is from here: an answer still to come would change it under the one chosen.
      asking.current?.abort()
      // Round through none chosen, which is back to what was typed.
      const next = (active + 1 + step + people.length + 1) % (people.length + 1)
      setChosen(people[next - 1]?.email ?? null)
    } else if (e.key === 'Enter' || e.key === 'Tab') {
      // Return with no one chosen only closes the list: the field keeps what was typed, and the Return goes no further.
      if (e.key === 'Enter') e.preventDefault()
      if (active < 0) return close()
      e.preventDefault()
      take(people[active]!)
    }
  }

  /*
   * Escape, and Close window in the desktop app (app.tsx, which gives it to the document), close the list and not the
   * window under it: as Desk's own layers do, heard before anything else. So does a press anywhere else.
   */
  useEffect(() => {
    if (!open) return
    const onEscape = (e: globalThis.KeyboardEvent) => {
      if (e.key !== 'Escape' || e.isComposing) return
      e.preventDefault()
      e.stopPropagation()
      close()
    }
    const onPress = (e: PointerEvent) => {
      if (!list.current?.contains(e.target as Node) && e.target !== input.current) close()
    }
    document.addEventListener('keydown', onEscape, true)
    document.addEventListener('pointerdown', onPress, true)
    return () => {
      document.removeEventListener('keydown', onEscape, true)
      document.removeEventListener('pointerdown', onPress, true)
    }
  }, [open])

  // Drawn in the body, over the window, as Desk's popovers are: Compose's fields scroll in a short window, and would cut
  // it. Held in the window all the same, where there is room for it, and follows the field.
  useLayoutEffect(() => {
    if (!open) return
    const place = () => {
      const box = input.current?.getBoundingClientRect()
      const panel = list.current
      if (!box || !panel) return
      const frame = input.current!.closest('[data-desk-window]')?.getBoundingClientRect()
      const top = Math.max(frame?.top ?? 0, 0) + MARGIN
      const bottom = Math.min(frame?.bottom ?? innerHeight, innerHeight) - MARGIN
      const below = bottom - box.bottom - GAP
      const above = box.top - GAP - top
      const up = below < ENOUGH && above > below
      Object.assign(panel.style, {
        left: `${box.left}px`,
        width: `${box.width}px`,
        maxHeight: `${Math.max(up ? above : below, 0)}px`,
        top: up ? 'auto' : `${box.bottom + GAP}px`,
        bottom: up ? `${innerHeight - box.top + GAP}px` : 'auto',
      })
    }
    place()
    const onScroll = (e: Event) => {
      if (e.target !== list.current) place()
    }
    addEventListener('resize', place)
    document.addEventListener('scroll', onScroll, true)
    return () => {
      removeEventListener('resize', place)
      document.removeEventListener('scroll', onScroll, true)
    }
  }, [open, found])
  useEffect(() => {
    if (active >= 0) list.current?.children[active]?.scrollIntoView?.({ block: 'nearest' })
  }, [active])

  /** How many, and who Return takes, read out once the typing rests rather than at every letter. */
  const [said, setSaid] = useState('')
  const count = people.length
  const taken = useRef<Suggested | undefined>(undefined)
  taken.current = people[active]
  useEffect(() => {
    if (!count) return setSaid('')
    const rests = setTimeout(() => {
      const who = taken.current
      setSaid(`${count} ${count === 1 ? 'person' : 'people'} suggested. ${who ? `Return takes ${who.name ?? who.email}${count > 1 ? '; Down Arrow chooses another' : ''}.` : 'Press Down Arrow to choose.'}`)
    }, PAUSE)
    return () => clearTimeout(rests)
  }, [count, found])

  return (
    <>
      <TextField
        ref={input}
        label={label}
        value={value}
        placeholder={placeholder}
        error={error}
        role="combobox"
        aria-autocomplete="list"
        aria-expanded={open}
        aria-controls={open ? `${id}-people` : undefined}
        aria-activedescendant={active >= 0 ? `${id}-${active}` : undefined}
        autoComplete="off"
        onChange={e => {
          onChange(e.target.value)
          if (!inserting.current) void ask(e.target.value, e.target.selectionStart ?? e.target.value.length)
        }}
        onKeyDown={onKeyDown}
        onSelect={e => {
          if (e.currentTarget.selectionStart !== typedAt.current) close()
        }}
        onBlur={close}
      />
      {open && createPortal(
        <ul
          ref={list}
          id={`${id}-people`}
          role="listbox"
          aria-label="People"
          className="desk-popup-list people-list"
          // The field keeps the keyboard.
          onMouseDown={e => e.preventDefault()}
        >
          {people.map((p, i) => (
            <li
              key={p.email}
              id={`${id}-${i}`}
              role="option"
              aria-selected={i === active}
              aria-label={[p.name, p.foundBy, p.email].filter(Boolean).join(', ')}
              className="desk-popup-option"
              data-active={i === active || undefined}
              onClick={() => take(p)}
            >
              {/* Their photo in your contacts (#481), else their initials: the address book's own, not a message's claim. */}
              <Avatar id={personAt(p.email)} size={28} name={p.name ?? p.email} photo={p.photo} />
              <span className="people-text">
                {p.name && (
                  // Runs, and is cut, the way the name itself does: nothing around it that would hide which that is.
                  <bdi className="people-name">
                    <Marked text={p.name} typed={found!.typed} />
                    {p.foundBy && <span className="desk-help people-found"> (<bdi><Marked text={p.foundBy} typed={found!.typed} /></bdi>)</span>}
                  </bdi>
                )}
                <bdi dir="ltr" className={p.name ? 'desk-help people-address' : 'people-address'}><Marked text={p.email} typed={found!.typed} address /></bdi>
              </span>
            </li>
          ))}
        </ul>,
        document.body,
      )}
      <span className="visually-hidden" role="status">{said}</span>
    </>
  )
}

/** Whose circle a suggestion has: the one the mail knows at the address (the made-up mail's people have ids of their own), else the address. */
const personAt = (email: string): string => knownPeople().find(p => p.email.toLowerCase() === email.toLowerCase())?.id ?? email

/** An address as typed whole: "ada@example.org", with a dot in its domain. */
const WHOLE = /^[^\s@<>",;]+@[^\s@<>",;.]+(\.[^\s@<>",;.]+)+$/

/**
 * Who is chosen until the person chooses: the first, as Apple Mail's list has it. For an address typed whole, only
 * that address (shown for the name that goes with it); else none, so Return keeps what was typed.
 */
export function first(people: readonly Suggested[], typed: string): number {
  if (!WHOLE.test(typed)) return people.length ? 0 : -1
  return people.findIndex(p => p.email.toLowerCase() === typed.toLowerCase())
}

const Marked = ({ text, typed, address }: { readonly text: string; readonly typed: string; readonly address?: boolean }) =>
  marked(text, typed, address).map((p, i) => (p.mark ? <mark key={i}>{p.text}</mark> : p.text))
