import { describe, expect, it } from 'vitest'
import { anchorAtSelection, anchorOn, listKey, placeId, placeOfId, selectedIn } from './selection'

const inbox = listKey('inbox', '', 'all', false)

describe('selectedIn', () => {
  it('keeps the chosen conversation while the list has it, wherever it moved', () => {
    const anchor = anchorOn(['a', 'b', 'c'], 'b', inbox)
    expect(selectedIn(['a', 'b', 'c'], anchor, inbox)).toBe('b')
    expect(selectedIn(['x', 'a', 'c', 'b'], anchor, inbox)).toBe('b')
  })

  it('selects the one below after the chosen one leaves the list, as Apple Mail does', () => {
    const anchor = anchorOn(['a', 'b', 'c'], 'b', inbox)
    expect(selectedIn(['a', 'c'], anchor, inbox)).toBe('c')
  })

  it('selects the new last row when the last one leaves', () => {
    const anchor = anchorOn(['a', 'b', 'c'], 'c', inbox)
    expect(selectedIn(['a', 'b'], anchor, inbox)).toBe('b')
  })

  it('selects nothing in an empty list', () => {
    expect(selectedIn([], anchorOn(['a'], 'a', inbox), inbox)).toBeNull()
  })

  it('selects it again when Undo puts it back', () => {
    const anchor = anchorOn(['a', 'b', 'c'], 'b', inbox)
    expect(selectedIn(['a', 'c'], anchor, inbox)).toBe('c')
    expect(selectedIn(['a', 'b', 'c'], anchor, inbox)).toBe('b')
  })

  it('starts a different list on its first row', () => {
    const anchor = anchorOn(['a', 'b', 'c'], 'c', inbox)
    const search = listKey('inbox', 'photos', 'all', false)
    expect(selectedIn(['p', 'q'], anchor, search)).toBe('p')
  })

  it('keeps the chosen conversation in a different list that has it', () => {
    const anchor = anchorOn(['a', 'b', 'c'], 'b', inbox)
    expect(selectedIn(['b', 'z'], anchor, listKey('inbox', '', 'all', true))).toBe('b')
  })

  it('selects the one below a conversation chosen far down the list, not the first row', () => {
    const anchor = anchorOn(['a', 'b', 'c', 'd'], 'c', inbox)
    expect(anchor.index).toBe(2)
    expect(selectedIn(['a', 'b', 'd'], anchor, inbox)).toBe('d')
  })

  it('starts a list filtered to unread with nothing, so filtering reads nothing', () => {
    const anchor = anchorOn(['a', 'b', 'c'], 'c', inbox)
    expect(selectedIn(['a', 'b'], anchor, listKey('inbox', '', 'all', true))).toBeNull()
  })

  it('picks nothing new when the unread filter is turned off', () => {
    const unread = listKey('inbox', '', 'all', true)
    const anchor = anchorOn(['a', 'b'], 'b', unread)
    expect(selectedIn(['x', 'a', 'y'], anchor, inbox)).toBeNull()
    expect(selectedIn(['x', 'b', 'y'], anchor, inbox)).toBe('b')
  })

  it('still selects the one below in a list filtered to unread', () => {
    const unread = listKey('inbox', '', 'all', true)
    const anchor = anchorOn(['a', 'b', 'c'], 'b', unread)
    expect(selectedIn(['a', 'c'], anchor, unread)).toBe('c')
  })

  it('starts on the first row with nothing chosen yet', () => {
    expect(selectedIn(['a', 'b'], anchorOn([], null, inbox), inbox)).toBe('a')
  })
})

describe('anchorOn', () => {
  it('records the index of the conversation in the list', () => {
    expect(anchorOn(['a', 'b', 'c'], 'c', inbox)).toEqual({ id: 'c', index: 2, list: inbox })
  })

  it('records index 0 for none, or for one the list does not have', () => {
    expect(anchorOn(['a', 'b'], null, inbox).index).toBe(0)
    expect(anchorOn(['a', 'b'], 'zz', inbox).index).toBe(0)
  })
})

describe('selectedIn, edges', () => {
  it('clamps an index past the end or below the start', () => {
    expect(selectedIn(['a', 'b'], { id: 'gone', index: 9, list: inbox }, inbox)).toBe('b')
    expect(selectedIn(['a', 'b'], { id: 'gone', index: -3, list: inbox }, inbox)).toBe('a')
  })

  it('selects the row at the index when nothing was chosen, in the same list', () => {
    expect(selectedIn(['a', 'b'], { id: null, index: 1, list: inbox }, inbox)).toBe('b')
  })

  it('selects nothing in an empty unread list', () => {
    expect(selectedIn([], anchorOn(['a'], 'a', inbox), listKey('inbox', '', 'all', true))).toBeNull()
  })

  it('does not treat a search as an unread list: a new search starts on its first row', () => {
    const anchor = anchorOn(['a', 'b'], 'b', inbox)
    expect(selectedIn(['p', 'q'], anchor, listKey('inbox', 'unread:true', 'all', true))).toBe('p')
  })
})

describe('selectedIn, moving between lists', () => {
  const unread = listKey('inbox', '', 'all', true)
  const search = listKey('inbox', 'photos', 'all', false)

  it('starts another place on its first row', () => {
    const anchor = anchorOn(['a', 'b'], 'b', inbox)
    expect(selectedIn(['x', 'y'], anchor, listKey('trash', '', 'all', false))).toBe('x')
  })

  it('starts a place on its first row when leaving a search', () => {
    const anchor = anchorOn(['p', 'q'], 'q', search)
    expect(selectedIn(['a', 'b'], anchor, inbox)).toBe('a')
  })

  it('starts an unread place with nothing when leaving a search, or another place', () => {
    expect(selectedIn(['a', 'b'], anchorOn(['p', 'q'], 'q', search), unread)).toBeNull()
    expect(selectedIn(['x'], anchorOn(['a'], 'a', listKey('trash', '', 'all', false)), unread)).toBeNull()
  })

  it('starts nothing in an empty list of another place', () => {
    expect(selectedIn([], anchorOn(['a'], 'a', inbox), listKey('trash', '', 'all', false))).toBeNull()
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

describe('anchorAtSelection', () => {
  const unread = listKey('inbox', '', 'all', true)

  it('lets Trash select the one below after Unread Only is turned off, where the bare anchor selects nothing', () => {
    const chosen = anchorOn(['b'], 'b', unread)
    expect(selectedIn(['a', 'b', 'c'], chosen, inbox)).toBe('b')
    expect(selectedIn(['a', 'c'], chosen, inbox)).toBeNull()
    expect(selectedIn(['a', 'c'], anchorAtSelection(['a', 'b', 'c'], chosen, inbox), inbox)).toBe('c')
  })

  it('lets Unflag in another list select the one below, not the first row', () => {
    const chosen = anchorOn(['x', 'c'], 'c', inbox)
    const flagged = listKey('flagged', '', 'all', false)
    expect(selectedIn(['a', 'b', 'd'], chosen, flagged)).toBe('a')
    expect(selectedIn(['a', 'b', 'd'], anchorAtSelection(['a', 'b', 'c', 'd'], chosen, flagged), flagged)).toBe('d')
  })

  it('keeps the anchor when nothing is selected, so an unread list still starts with nothing', () => {
    const chosen = anchorOn(['a', 'b'], 'b', inbox)
    expect(anchorAtSelection(['a'], chosen, unread)).toBe(chosen)
  })

  it('still selects the conversation again when Undo puts it back', () => {
    const at = anchorAtSelection(['a', 'b', 'c'], anchorOn(['b'], 'b', unread), inbox)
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
