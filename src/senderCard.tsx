import { useEffect, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react'
import type { PointerEvent } from 'react'
import { formatShortcut } from '@liberation-data/desk'
import { Button, Popover, useDesk } from '@liberation-data/desk/react'
import { knownPeople, ME, peopleChanged, person, subscribePeople } from './data'
import type { Message } from './data'
import { Icon } from './icons'
import { contactPhoto, savedAt, useSavedPeople } from './savedPeople'
import { brandsOf, domainsOf, nameClaim, needsHistory, shownName, showsAddress } from './senderCheck'
import type { Brands, Claim } from './senderCheck'
import { earlierMail } from './source'
import { Avatar } from './ui'

/*
 * A name in the reader (From, To, Cc, and the people at the top) stays a name, as Apple Mail's smart addresses do.
 * Its card holds the rest: the full address, Copy address, New message (to them, from the account the mail came
 * to) and Show mail from this sender. The card opens on a click, Return or Space (the name is a button), or after a
 * short hover; Escape or a press outside closes it, and focus goes back to the name. Nothing is on hover alone.
 *
 * A card opened by hover leaves focus where it was, so pointing at a name while typing takes nothing away; one
 * opened by click or key takes focus, as Desk's Popover does, and gives it back.
 */

/** How long the pointer rests on a name before its card opens, and how long it may be away before it closes. */
const HOVER_OPEN_MS = 500
const HOVER_CLOSE_MS = 300

/** What the card's buttons do, from the window that shows it. */
export interface CardActions {
  /** A new message to [address], from [account], the one the message came to (none: the thread's, or Compose's choice). */
  readonly onNewMessage: (address: string, account?: string) => void
  /** Search for mail from [address]. */
  readonly onShowFrom: (address: string) => void
}

/**
 * A person's name as a button that opens their card. `name`: the name this message gives them, when it isn't their
 * usual one. `picture` and `photo`: theirs, as this message (or the conversation, picturesOf) has them: a photo from
 * your contacts only where the message proves it is from them (#481). `ofPerson`: the name stands for the person, not
 * for a message's sender (whom it went to), so the card shows their photo in your contacts as it is. `claim`: why their
 * address is shown beside the name already (senderCheck.ts), said again in the card.
 */
export function SenderName({ id, name, picture, photo, ofPerson, actions, claim, className }: {
  readonly id: string
  readonly name?: string | undefined
  readonly picture?: string | undefined
  readonly photo?: string | undefined
  readonly ofPerson?: boolean
  readonly actions: CardActions
  readonly claim?: Claim | null
  readonly className?: string
}) {
  const p = person(id)
  const shown = name ?? p.name
  const [open, setOpen] = useState(false)
  // Opened by the pointer resting on it: it closes when the pointer leaves, and leaves focus alone.
  const hovered = useRef(false)
  const focusBefore = useRef<HTMLElement | null>(null)
  const timer = useRef<ReturnType<typeof setTimeout>>(undefined)
  useEffect(() => () => clearTimeout(timer.current), [])
  const nameButton = useRef<HTMLButtonElement | null>(null)
  const cardBox = useRef<HTMLDivElement>(null)
  // A card opened from a message's head goes below the head, not over its To line: as far below the name as the
  // head's foot is (Desk places a popover under its control; this moves it the rest of the way, and only when it
  // is below: one placed above, short of room, is clear of the lines already).
  useLayoutEffect(() => {
    const popover = cardBox.current?.closest<HTMLElement>('.desk-popover')
    const head = nameButton.current?.closest('.message-head')
    if (!open || !popover || !head || !nameButton.current) return
    const drop = head.getBoundingClientRect().bottom - nameButton.current.getBoundingClientRect().bottom
    popover.style.setProperty('--sender-card-drop', `${Math.max(0, Math.round(drop))}px`)
  }, [open])

  const later = (ms: number, f: () => void) => {
    clearTimeout(timer.current)
    timer.current = setTimeout(f, ms)
  }
  const hoverIn = (e: PointerEvent) => {
    if (e.pointerType !== 'mouse') return
    if (open) return clearTimeout(timer.current)
    later(HOVER_OPEN_MS, () => {
      hovered.current = true
      const active = document.activeElement
      focusBefore.current = active instanceof HTMLElement && active !== document.body ? active : null
      setOpen(true)
    })
  }
  const hoverOut = (e: PointerEvent) => {
    if (e.pointerType !== 'mouse') return
    if (!open) return clearTimeout(timer.current)
    if (hovered.current) later(HOVER_CLOSE_MS, () => setOpen(false))
  }
  // A card opened by hover gives focus straight back: the Popover has just moved it in (its effect runs first).
  useEffect(() => {
    if (open && hovered.current) {
      if (focusBefore.current) focusBefore.current.focus({ preventScroll: true })
      else if (document.activeElement instanceof HTMLElement) document.activeElement.blur()
    }
    if (!open) hovered.current = false
  }, [open])

  const change = (next: boolean) => {
    clearTimeout(timer.current)
    setOpen(next)
  }

  // You: your own address is the account's, not a card's to show.
  if (id === ME) return <span className={className}>{name ?? 'Me'}</span>

  return (
    <Popover
      open={open}
      onOpenChange={change}
      label={`${shown}, ${p.email || 'no address'}`}
      trigger={props => (
        <button
          {...props}
          ref={element => {
            props.ref.current = element
            nameButton.current = element
          }}
          type="button"
          className={['sender-name', className].filter(Boolean).join(' ')}
          data-open={open || undefined}
          onPointerEnter={hoverIn}
          onPointerLeave={hoverOut}
          onClick={() => {
            // A click on a name whose card hover opened keeps it open, now as if clicked: it stays until dismissed.
            if (open && hovered.current) {
              hovered.current = false
              clearTimeout(timer.current)
              return
            }
            props.onClick()
          }}
        >
          {shown}
        </button>
      )}
    >
      <div ref={cardBox} className="sender-card" onPointerEnter={() => open && clearTimeout(timer.current)} onPointerLeave={hoverOut}>
        <Card id={id} name={shown} picture={picture} photo={photo} ofPerson={ofPerson ?? false} actions={actions} claim={claim ?? null} close={() => change(false)} />
      </div>
    </Popover>
  )
}

/** The card's words, buttons and a status line that says Copied aloud. */
function Card({ id, name, picture, photo, ofPerson, actions, claim, close }: {
  readonly id: string
  readonly name: string
  readonly picture: string | undefined
  readonly photo: string | undefined
  readonly ofPerson: boolean
  readonly actions: CardActions
  readonly claim: Claim | null
  readonly close: () => void
}) {
  const p = person(id)
  const address = p.email
  useSavedPeople(true)
  const own = savedName(name, address)
  const desk = useDesk()
  const addressText = useRef<HTMLParagraphElement>(null)
  const [copied, setCopied] = useState<'idle' | 'copied' | 'select'>('idle')
  const reset = useRef<ReturnType<typeof setTimeout>>(undefined)
  useEffect(() => () => clearTimeout(reset.current), [])

  // As Desk's own copy buttons: the clipboard, else the address selected for the person to copy.
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(address)
      setCopied('copied')
      clearTimeout(reset.current)
      reset.current = setTimeout(() => setCopied('idle'), 2000)
    } catch {
      const selection = window.getSelection()
      if (addressText.current && selection) selection.selectAllChildren(addressText.current)
      setCopied('select')
    }
  }

  return (
    <>
      <div className="sender-card-who">
        <Avatar id={id} size={40} name={name} picture={picture} photo={photo ?? (ofPerson ? contactPhoto(id) : undefined)} />
        <div>
          <p className="sender-card-name">{name}</p>
          <p className="sender-card-address" ref={addressText}>{shownName(address) || 'No address'}</p>
          {own && <p className="sender-card-saved">In your contacts as {own}</p>}
        </div>
      </div>
      {claim && <p className="sender-card-why">{why(claim, shownName(address))}</p>}
      <div className="sender-card-actions">
        <Button disabled={!address} onClick={() => void copy()}>
          {copied === 'copied' ? 'Copied' : copied === 'select' ? `Press ${formatShortcut('mod+c')}` : 'Copy address'}
        </Button>
        <Button disabled={!address} onClick={() => { close(); actions.onNewMessage(address) }}>New message</Button>
        <Button disabled={!address} onClick={() => { close(); actions.onShowFrom(address) }}>Show mail from this sender</Button>
        <Button intent="quiet" onClick={() => { close(); desk.open('person', { route: id }) }}>Open person page</Button>
      </div>
      <span className="visually-hidden" role="status">
        {copied === 'copied' ? 'Copied' : copied === 'select' ? `Selected. Press ${formatShortcut('mod+c')} to copy.` : ''}
      </span>
    </>
  )
}

