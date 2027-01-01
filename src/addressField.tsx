import { useEffect, useId, useImperativeHandle, useLayoutEffect, useRef, useState } from 'react'
import type { Ref } from 'react'
import { menuAction, menuSeparator, TokenField } from '@liberation-data/desk/react'
import type { MenuItem } from '@liberation-data/desk/react'
import { addressText, shownAs, suggestPeople } from './people'
import type { Suggested } from './people'
import { enteredOf, entriesOf, entryParts, fieldOf, notAddress, open, whyNot } from './addresses'
import { personAt } from './data'
import { Avatar, personTint, usePeopleKnown } from './ui'

/*
 * A field of addresses (To, Cc, Bcc, an invitation's Guests) as tokens (#671), on Desk's TokenField: each address
 * entered is one token, as in Apple Mail, with the person's name on it and the address on hover and focus. People from
 * the mail are suggested as one is typed (#152).
 *
 * NEVER A WRONG ADDRESS LOCKED IN (desk#461, the safe rule): the list opens with no one highlighted; a suggestion is
 * taken only once ↓ or ↑ has highlighted it, or by a click. Return, Tab, a comma or leaving the field with no one
 * highlighted makes a token of exactly what was typed, never a suggestion. Return never sends the message (#230).
 *
 * The field is still text to everything else: its value is the text the service reads ("Ada <ada@example.org>,
 * bo@example.net"), its tokens' entries and then the text typed that isn't a token yet, so a draft keeps a half-typed
 * address and Send reads it, and Send is there while the first address is typed. A command marked `endsEditing`
 * (Send) makes that text a token first, as typed.
 */

/** What Compose does with a field: puts the keyboard in it, or on an entry of it. */
export interface AddressFieldHandle {
  /** The keyboard to the text, after the tokens. */
  readonly focus: () => void
  /** The keyboard to [entry]'s token, else to the text: where an entry that isn't an address is. */
  readonly focusEntry: (entry: string) => void
  /** Whether the keyboard is in the field. */
  readonly hasFocus: () => boolean
  /** Puts [entries] in, as tokens, before any text typed. */
  readonly add: (entries: readonly string[]) => void
}

/** Another field a token's menu can move it to: Move to Cc. */
export interface MoveTo {
  readonly label: string
  readonly add: (entries: readonly string[]) => void
}

/** What a token says is wrong with an entry that isn't an address: still a token, in the bad colour (desk#461, rule 5). */
export const NOT_AN_ADDRESS = 'Not an email address. Choose someone from the list or type a whole address.'

/** What [entry]'s token says is wrong with it; null for an address. */
function wrongWith(entry: string): string | null {
  if (!notAddress(entry)) return null
  const why = whyNot(entry)
  return why === null ? NOT_AN_ADDRESS : `It ${why}`
}

