import { describe, expect, it } from 'vitest'
import { anchorLeaving, anchorOn, listKey, opening, placeId, placeOfId, selectedIn, settled, unchosen } from './selection'

const inbox = listKey('inbox', '', 'all', false)
/** The window starting on its Inbox. */
const start = opening(unchosen, inbox)

describe('selectedIn', () => {
  it('keeps the chosen conversation while the list has it, wherever it moved', () => {
    const anchor = anchorOn('b', inbox)
    expect(selectedIn(['a', 'b', 'c'], anchor, inbox)).toBe('b')
    expect(selectedIn(['x', 'a', 'c', 'b'], anchor, inbox)).toBe('b')
  })

  it('selects the one below after the person takes the chosen one out (Trash, Archive), as Apple Mail does', () => {
    const anchor = anchorLeaving(['a', 'b', 'c'], anchorOn('b', inbox), inbox)
    expect(selectedIn(['a', 'c'], anchor, inbox)).toBe('c')
  })

  it('selects the new last row when the person takes the last one out', () => {
    const anchor = anchorLeaving(['a', 'b', 'c'], anchorOn('c', inbox), inbox)
    expect(selectedIn(['a', 'b'], anchor, inbox)).toBe('b')
  })

  it('selects nothing when the chosen one leaves for another reason (archived on another device), never another', () => {
    const anchor = anchorOn('b', inbox)
    expect(selectedIn(['a', 'c'], anchor, inbox)).toBeNull()
    expect(selectedIn(['a', 'b'], anchorOn('c', inbox), inbox)).toBeNull()
  })

  it('slides once: when the one slid to leaves by sync as well, nothing is selected', () => {
    const anchor = anchorLeaving(['a', 'b', 'c', 'd'], anchorOn('b', inbox), inbox)
    expect(selectedIn(['a', 'c', 'd'], anchor, inbox)).toBe('c')
    expect(selectedIn(['a', 'd'], anchor, inbox)).toBeNull()
  })

  it('keeps the chosen conversation as new mail arrives above it', () => {
    const anchor = anchorOn('a', inbox)
    expect(selectedIn(['n', 'a', 'b'], anchor, inbox)).toBe('a')
    expect(selectedIn(['m', 'n', 'a', 'b'], anchor, inbox)).toBe('a')
  })

  it('selects nothing in an empty list', () => {
    expect(selectedIn([], anchorOn('a', inbox), inbox)).toBeNull()
  })

  it('selects it again when Undo puts it back', () => {
    const anchor = anchorLeaving(['a', 'b', 'c'], anchorOn('b', inbox), inbox)
    expect(selectedIn(['a', 'c'], anchor, inbox)).toBe('c')
    expect(selectedIn(['a', 'b', 'c'], anchor, inbox)).toBe('b')
  })

  it('starts a place the person opens on its first row', () => {
    const archive = listKey('archive', '', 'all', false)
    expect(selectedIn(['p', 'q'], opening(anchorOn('c', inbox), archive), archive)).toBe('p')
  })

  it('picks no first row of a list the person did not open', () => {
    expect(selectedIn(['p', 'q'], anchorOn('c', inbox), listKey('archive', '', 'all', false))).toBeNull()
  })

  it('keeps the chosen conversation in a different list that has it', () => {
    const anchor = anchorOn('b', inbox)
    expect(selectedIn(['b', 'z'], anchor, listKey('inbox', '', 'all', true))).toBe('b')
  })

  it('selects the one below a conversation chosen far down the list, not the first row', () => {
    const anchor = anchorLeaving(['a', 'b', 'c', 'd'], anchorOn('c', inbox), inbox)
    expect(anchor.next).toBe('d')
    expect(selectedIn(['a', 'b', 'd'], anchor, inbox)).toBe('d')
  })

  it('starts a list filtered to unread with nothing, so filtering reads nothing', () => {
    const anchor = anchorOn('c', inbox)
    expect(selectedIn(['a', 'b'], anchor, listKey('inbox', '', 'all', true))).toBeNull()
  })

  it('picks nothing new when the unread filter is turned off', () => {
    const unread = listKey('inbox', '', 'all', true)
    const anchor = anchorOn('b', unread)
    expect(selectedIn(['x', 'a', 'y'], anchor, inbox)).toBeNull()
    expect(selectedIn(['x', 'b', 'y'], anchor, inbox)).toBe('b')
  })

  it('still selects the one below in a list filtered to unread', () => {
    const unread = listKey('inbox', '', 'all', true)
    const anchor = anchorLeaving(['a', 'b', 'c'], anchorOn('b', unread), unread)
    expect(selectedIn(['a', 'c'], anchor, unread)).toBe('c')
  })

  it('starts on the first row with nothing chosen yet', () => {
    expect(selectedIn(['a', 'b'], start, inbox)).toBe('a')
  })

  it('starts an unread list with nothing, even with nothing chosen yet', () => {
    const unread = listKey('inbox', '', 'all', true)
    expect(selectedIn(['a', 'b'], opening(unchosen, unread), unread)).toBeNull()
  })
})