/** What the person calls whoever has [address] in their address book (#499), when it isn't the [name] shown already; null: that, or no one. */
export function savedName(name: string, address: string): string | null {
  const saved = shownName(savedAt(address)?.name ?? '').trim()
  return saved && saved.toLowerCase() !== name.trim().toLowerCase() ? saved : null
}

/** Why the address shows beside the name, in a sentence for the card. */
function why(claim: Claim, address: string): string {
  const domain = address.slice(address.lastIndexOf('@') + 1)
  switch (claim.kind) {
    case 'address': return `The name is another address, ${claim.named}. This came from ${address}.`
    case 'domain': return `The name says ${claim.named}, but this came from ${domain}, and nothing came from this address before.`
    case 'brand': return `Mail with this name came from ${claim.named} before. This came from ${domain}, which hasn’t written before.`
  }
}

/** The brands mail has come from, for `nameClaim`: every sender's domain this window knows, kept as mail comes. */
export function useBrands(): Brands {
  const known = useSyncExternalStore(subscribePeople, peopleChanged, peopleChanged)
  return useMemo(() => brandsOf(domainsOf(knownPeople().map(p => p.email).filter(Boolean))), [known])
}

/** Copies of one message in two accounts arrive a moment apart: mail this close before it is not "earlier". */
const SAME_MESSAGE_MS = 2 * 60_000