export function AddressField({ label, value, onChange, placeholder, error, ref, suggest = suggestPeople, moveTo = [] }: {
  readonly label: string
  readonly value: string
  readonly onChange: (value: string) => void
  readonly placeholder?: string
  /** What is wrong with what is in it, or what stops it going, said below it (#235). */
  readonly error?: string | undefined
  readonly ref?: Ref<AddressFieldHandle>
  readonly suggest?: (typed: string, not: readonly string[], signal: AbortSignal) => Promise<readonly Suggested[]>
  /** The other fields a token's menu moves it to. */
  readonly moveTo?: readonly MoveTo[]
}) {
  const wrap = useRef<HTMLDivElement>(null)
  // A token's colour is its person's as they are known now (#704), mail read while the field is open included.
  usePeopleKnown()
  /** The text typed and not yet a token, as the field last said it. */
  const typed = useRef('')
  /** What this field last gave as its value, and the entries it gave it from: the value come back is those entries again. */
  const [, redraw] = useState(0)
  const last = useRef<{ readonly value: string; readonly entries: readonly string[] } | null>(null)
  /** Whether the value made elsewhere ended open, which its last token closes (entriesOf). */
  const closing = useRef(false)
  // Not a memo of the value alone: a token made of the text typed can leave the value as it was ("ada@example.org"
  // typed, then the same as a token), and the entries are new all the same.
  if (last.current?.value !== value) {
    // Made elsewhere (a reply's people, a draft, a Bcc read later): its entries, but for the text still being typed.
    const t = typed.current.trim()
    const made = t && value.trimEnd().endsWith(t) ? value.trimEnd().slice(0, -t.length) : value
    last.current = { value, entries: entriesOf(made) }
    closing.current = open(made)
  }
  const entries = last.current.entries
  const latest = useRef(entries)
  latest.current = entries
  const give = (next: readonly string[], text: string) => {
    latest.current = next
    typed.current = text
    const v = fieldOf(next, text)
    last.current = { value: v, entries: next }
    // Said each time, as the text going and its token coming are two changes in one, and may give the value it had:
    // then Compose doesn't draw again, and the field draws its new entries itself.
    onChange(v)
    redraw(n => n + 1)
  }
  // The text Compose keeps is closed as its token is, so what Send reads is what the tokens show, before any edit too.
  useLayoutEffect(() => {
    if (!closing.current) return
    closing.current = false
    give(latest.current, typed.current)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [value])

  /**
   * Who the suggestions were, by their entry: their label, by the rules for names from your contacts, kept for the
   * tokens taken from them; their second line and circle while they are suggested.
   */
  const named = useRef(new Map<string, Suggested>())
  const format = (entry: string): string => {
    const known = named.current.get(entry)
    if (known) return known.name ?? known.email
    const { name, email } = entryParts(entry)
    if (!email) return entry.trim()
    return (name && shownAs(name, email)) || email
  }

  const asking = useRef<AbortController>(undefined)
  useEffect(() => () => asking.current?.abort(), [])
  const suggestFor = async (text: string): Promise<readonly string[]> => {
    asking.current?.abort()
    const asked = (asking.current = new AbortController())
    const not = latest.current.map(e => entryParts(e).email).filter((e): e is string => e !== null)
    const t = text.trim()
    const people = (await suggest(t, not, asked.signal)).filter(p => addressText(p).toLowerCase() !== t.toLowerCase())
    for (const p of people) named.current.set(addressText(p), p)
    return people.map(addressText)
  }

  const tokenMenu = (entry: string, token: { readonly remove: () => void }): readonly MenuItem[] => {
    const email = entryParts(entry).email
    return [
      menuAction('Copy Address', () => void navigator.clipboard?.writeText(email ?? entry.trim()).catch(() => {})),
      menuAction('Remove', token.remove),
      ...(moveTo.length ? [menuSeparator(), ...moveTo.map(to => menuAction(`Move to ${to.label}`, () => {
        token.remove()
        to.add([entry])
      }))] : []),
    ]
  }

  /*
   * What is wrong is shown once (HIG §6, Token fields): a bad token's reason is under the field already, so the words
   * Compose says as Send is pressed are the text's description alone, unless a bad entry is still text, not a token.
   */
  const said = entries.some(notAddress) && !(typed.current.trim() && notAddress(typed.current))
  const input = () => wrap.current?.querySelector<HTMLInputElement>('.desk-token-input') ?? null
  // What is said below it is the text's description, and marks it wrong, as a text field's error is (#235).
  const errorId = useId()
  useLayoutEffect(() => {
    const field = input()
    if (!field) return
    if (error) {
      field.setAttribute('aria-invalid', 'true')
      field.setAttribute('aria-describedby', errorId)
    } else {
      field.removeAttribute('aria-invalid')
      field.removeAttribute('aria-describedby')
    }
  }, [error, errorId])
  useImperativeHandle(ref, () => ({
    focus: () => input()?.focus(),
    focusEntry: (entry: string) => {
      // As its token holds it: readField names an entry as written, which a token closes if it was left open.
      const at = latest.current.indexOf(entriesOf(entry)[0] ?? entry)
      const token = at < 0 ? null : wrap.current?.querySelectorAll<HTMLElement>('.desk-token[data-token-id]')[at]
      if (token) return token.focus()
      const field = input()
      field?.focus()
      field?.setSelectionRange(field.value.length, field.value.length)
    },
    hasFocus: () => Boolean(wrap.current?.contains(document.activeElement)),
    add: (more: readonly string[]) => give([...latest.current, ...more], typed.current),
  }), [])

  return (
    <div
      ref={wrap}
      className="address-field"
      // A comma or semicolon inside a quoted name, an <address> or a (comment) being typed ("Reed, Priya") is part of it, not the
      // end of a token: typed as text, which makes no token until the quote or bracket is closed.
      onKeyDownCapture={e => {
        const field = e.target as HTMLInputElement
        if ((e.key === ',' || e.key === ';') && (field.classList.contains('desk-token-input') || field.classList.contains('desk-token-edit')) && open(field.value.slice(0, field.selectionStart ?? field.value.length))) e.stopPropagation()
      }}
    >
      <TokenField<string>
        label={label}
        value={entries as string[]}
        onChange={next => give(next, typed.current)}
        onTextChange={text => give(latest.current, text)}
        parse={enteredOf}
        format={format}
        fullText={entry => entry.trim()}
        validate={wrongWith}
        suggest={suggestFor}
        suggestionDetail={entry => { const p = named.current.get(entry); return p ? detailOf(p) : undefined }}
        suggestionIcon={entry => { const p = named.current.get(entry); return p && <Avatar id={personAt(p.email)} size={24} name={p.name ?? p.email} photo={p.photo} /> }}
        // The colour of their circle (#704), so someone looks the same here as in the list. Desk makes it pale, and leaves it off a bad entry.
        tokenTint={entry => { const { email } = entryParts(entry); return email ? personTint(personAt(email)) : undefined }}
        markMatch
        tokenMenu={tokenMenu}
        placeholder={placeholder}
      />
      {error && <span id={errorId} className={said ? 'visually-hidden' : 'desk-error'}>{error}</span>}
    </div>
  )
}

/**
 * A suggestion's second line (#671): their address under their name, after what they were found by where that isn't
 * shown, as Compose's own list had it ("Mum", then "(Anna Berg) mum@example.org"); none under an address alone, which
 * would say it twice. Each part isolated, as its <bdi> did, so a name written right to left doesn't turn the address.
 */
export const detailOf = ({ name, email, foundBy }: Suggested): string =>
  !name ? '' : `${foundBy ? `(\u2068${foundBy}\u2069) ` : ''}\u2066${email}\u2069`
