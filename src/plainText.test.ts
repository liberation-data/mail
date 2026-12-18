import { describe, expect, it } from 'vitest'
import { historyStart, linkify, parseBody } from './plainText'
import type { MailBlock } from './plainText'
import { THREADS } from './data'

const para = (text: string): MailBlock => ({ kind: 'para', text })

describe('quotes in a plain-text body', () => {
  it('nests by level, whether the marks are spaced or not', () => {
    for (const body of ['> a\n>> b\n> c', '> a\n> > b\n> c', '>a\n>>b\n>c', ' > a\n > > b\n > c']) {
      expect(parseBody(body)).toEqual([{ kind: 'quote', blocks: [para('a'), { kind: 'quote', blocks: [para('b')] }, para('c')] }])
    }
  })

  it('collapses runs of empty quoted lines into one paragraph break', () => {
    expect(parseBody('> one\n>\n>\n>\n> two\n>\n>')).toEqual([{ kind: 'quote', blocks: [para('one'), para('two')] }])
  })

  it('draws at most 32 levels, so a line of thousands of ">" neither overflows the stack nor costs its square', () => {
    const t = performance.now()
    let b: readonly MailBlock[] = parseBody(`${'>'.repeat(100_000)} deep`)
    expect(performance.now() - t).toBeLessThan(500)
    for (let level = 1; level < 32; level++) b = (b[0] as { readonly blocks: readonly MailBlock[] }).blocks
    expect(b).toEqual([{ kind: 'quote', blocks: [para('deep')] }])
    expect(parseBody('> > > a')).toEqual(parseBody('>>> a'))
    const t2 = performance.now()
    parseBody(`${'>  '.repeat(30_000)}wide`)
    expect(performance.now() - t2).toBeLessThan(500)
  })

  it('keeps a line starting with ">" as a quote, whatever follows (code-ish text included)', () => {
    expect(parseBody('Run this:\n>npm test')[1]).toEqual({ kind: 'quote', blocks: [para('npm test')] })
  })
})