describe('anchorOn', () => {
  it('names the conversation and its list, with nothing to slide to', () => {
    expect(anchorOn('c', inbox)).toEqual({ id: 'c', list: inbox, next: null, first: false, behind: null })
  })
})

describe('the window starting (issue #36)', () => {
  it('starts on the first row, and new mail arriving at the top never takes the selection', () => {
    const first = selectedIn(['a', 'b'], start, inbox)
    expect(first).toBe('a')
    const anchor = settled(['a', 'b'], start, inbox)
    expect(anchor).toEqual(anchorOn('a', inbox))
    expect(selectedIn(['n', 'a', 'b'], anchor, inbox)).toBe('a')
    expect(selectedIn(['m', 'n', 'a', 'b'], settled(['n', 'a', 'b'], anchor, inbox), inbox)).toBe('a')
  })

  it('starts on a real conversation id, not a demo id the list lacks', () => {
    // Real mail: the demo's conversation is not in the list; the first row is chosen by id, not by position.
    const demo = anchorOn('t-banksia', inbox)
    expect(selectedIn(['a', 'b'], demo, inbox)).toBeNull()
    expect(settled(['a', 'b'], start, inbox).id).toBe('a')
  })

  it('selects nothing while the first page is still to come, then its first row', () => {
    expect(selectedIn([], start, inbox, true)).toBeNull()
    expect(settled([], start, inbox, true)).toBe(start)
    expect(settled(['a'], start, inbox).id).toBe('a')
  })

  it('opens an empty list as that list: mail arriving in it later is not selected (Inbox Zero overnight)', () => {
    const anchor = settled([], start, inbox)
    expect(selectedIn(['n'], anchor, inbox)).toBeNull()
    const trash = listKey('trash', '', 'all', false)
    const there = settled([], opening(anchorOn('b', inbox), trash), trash)
    expect(selectedIn(['n'], there, trash)).toBeNull()
    // Back in the Inbox, its conversation is still the chosen one.
    expect(selectedIn(['a', 'b'], there, inbox)).toBe('b')
  })

  it('picks no first row of a search, before or after its results come, so typing reads nothing', () => {
    const search = listKey('inbox', 'invoice', 'all', false)
    expect(selectedIn(['local', 'other'], anchorOn('b', inbox), search)).toBeNull()
    expect(selectedIn(['b', 'other'], anchorOn('b', inbox), search)).toBe('b')
    expect(settled(['local'], anchorOn('b', inbox), search)).toEqual({ ...anchorOn('b', search), behind: anchorOn('b', inbox) })
    expect(selectedIn(['found', 'local'], anchorOn('b', search), search)).toBeNull()
    // A search window opens on its search: nothing.
    expect(selectedIn(['top'], opening(unchosen, search), search)).toBeNull()
    // Each keystroke is a new search: none of them reads its top hit.
    for (const words of ['i', 'in', 'from:bob'])
      expect(selectedIn(['top', 'next'], anchorOn(null, listKey('inbox', words.slice(0, -1), 'all', false)), listKey('inbox', words, 'all', false))).toBeNull()
  })

  it('starts a search with nothing chosen, and keeps what the person then chooses in it', () => {
    const search = listKey('inbox', 'from:bob', 'all', false)
    const opened = settled(['p', 'q'], opening(unchosen, search), search)
    expect(opened).toEqual(anchorOn(null, search))
    expect(selectedIn(['n', 'p', 'q'], opened, search)).toBeNull()
    // ↓ or a click chooses a result; Trash in the search then goes on to the one below.
    expect(selectedIn(['n', 'p', 'q'], anchorOn('p', search), search)).toBe('p')
    expect(selectedIn(['n', 'q'], anchorLeaving(['n', 'p', 'q'], anchorOn('p', search), search), search)).toBe('q')
  })

  it('starts an unread list with nothing, and stays so as mail arrives', () => {
    const unread = listKey('inbox', '', 'all', true)
    const opened = opening(unchosen, unread)
    expect(selectedIn(['a', 'b'], opened, unread)).toBeNull()
    expect(settled(['a', 'b'], opened, unread)).toEqual(anchorOn(null, unread))
    expect(selectedIn(['n', 'a', 'b'], settled(['a', 'b'], opened, unread), unread)).toBeNull()
  })

  it('keeps the first row of another place it went to as mail arrives there', () => {
    const trash = listKey('trash', '', 'all', false)
    const anchor = settled(['x', 'y'], opening(anchorOn('b', inbox), trash), trash)
    expect(anchor).toEqual(anchorOn('x', trash))
    expect(selectedIn(['n', 'x', 'y'], anchor, trash)).toBe('x')
  })

  it('picks nothing when Unread Only, turned on in another place, is turned off', () => {
    const unread = listKey('inbox', '', 'all', true)
    const anchor = settled(['a', 'b'], anchorOn('x', listKey('trash', '', 'all', false)), unread)
    expect(selectedIn(['a', 'b'], anchor, unread)).toBeNull()
    expect(selectedIn(['a', 'b', 'c'], anchor, inbox)).toBeNull()
  })

  it('picks nothing when Unread Only, turned on in another place with no unread mail, is turned off', () => {
    const unread = listKey('inbox', '', 'all', true)
    const anchor = settled([], anchorOn('x', listKey('trash', '', 'all', false)), unread)
    expect(selectedIn(['a', 'b'], anchor, inbox)).toBeNull()
  })
})

