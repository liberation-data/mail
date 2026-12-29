/** Runs a step on the browser's storage; `otherwise` when there is none, or it refuses (blocked, or full). */
export const quietStorage =
  (storage: () => Storage | undefined) =>
  <T>(step: (s: Storage) => T, otherwise: T): T => {
    try {
      const s = storage()
      return s ? step(s) : otherwise
    } catch {
      return otherwise
    }
  }
