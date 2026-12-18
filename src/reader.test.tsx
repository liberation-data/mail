import { describe, expect, it } from 'vitest'
import type { Thread } from './data'
import { messageMenu, messageTarget } from './reader'

const msg = (id: string, at: string) => ({ id, from: 'ada', to: ['me'], at, body: id })
const thread = (ids: readonly string[]): Thread => ({
  id: 't', subject: 'Plans', mailbox: 'inbox', unread: false, flagged: false, messages: ids.map((id, i) => msg(id, `2026-12-0${i + 1}T00:00:00Z`)),
})

describe('a message\'s own menu', () => {
  it('offers Move to a new conversation only when the conversation has more than one message', () => {
    expect(messageMenu(thread(['a']), 'a', () => {})).toEqual([])
    const items = messageMenu(thread(['a', 'b']), 'b', () => {})
    expect(items.map(i => ('label' in i ? i.label : ''))).toEqual(['Move to a new conversation'])
  })

  it('has it unavailable for the first message, and moves the one it was opened on', () => {
    const t = thread(['a', 'b', 'c'])
    const first = messageMenu(t, 'a', () => {})[0]!
    expect(first.type === 'action' && first.disabled).toBe(true)
    const moved: string[] = []
    const later = messageMenu(t, 'c', id => moved.push(id))[0]!
    expect(later.type === 'action' && later.disabled).toBe(false)
    if (later.type === 'action') later.onSelect()
    expect(moved).toEqual(['c'])
  })
})

describe('the message a Message menu command acts on', () => {
  const t = thread(['a', 'b', 'c'])
  it('is the one last clicked or focused in the reader', () => {
    expect(messageTarget(t, 'b')).toBe('b')
  })
  it('else the newest, also when the last one touched is in another conversation', () => {
    expect(messageTarget(t, null)).toBe('c')
    expect(messageTarget(t, 'x')).toBe('c')
  })
})

describe('a split-off message\'s own menu', () => {
  it('offers Move back to the original conversation, even alone in its conversation', () => {
    const back: string[] = []
    const items = messageMenu(thread(['b']), 'b', () => {}, id => back.push(id), () => true)
    expect(items.map(i => ('label' in i ? i.label : ''))).toEqual(['Move back to the original conversation'])
    if (items[0]!.type === 'action') items[0]!.onSelect()
    expect(back).toEqual(['b'])
    expect(messageMenu(thread(['a', 'b']), 'b', () => {}, () => {}, () => false).map(i => ('label' in i ? i.label : ''))).toEqual(['Move to a new conversation'])
  })
})