describe('a list the window went to on its own (an account signing out, a search cleared)', () => {
  const ada = listKey(placeId('inbox', 'ada@example.org'), '', 'all', false)

  it('picks no first row, now or as mail arrives, even while the opened list was still to come', () => {
    for (const chosen of [opening(unchosen, ada), anchorOn('x', ada), anchorLeaving(['x', 'y'], anchorOn('x', ada), ada)]) {
      expect(selectedIn(['a', 'b'], chosen, inbox)).toBeNull()
      for (const pending of [false, true]) {
        const anchor = settled(['a', 'b'], chosen, inbox, pending)
        expect(selectedIn(['n', 'a', 'b'], anchor, inbox)).toBeNull()
      }
    }
  })

  it('keeps the chosen conversation when every account’s list has it', () => {
    expect(selectedIn(['a', 'x'], settled(['a', 'x'], anchorOn('x', ada), inbox), inbox)).toBe('x')
  })
})

describe('settled', () => {
  it('lets go of the slide once the conversation stays (Flag, a change refused), so a later sync takes nothing', () => {
    const anchor = anchorLeaving(['a', 'b', 'c'], anchorOn('b', inbox), inbox)
    const kept = settled(['a', 'b', 'c'], anchor, inbox)
    expect(kept).toEqual(anchorOn('b', inbox))
    expect(selectedIn(['a', 'c'], kept, inbox)).toBeNull()
  })

  it('keeps the slide while the conversation is out, so Undo selects it again', () => {
    const anchor = anchorLeaving(['a', 'b', 'c'], anchorOn('b', inbox), inbox)
    expect(settled(['a', 'c'], anchor, inbox)).toBe(anchor)
  })

  it('is the same anchor when there is nothing to settle', () => {
    const anchor = anchorOn('b', inbox)
    expect(settled(['a', 'b'], anchor, inbox)).toBe(anchor)
    expect(settled(['a'], anchor, inbox)).toBe(anchor)
  })
})

describe('selectedIn, edges', () => {
  it('selects nothing when nothing was chosen in this list', () => {
    expect(selectedIn(['a', 'b'], anchorOn(null, inbox), inbox)).toBeNull()
  })

  it('selects nothing in an empty unread list', () => {
    expect(selectedIn([], anchorOn('a', inbox), listKey('inbox', '', 'all', true))).toBeNull()
  })

  it('starts a search with nothing, whatever its words, and keeps a chosen conversation it holds', () => {
    const anchor = anchorOn('b', inbox)
    expect(selectedIn(['p', 'q'], anchor, listKey('inbox', 'unread:true', 'all', true))).toBeNull()
    expect(selectedIn(['p', 'b'], anchor, listKey('inbox', 'photos', 'media', false))).toBe('b')
  })
})