describe('the attribution line', () => {
  it('goes with the quote it introduces', () => {
    expect(parseBody('Yes.\n\nOn Mon 14 Dec 2026, Kai Nakamura wrote:\n> Thursday?')).toEqual([
      para('Yes.'),
      { kind: 'quote', attribution: 'On Mon 14 Dec 2026, Kai Nakamura wrote:', blocks: [para('Thursday?')] },
    ])
  })

  it('is taken off the end of a paragraph with no blank line before it', () => {
    expect(parseBody('Yes.\nOn Mon, Kai wrote:\n> Thursday?')).toEqual([
      para('Yes.'),
      { kind: 'quote', attribution: 'On Mon, Kai wrote:', blocks: [para('Thursday?')] },
    ])
  })

  it('joins a line wrapped over two or three', () => {
    const [b] = parseBody('On Mon, 14 Dec 2026 at 13:30, Kai Nakamura\n<kai@trailclub.example> wrote:\n> Thursday?')
    expect(b).toEqual({ kind: 'quote', attribution: 'On Mon, 14 Dec 2026 at 13:30, Kai Nakamura <kai@trailclub.example> wrote:', blocks: [para('Thursday?')] })
  })

  it('reads the common forms in other languages', () => {
    for (const line of [
      'Am Mo., 14. Dez. 2026 um 13:30 Uhr schrieb Kai Nakamura <kai@trailclub.example>:',
      'Le lun. 14 déc. 2026 à 13:30, Kai Nakamura a écrit :',
      'El lun, 14 dic 2026 a las 13:30, Kai Nakamura escribió:',
      'Il giorno lun 14 dic 2026 alle 13:30 Kai Nakamura ha scritto:',
      'Op ma 14 dec. 2026 om 13:30 schreef Kai Nakamura:',
      'Den mån 14 dec. 2026 kl 13:30 skrev Kai Nakamura:',
    ]) {
      expect(parseBody(`${line}\n> Ja.`)[0]).toMatchObject({ kind: 'quote', attribution: line })
    }
  })

  it('is found inside a quote too, for the history it quotes', () => {
    const [outer] = parseBody('> Sure.\n>\n> On Sun, Kai wrote:\n>> Thursday?')
    expect(outer).toEqual({ kind: 'quote', blocks: [para('Sure.'), { kind: 'quote', attribution: 'On Sun, Kai wrote:', blocks: [para('Thursday?')] }] })
  })

  it('sits at its own level, no deeper: in the quote it is part of, above the deeper quote it introduces', () => {
    const body = THREADS.find(t => t.id === 't-agm')!.messages.find(m => m.id === 'm-agm-3')!.body
    const [, , , , history] = parseBody(body)
    expect(history).toMatchObject({ kind: 'quote', attribution: 'On Mon 14 Dec 2026 at 1:30 pm, Sam Whitlock wrote:' })
    const inner = (history as { blocks: readonly MailBlock[] }).blocks
    expect(inner.map(b => b.kind)).toEqual(['para', 'para', 'quote'])
    expect(inner[2]).toMatchObject({ kind: 'quote', attribution: expect.stringMatching(/^On Mon 14 Dec 2026 at 3:30 am, Kai Nakamura/) })
    const agenda = (inner[2] as { blocks: readonly MailBlock[] }).blocks
    expect(agenda.map(b => b.kind)).toEqual(['para', 'list'])
  })

  it('takes the lines above "wrote:" only when they are its wrapped start, not sentences of the message', () => {
    expect(parseBody('On Tuesday we met.\nI agreed. Kai Nakamura\n<kai@trailclub.example> wrote:\n> Thursday?')).toEqual([
      para('On Tuesday we met.\nI agreed. Kai Nakamura'),
      { kind: 'quote', attribution: '<kai@trailclub.example> wrote:', blocks: [para('Thursday?')] },
    ])
  })

  it('takes a wrapped start whose line ends in "a.m.", "p.m." or "Inc."', () => {
    for (const first of ['On Mon, Dec 14, 2026 at 10:30 p.m.', 'On Mon, 14 Dec 2026 at 10:30 a.m.', 'On Mon, Kai of Trail Club Inc.']) {
      expect(parseBody(`${first}\nSam Lee <sam@trailclub.example> wrote:\n> Thursday?`)).toEqual([
        { kind: 'quote', attribution: `${first} Sam Lee <sam@trailclub.example> wrote:`, blocks: [para('Thursday?')] },
      ])
    }
  })

  it('keeps a name with "that" or "as" in it ("On Mon, Thatcher Smith wrote:")', () => {
    expect(parseBody('On Mon, Thatcher Smith wrote:\n> q')[0]).toEqual({ kind: 'quote', attribution: 'On Mon, Thatcher Smith wrote:', blocks: [para('q')] })
  })

  it('is not a sentence that only ends in "wrote:" ("Here is what she wrote:")', () => {
    for (const line of ["Here's what she wrote:", 'This is what Kai wrote:', 'Just as you wrote:']) {
      expect(parseBody(`${line}\n> Thursday?`)[0]).toEqual(para(line))
    }
  })

  it('finds a "wrote:" line in time proportional to the body, over long lines and many of them', () => {
    const t = performance.now()
    parseBody(`${'x '.repeat(50_000)}wrote:\n> q`)
    parseBody(`a wrote${' '.repeat(100_000)}:x\n> q`)
    parseBody(`${'On a\n'.repeat(100_000)}b wrote:\n> q`)
    parseBody('On Mon, Kai wrote:\n> q\n'.repeat(30_000))
    expect(performance.now() - t).toBeLessThan(1000)
  })

  it('leaves any other line ending in a colon a paragraph, and the history starts there', () => {
    const b = parseBody('FYI.\n\nBegin forwarded message:\n\n> From: Kai')
    expect(b[1]).toEqual(para('Begin forwarded message:'))
    expect(historyStart(b)).toBe(1)
  })
})

describe('where the quoted history starts', () => {
  it('at the quote, with its attribution', () => {
    expect(historyStart(parseBody('Thanks, done.\n\nOn 16 Dec, Alex wrote:\n> Could you send it?'))).toBe(1)
  })
  it('at the quote when nothing introduces it', () => {
    expect(historyStart(parseBody('Thanks, done.\n\n> Could you send it?'))).toBe(1)
  })
  it('-1 when nothing is quoted, 0 for a message that is all quote', () => {
    expect(historyStart(parseBody('Just a note.'))).toBe(-1)
    expect(historyStart(parseBody('> only quoted'))).toBe(0)
  })
})

