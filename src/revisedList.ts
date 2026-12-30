import { askSetting, write } from './accounts'
import { serviceSetting } from './serviceSetting'
import { SOURCE } from './source'

/** How long until a service that couldn't be asked (it is starting) is asked again (ms). */
const AGAIN = 5000
const NOTHING = {}

export interface RevisedList<T> {
  /** The list, null while the service is asked or when it keeps none; a setter that keeps it whole, giving an error in words; and all the service said with it. */
  readonly use: () => readonly [readonly T[] | null, (list: readonly T[]) => Promise<string | null>, Readonly<Record<string, unknown>>]
  /** The list as it is shown now, for a change made later than the draw it was offered in, by a window that may have closed. */
  readonly now: () => readonly T[]
}

/**
 * A list the person makes, which the service keeps whole ([field] of GET and PUT [path], RevisedFile.kt): a change is
 * sent on top of what it was read as, and refused, in the words [changed], where another window's came between. The
 * made-up mail's lasts as long as the page, as [madeUp] gives it for what is to be kept.
 */
export function revisedList<T>(path: string, field: string, changed: string, madeUp: (list: readonly T[]) => readonly T[] = list => list): RevisedList<T> {
  interface Kept {
    readonly list: readonly T[]
    readonly rev?: number
    readonly said?: Readonly<Record<string, unknown>>
  }
  type Said = { readonly rev?: number } & Readonly<Record<string, readonly T[]>>
  const read = (said: Said): Kept => ({ list: said[field] ?? [], rev: said.rev ?? 0, said })
  let made: Kept = { list: [] }
  /** What the list shown was read as. */
  let rev = 0
  let list: readonly T[] = []
  const kept = serviceSetting<Kept>(
    async () => {
      // Worked out again, as the service does each time it is asked: a rule may keep fewer since.
      if (SOURCE !== 'service') return (made = { list: madeUp(made.list) })
      // Until it says: nothing else asks again, and it would be missing until the window is next opened.
      for (;;) {
        try {
          const said = await askSetting<Said>(path)
          return said && read(said)
        } catch {
          await new Promise(done => setTimeout(done, AGAIN))
        }
      }
    },
    async ({ list = [] }) => {
      if (SOURCE !== 'service') return (made = { list: madeUp(list) })
      const res = await write(fetch, 'PUT', path, { rev, [field]: list }, { 409: changed })
      if (typeof res === 'string') return res
      return (res.json() as Promise<Said>).then(read, () => 'Mail couldn’t reach its service.')
    },
  )
  // Not of each answer as it comes: one from before a change, or while one is on its way, isn't what is shown.
  kept.watch(shown => {
    rev = shown.rev ?? 0
    list = shown.list
  })
  const save = (list: readonly T[]) => kept.save({ list })
  return {
    use: () => {
      const shown = kept.use()
      return [shown?.list ?? null, save, shown?.said ?? NOTHING]
    },
    now: () => list,
  }
}