/**
 * Why this message's sender address shows beside their name (senderCheck.ts), or null. Rule (b) waits for whether
 * the sender is new (`earlierMail`), and shows nothing while that is unknown.
 */
export function useSenderClaim(m: Message, brands: Brands): Claim | null {
  const p = person(m.from)
  const address = m.from === ME ? '' : p.email
  const name = m.fromName ?? p.name
  const claim = useMemo(() => (address ? nameClaim(name, address, brands) : null), [name, address, brands])
  const asks = needsHistory(claim)
  const [earlier, setEarlier] = useState<{ key: string; n: number | null } | null>(null)
  const key = `${address} ${m.at}`
  useEffect(() => {
    if (!asks) return
    let live = true
    const before = new Date(Date.parse(m.at) - SAME_MESSAGE_MS).toISOString()
    void earlierMail(address, before).then(n => live && setEarlier({ key, n }))
    return () => {
      live = false
    }
  }, [asks, address, m.at, key])
  const n = earlier?.key === key ? earlier.n : null
  return showsAddress(claim, n === null ? undefined : n === 0) ? claim : null
}

/** "Sent from <address>" beside a name, in the warning colour with its sign: the address the name doesn't say. */
export function SentFrom({ address }: { readonly address: string }) {
  return (
    <span className="sent-from">
      <Icon name="warning" size={14} />
      <span>Sent from {shownName(address)}</span>
    </span>
  )
}