describe('signatures', () => {
  it('start at the "-- " line, with or without a blank line before it', () => {
    const signature = { kind: 'signature', blocks: [para('Kai Nakamura\nRidgeline Trail Club')] }
    expect(parseBody('See you.\n\n-- \nKai Nakamura\nRidgeline Trail Club')).toEqual([para('See you.'), signature])
    expect(parseBody('See you.\n-- \nKai Nakamura\nRidgeline Trail Club')).toEqual([para('See you.'), signature])
  })

  it('read "--" with its space taken off in transit the same', () => {
    expect(parseBody('Hi\n--\nKai')).toEqual([para('Hi'), { kind: 'signature', blocks: [para('Kai')] }])
  })

  it('end where quoted history below them starts', () => {
    expect(parseBody('Yes.\n-- \nKai\n\nOn Mon, Sam wrote:\n> Thursday?')).toEqual([
      para('Yes.'),
      { kind: 'signature', blocks: [para('Kai')] },
      { kind: 'quote', attribution: 'On Mon, Sam wrote:', blocks: [para('Thursday?')] },
    ])
  })

  it('are found in quotes', () => {
    expect(parseBody('> Hi\n> -- \n> Sam')).toEqual([{ kind: 'quote', blocks: [para('Hi'), { kind: 'signature', blocks: [para('Sam')] }] }])
  })

  it('are not a "--" line inside a ``` code block, quoted or not', () => {
    expect(parseBody('Run:\n```\nnpm test --\n--\n```\nBye')).toEqual([para('Run:\n```\nnpm test --\n--\n```\nBye')])
    expect(parseBody('> ```\n> a\n>\n> -- \n> ```')).toEqual([{ kind: 'quote', blocks: [para('```\na'), para('--\n```')] }])
    expect(parseBody('```\nx\n```\n-- \nKai')).toEqual([para('```\nx\n```'), { kind: 'signature', blocks: [para('Kai')] }])
    expect(parseBody('```npm test``` runs it.\n-- \nKai')).toEqual([para('```npm test``` runs it.'), { kind: 'signature', blocks: [para('Kai')] }])
  })

  it('are found in time proportional to the body, over long lines and many of them', () => {
    const t = performance.now()
    parseBody(`${'-'.repeat(100_000)}\n${'a\n\n'.repeat(50_000)}--\nx`)
    parseBody('--\nx\n'.repeat(50_000))
    parseBody('```\n'.repeat(100_000))
    expect(performance.now() - t).toBeLessThan(1000)
  })

  it('leave "---" and a "--" inside a line alone', () => {
    expect(parseBody('a\n---\nb -- c')).toEqual([para('a\n---\nb -- c')])
  })
})

describe('lists', () => {
  it('bulleted with -, * and •; numbered with 1. and 1)', () => {
    expect(parseBody('Bring:\n- lights\n* a pump\n• snacks')).toEqual([para('Bring:'), { kind: 'list', ordered: false, start: 1, items: ['lights', 'a pump', 'snacks'] }])
    expect(parseBody('1. one\n2. two')).toEqual([{ kind: 'list', ordered: true, start: 1, items: ['one', 'two'] }])
    expect(parseBody('1) one\n2) two')).toEqual([{ kind: 'list', ordered: true, start: 1, items: ['one', 'two'] }])
  })
  it('inside quotes', () => {
    expect(parseBody('> 1. one\n> 2. two')).toEqual([{ kind: 'quote', blocks: [{ kind: 'list', ordered: true, start: 1, items: ['one', 'two'] }] }])
  })
})

describe('linkify', () => {
  const links = (text: string) => linkify(text).filter(s => s.href).map(s => s.href)

  it('makes web and mail addresses links, and keeps the rest text', () => {
    expect(linkify('See https://ridgeline.example/agm, or write to kai@trailclub.example.')).toEqual([
      { text: 'See ' },
      { text: 'https://ridgeline.example/agm', href: 'https://ridgeline.example/agm' },
      { text: ', or write to ' },
      { text: 'kai@trailclub.example', href: 'mailto:kai@trailclub.example' },
      { text: '.' },
    ])
  })

  it('leaves the sentence its punctuation, and a link its own brackets', () => {
    expect(links('(see https://a.example/x)')).toEqual(['https://a.example/x'])
    expect(links('https://en.wikipedia.example/wiki/Trail_(cycling).')).toEqual(['https://en.wikipedia.example/wiki/Trail_(cycling)'])
    expect(links('<https://a.example/q?x=1&y=2>')).toEqual(['https://a.example/q?x=1&y=2'])
    expect(links('mailto:kai@trailclub.example')).toEqual(['mailto:kai@trailclub.example'])
  })

  it('links nothing but http(s) and mailto', () => {
    expect(links('javascript:alert(1) data:text/html,<b> file:///etc/passwd ftp://a.example')).toEqual([])
    expect(links('just https:// alone')).toEqual([])
  })

  it('takes time in proportion to the text, not its square, on a long line with no spaces', () => {
    const t = performance.now()
    for (const s of ['a-'.repeat(50_000), 'a.'.repeat(50_000), 'a+'.repeat(50_000)]) expect(linkify(s)).toEqual([{ text: s }])
    expect(performance.now() - t).toBeLessThan(500)
  })

  it('gives back the text whole, with or without links', () => {
    const text = 'a https://a.example b c@d.example e'
    expect(linkify(text).map(s => s.text).join('')).toBe(text)
    expect(linkify('')).toEqual([])
  })
})
