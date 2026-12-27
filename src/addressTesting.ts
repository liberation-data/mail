import { act, fireEvent, within } from '@testing-library/react'
import { fieldOf } from './addresses'

/*
 * For tests of To, Cc, Bcc and Guests, which are token fields (#671): the text typed in, and the field's whole value as
 * Compose keeps it, its tokens' entries and then the text.
 */

/** The text input of the address field labelled [label] in [scope]. */
export const addressInput = (scope: HTMLElement, label: string): HTMLInputElement => within(scope).getByRole<HTMLInputElement>('combobox', { name: label, hidden: true })

/** The tokens of the field [input] is the text of: each one's entry, its address on hover, else its label. */
export const tokensOf = (input: HTMLElement): string[] =>
  [...input.closest('.desk-token-field')!.querySelectorAll<HTMLElement>('.desk-token[data-token-id]')].map(t => t.getAttribute('title') ?? t.getAttribute('aria-label') ?? '')

/** The value the field [input] is the text of gives: its tokens' entries, then the text typed. */
export const addressValue = (input: HTMLInputElement): string => fieldOf(tokensOf(input), input.value)

/** Puts [value] in the field [input] is the text of, in place of all it holds, as setting a text field's value did: its tokens removed, [value] typed. */
export function replaceAddresses(input: HTMLInputElement, value: string): void {
  for (const remove of input.closest('.desk-token-field')!.querySelectorAll<HTMLElement>('.desk-token-remove')) act(() => void fireEvent.click(remove))
  fireEvent.change(input, { target: { value } })
}

/** The token labelled [label] in the field [input] is the text of. */
export const tokenNamed = (input: HTMLElement, label: string): HTMLElement =>
  [...input.closest('.desk-token-field')!.querySelectorAll<HTMLElement>('.desk-token[data-token-id]')].find(t => t.getAttribute('aria-label') === label)!

/** Removes the token labelled [label] with its ×. */
export const removeToken = (input: HTMLElement, label: string): void =>
  act(() => void fireEvent.click(tokenNamed(input, label).querySelector('.desk-token-remove')!))
