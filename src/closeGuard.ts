/*
 * Windows that ask before they close (#445): a Compose window whose draft is too large to save would lose what it
 * holds, as would one whose account is signed out of (#864), so its close button, Close window and its key ask first, as
 * closing Mail with messages in the Outbox does.
 * Each window's `mayClose` says whether it may go now; false, it has asked, and closes itself once the person says so.
 */

const guards = new Map<string, () => boolean>()

/** While it is given, the window [id] closes only when [mayClose] says it may. Gives what takes it away. */
export function guardClose(id: string, mayClose: () => boolean): () => void {
  guards.set(id, mayClose)
  return () => {
    if (guards.get(id) === mayClose) guards.delete(id)
  }
}

/** [close], asking each window's guard first. One that throws closes it: a window can always be closed. */
export const askingFirst =
  (close: (id: string) => void) =>
  (id: string): void => {
    let may = true
    try {
      may = guards.get(id)?.() !== false
    } catch (e) {
      console.error(e)
    }
    if (may) close(id)
  }
