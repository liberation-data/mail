import { expect, it } from 'vitest'
import { addPeople } from './data'
import { understand } from './search'

// A file of its own: the people it adds are known from then on.
it('answers each letter at once with a large address book', () => {
  const many = Array.from({ length: 5000 }, (_, i) => ({ name: `Person ${i}`, also: [], addresses: [`p${i}@example.org`] }))
  addPeople(Array.from({ length: 5000 }, (_, i) => ({ id: `p${4999 - i}@example.org`, name: `Someone ${i}`, email: `p${4999 - i}@example.org`, hue: 0 })))
  const at = performance.now()
  for (const q of ['from s', 'from so', 'from som']) expect(understand(q, many).from?.ids).toHaveLength(5000)
  // Each took over half a second where every sender looked through every card.
  expect(performance.now() - at).toBeLessThan(1000)
})
