import { describe, expect, it } from 'vitest'
import { opensWith } from './quotes'

describe('what a thread opens with', () => {
  const m = (id: string, from: string) => ({ id, from })
  const thread = [m('1', 'alex'), m('2', 'me'), m('3', 'alex'), m('4', 'me'), m('5', 'alex'), m('6', 'sam')]
  it('read: only the newest', () => expect(opensWith(thread, false, 'me')).toEqual(['6']))
  it('unread: everything since my own last reply, not my reply itself', () => expect(opensWith(thread, true, 'me')).toEqual(['5', '6']))
  it('unread with my reply last: the newest, which is mine', () => expect(opensWith(thread.slice(0, 4), true, 'me')).toEqual(['4']))
  it('unread and I never wrote: the newest two', () => expect(opensWith([m('1', 'a'), m('2', 'b'), m('3', 'c')], true, 'me')).toEqual(['2', '3']))
  it('nothing in it: nothing', () => expect(opensWith([], true, 'me')).toEqual([]))
})
