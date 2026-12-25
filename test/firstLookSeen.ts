import { beforeEach } from 'vitest'

/* First run's look at the defaults (src/firstLook.tsx) has been seen, as for everyone after their first minute: its own test takes this back. */
beforeEach(() => {
  try {
    globalThis.localStorage?.setItem('mail.firstLook', 'seen 2')
  } catch {
    // No page here, or one with no storage.
  }
})
