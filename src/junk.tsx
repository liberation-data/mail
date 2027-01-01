import { useSyncExternalStore } from 'react'
import type { MouseEvent as ReactMouseEvent } from 'react'
import { Alert } from '@liberation-data/desk/react'

/*
 * Mail in Junk (#850): what the provider filed there, or the person did. A message there never loads pictures from the
 * web, whatever Settings says, and a link in it opens only once its real address has been shown.
 */

/** The whole address of the link an event is on, in the window or a message's frame; null for none, or one within the page. */
export function linkAt(target: EventTarget | null): string | null {
  // By what it can do, not its class: an element of a frame is of that frame's own.
  let link = (target as Element | null)?.closest?.('a, area')
  // A drawing's link (SVG) may have the older name for it.
  const address = () => link?.getAttribute('href') ?? link?.getAttribute('xlink:href')
  // A named place (an <a> with no address) may be inside a link, in a table's cell: a click there opens the link.
  while (link && address() == null) link = link.parentElement?.closest('a, area')
  const said = address()
  if (!link || !said || said.trim().startsWith('#')) return null
  try {
    // Read as the browser will: spaces and line breaks inside it dropped, letters of other alphabets in a site's name spelt out.
    const url = new URL(said, link.baseURI)
    return ['http:', 'https:', 'mailto:'].includes(url.protocol) ? url.href : null
  } catch {
    return null
  }
}

/** Takes a click (the middle button's too) on a link, and gives its address to [ask] in place of opening it. */
export const askFirst = (ask: (href: string) => void) => (e: MouseEvent | ReactMouseEvent): void => {
  const href = linkAt(e.target)
  // The right button opens nothing.
  if (href === null || e.button === 2) return
  e.preventDefault()
  ask(href)
}

/** What is asked about [href]: its site by name, which a long address can hide. */
export const asksOf = (href: string): string => (href.startsWith('mailto:') ? 'Open this email link?' : `Open ${new URL(href).host}?`)

/** Asks before a link in Junk is opened, its whole address shown. Return doesn't open it: the focus is on Cancel. */
export function LinkAlert({ href, onDone }: { readonly href: string | null; readonly onDone: () => void }) {
  return (
    <Alert
      open={href !== null}
      title={href === null ? '' : asksOf(href)}
      message={href !== null && (
        <>
          This message is in Junk, so its link may not go where it says. It goes to:
          <span className="junk-link" dir="ltr">{href}</span>
        </>
      )}
      confirmLabel="Open link"
      destructive
      onCancel={onDone}
      onConfirm={() => {
        onDone()
        if (href !== null) window.open(href, '_blank', 'noopener,noreferrer')
      }}
    />
  )
}

// ---- the menu bar's word for Move to Inbox ------------------------------------------------------------------------

const windows = new Set<string>()
const listeners = new Set<() => void>()
let version = 0

/** The Mail window [id] has a conversation in Junk chosen, or no longer does (or has closed: [on] false). */
export function setJunkChosen(id: string, on: boolean): void {
  if (on === windows.has(id)) return
  if (on) windows.add(id)
  else windows.delete(id)
  version++
  for (const l of listeners) l()
}

/** Whether the window [id] has one chosen. */
export const junkChosen = (id: string | null | undefined): boolean => Boolean(id && windows.has(id))

/** Drawn again as that changes in any window. */
export const useJunkChosen = (): number =>
  useSyncExternalStore(
    l => {
      listeners.add(l)
      return () => listeners.delete(l)
    },
    () => version,
    () => version,
  )
