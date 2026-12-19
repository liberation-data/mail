import { describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { listCount, listEmpty, ListLoading, MessageList, SearchWait } from './list'
import { ReaderEmpty } from './reader'

/* Issue #37: at start a place's list is empty until its first page comes, and must not read as "no mail" meanwhile. */

const empty = <p>Inbox is empty.</p>
const list = (loaded: boolean, searching = false) =>
  renderToStaticMarkup(
    <MessageList
      threads={[]}
      selected={null}
      onSelect={() => {}}
      actions={() => ({ leading: { label: 'Flag', run: () => {} }, trailing: { label: 'Trash', run: () => {} } }) as never}
      label="Inbox"
      onDelete={() => {}}
      empty={listEmpty({ loaded, searching, place: 'Inbox', empty })}
    />,
  )

describe('an empty list: loading or empty', () => {
  it('says the place is empty once its first page has come and holds nothing', () => {
    const out = list(true)
    expect(out).toContain('Inbox is empty.')
    expect(out).not.toContain('aria-busy')
  })

  it('while the first page is on its way, never says empty: busy, and blank for the first moment', () => {
    const out = list(false)
    expect(out).not.toContain('is empty')
    expect(out).toContain('aria-busy="true"')
    // Nothing shown before LOADING_AFTER_MS: a quick answer never flashes a spinner.
    expect(out).not.toContain('role="status"')
  })

  it('after the moment, Desk’s Loading names what is coming', () => {
    const out = renderToStaticMarkup(<ListLoading place="Inbox" after={0} />)
    expect(out).toContain('role="status"')
    expect(out).toContain('Loading Inbox')
    expect(out).not.toContain('is empty')
    // No longer busy once it speaks: a busy ancestor would hold back its status (and the slow note) from a screen reader.
    expect(out).not.toContain('aria-busy')
  })

  it('a first page that failed says so, not loading forever', () => {
    const out = renderToStaticMarkup(<>{listEmpty({ loaded: false, failed: true, searching: false, place: 'Inbox', empty })}</>)
    expect(out).toContain('Inbox couldn’t be loaded')
    expect(out).toContain('role="status"')
    expect(out).not.toContain('aria-busy')
    expect(out).not.toContain('is empty')
  })

  it('a search says what it found at once: its own wait is the search’s', () => {
    expect(list(false, true)).toContain('Inbox is empty.')
  })

  it('a search still waiting for its answer is blank for a moment, then says it is searching (#135)', () => {
    const blank = renderToStaticMarkup(<SearchWait />)
    expect(blank).toContain('aria-busy="true"')
    expect(blank).not.toContain('role="status"')
    const out = renderToStaticMarkup(<SearchWait after={0} />)
    expect(out).toContain('role="status"')
    expect(out).toContain('Searching all mail')
    expect(out).not.toContain('aria-busy')
  })

  it('a place’s count waits for its own first page: rows other places brought never make one (nor a failed page)', () => {
    // Flagged's page brought one Inbox conversation before the Inbox's own page came: no "1".
    expect(renderToStaticMarkup(<>{listCount(false, 1)}</>)).toBe('')
    expect(renderToStaticMarkup(<>{listCount(true, 1)}</>)).toContain('class="list-count"')
  })

  it('the reader beside a list still loading is blank, not "No message selected": its first row is on its way', () => {
    const reader = (waiting: boolean) => renderToStaticMarkup(<ReaderEmpty waiting={waiting} />)
    expect(reader(true)).not.toContain('No message selected')
    expect(reader(false)).toContain('No message selected')
  })
})
