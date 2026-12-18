import { describe, expect, it } from 'vitest'
import type { Thread } from './data'
import { messageMenu } from './reader'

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