describe('selectedIn, moving between lists', () => {
  const unread = listKey('inbox', '', 'all', true)
  const search = listKey('inbox', 'photos', 'all', false)

  it('starts another place the person opens on its first row', () => {
    const trash = listKey('trash', '', 'all', false)
    expect(selectedIn(['x', 'y'], opening(anchorOn('b', inbox), trash), trash)).toBe('x')
  })

  it('starts a place on its first row when the person opens it from a search, and on nothing when the search is cleared', () => {
    const anchor = anchorOn('q', search)
    expect(selectedIn(['a', 'b'], opening(anchor, inbox), inbox)).toBe('a')
    expect(selectedIn(['a', 'b'], anchor, inbox)).toBeNull()
  })

  it('picks nothing new when the person opens the list already shown', () => {
    const anchor = anchorOn('gone', inbox)
    expect(opening(anchor, inbox)).toBe(anchor)
  })

  it('starts an unread place with nothing when leaving a search, or another place', () => {
    expect(selectedIn(['a', 'b'], anchorOn('q', search), unread)).toBeNull()
    expect(selectedIn(['x'], anchorOn('a', listKey('trash', '', 'all', false)), unread)).toBeNull()
  })

  it('starts nothing in an empty list of another place', () => {
    expect(selectedIn([], anchorOn('a', inbox), listKey('trash', '', 'all', false))).toBeNull()
  })
})

describe('listKey', () => {
  it('tells places, searches, kinds and the unread filter apart', () => {
    const keys = [
      listKey('inbox', '', 'all', false),
      listKey('trash', '', 'all', false),
      listKey('inbox', '', 'all', true),
      listKey('inbox', 'photos', 'all', false),
      listKey('inbox', 'photos', 'media', false),
    ]
    expect(new Set(keys).size).toBe(keys.length)
  })

  it('reads a search the same in any place, and ignores spaces at the ends', () => {
    expect(listKey('inbox', ' photos ', 'all', false)).toBe(listKey('trash', 'photos', 'all', false))
  })

  it('reads a search the same with Unread Only on, which does not filter it', () => {
    expect(listKey('inbox', 'photos', 'all', true)).toBe(listKey('inbox', 'photos', 'all', false))
  })
})

describe('anchorLeaving', () => {
  const unread = listKey('inbox', '', 'all', true)

  it('lets Trash select the one below after Unread Only is turned off, where the bare anchor selects nothing', () => {
    const chosen = anchorOn('b', unread)
    expect(selectedIn(['a', 'b', 'c'], chosen, inbox)).toBe('b')
    expect(selectedIn(['a', 'c'], chosen, inbox)).toBeNull()
    expect(selectedIn(['a', 'c'], anchorLeaving(['a', 'b', 'c'], chosen, inbox), inbox)).toBe('c')
  })

  it('lets Unflag in another list select the one below, not the first row', () => {
    const flagged = listKey('flagged', '', 'all', false)
    const chosen = opening(anchorOn('c', inbox), flagged)
    expect(selectedIn(['a', 'b', 'd'], chosen, flagged)).toBe('a')
    expect(selectedIn(['a', 'b', 'd'], anchorLeaving(['a', 'b', 'c', 'd'], chosen, flagged), flagged)).toBe('d')
  })

  it('keeps the anchor when nothing is selected, so an unread list still starts with nothing', () => {
    const chosen = anchorOn('b', inbox)
    expect(anchorLeaving(['a'], chosen, unread)).toBe(chosen)
  })

  it('still selects the conversation again when Undo puts it back', () => {
    const at = anchorLeaving(['a', 'b', 'c'], anchorOn('b', unread), inbox)
    expect(selectedIn(['a', 'b', 'c'], at, inbox)).toBe('b')
  })
})

describe('placeId', () => {
  it('names every account\'s place, or one account\'s, and reads it back whole', () => {
    expect(placeOfId(placeId('inbox', null))).toEqual({ view: 'inbox', account: null })
    expect(placeOfId(placeId('sent', 'ada@example.org'))).toEqual({ view: 'sent', account: 'ada@example.org' })
    // A local part may hold a '|' (RFC 5322 atext).
    expect(placeOfId(placeId('inbox', 'a|b@example.org'))).toEqual({ view: 'inbox', account: 'a|b@example.org' })
  })
})
