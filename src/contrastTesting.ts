import { readFileSync } from 'node:fs'

/*
 * For tests only: colours as a browser works them out, to hold Mail's colours to the HIG's contrast (§2 Colour) on
 * Desk's light layers (desk#391).
 */

/** Mail's stylesheet, and Desk's as installed. */
export const mailCss = readFileSync(new URL('./mail.css', import.meta.url), 'utf8')
export const deskCss = readFileSync(new URL('../node_modules/@liberation-data/desk/dist/desk.css', import.meta.url), 'utf8')

/** sRGB bytes of a `#rrggbb`. */
export const hex = (h: string) => [1, 3, 5].map(i => parseInt(h.slice(i, i + 2), 16))

/** A token's value in `block`: its first `#rrggbb`, following a token that is another's (`--desk-band: var(--desk-titlebar)`). */
const tokenIn = (block: string, name: string): number[] => {
  const value = new RegExp(`--desk-${name}: (#[0-9a-f]{6}|var\\(--desk-([a-z-]+)\\));`).exec(block)!
  return value[2] ? tokenIn(block, value[2]) : hex(value[1]!)
}

/** The light value of one of Desk's colour tokens: its first, which is the light theme's. */
export const deskToken = (name: string) => tokenIn(deskCss, name)

/** Mail's accent. */
export const mailAccent = () => hex(/--desk-accent: (#[0-9a-f]{6});/.exec(mailCss)![1]!)

const lin = (v: number) => (v / 255 <= 0.04045 ? v / 255 / 12.92 : ((v / 255 + 0.055) / 1.055) ** 2.4)
const unlin = (c: number) => Math.round(255 * Math.min(1, Math.max(0, c <= 0.0031308 ? 12.92 * c : 1.055 * c ** (1 / 2.4) - 0.055)))
const luminance = (rgb: readonly number[]) => {
  const [r, g, b] = rgb.map(lin) as [number, number, number]
  return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

/** WCAG contrast between two colours. */
export const contrast = (a: readonly number[], b: readonly number[]) => {
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x) as [number, number]
  return (hi + 0.05) / (lo + 0.05)
}

const toOklab = (rgb: readonly number[]) => {
  const [r, g, b] = rgb.map(lin) as [number, number, number]
  const [l, m, s] = [
    0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b,
    0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b,
    0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b,
  ].map(Math.cbrt) as [number, number, number]
  return [
    0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
    1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
    0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s,
  ] as [number, number, number]
}
const fromOklab = ([L, A, B]: readonly number[]) => {
  const [l2, m2, s2] = [L! + 0.3963377774 * A! + 0.2158037573 * B!, L! - 0.1055613458 * A! - 0.0638541728 * B!, L! - 0.0894841775 * A! - 1.291485548 * B!].map(
    x => x ** 3,
  ) as [number, number, number]
  return [
    4.0767416621 * l2 - 3.3077115913 * m2 + 0.2309699292 * s2,
    -1.2684380046 * l2 + 2.6097574011 * m2 - 0.3413193965 * s2,
    -0.0041960863 * l2 - 0.7034186147 * m2 + 1.707614701 * s2,
  ].map(unlin)
}

/** `oklch(from <rgb> min(l, max) c h)`: through OKLab, keeping the hue and chroma. */
export const holdLightness = (rgb: readonly number[], max: number) => {
  const [L, A, B] = toOklab(rgb)
  return fromOklab([Math.min(L, max), A, B])
}

/** `color-mix(in oklab, <rgb>, white <share>%)`. */
export const mixWhite = (rgb: readonly number[], share: number) => {
  const [L, A, B] = toOklab(rgb)
  const w = share / 100
  return fromOklab([L * (1 - w) + w, A * (1 - w), B * (1 - w)])
}

/** `color-mix(in srgb, <rgb> <share>%, <ground>)`. */
export const mixInto = (rgb: readonly number[], share: number, ground: readonly number[]) => rgb.map((v, i) => Math.round((v * share + ground[i]! * (100 - share)) / 100))

/** A token of Desk's tinted with <rgb> (tokenTint), light or dark, worked out from its own rule. */
export const deskTokenTint = (rgb: readonly number[], scheme: 'light' | 'dark') => {
  const block = scheme === 'light' ? deskCss : darkBlock()
  const limit = (name: string) => Number(new RegExp(`--desk-mark-${name}: ([\\d.]+);`).exec(block)![1])
  const share = Number(/\.desk-token\[data-tint\] \{\s*background-image: linear-gradient\(color-mix\(in srgb, oklch\(from var\(--desk-tint\) clamp\(var\(--desk-mark-floor\), l, var\(--desk-mark-cap\)\) min\(c, var\(--desk-mark-chroma\)\) h\) ([\d.]+)%, var\(--desk-surface\)\)/.exec(deskCss)![1])
  const [L, A, B] = toOklab(rgb)
  const mark = atLightnessChroma(rgb, Math.min(Math.max(L, limit('floor')), limit('cap')), Math.min(Math.hypot(A, B), limit('chroma')))
  return mixInto(mark, share, tokenIn(block, 'surface'))
}

const darkBlock = () => deskCss.slice(deskCss.indexOf('@media (prefers-color-scheme: dark)'))

/** The dark value of one of Desk's colour tokens: its first in the dark set. */
export const deskDarkToken = (name: string) => tokenIn(darkBlock(), name)

const linkInput = (block: string, name: 'cap' | 'white') => Number(new RegExp(`--desk-link-${name}: ([\\d.]+)%?;`).exec(block)![1])

/**
 * Desk's focus ring, and its link where an app sets no --desk-link-ink, for Mail's accent: the accent's OKLCH lightness
 * held at --desk-link-cap, then --desk-link-white of white mixed in, light's or dark's.
 */
export const deskFocusRing = (scheme: 'light' | 'dark') => {
  const block = scheme === 'light' ? deskCss : darkBlock()
  return mixWhite(holdLightness(mailAccent(), linkInput(block, 'cap')), linkInput(block, 'white'))
}

/** The cap Desk holds a derived colour's OKLCH lightness to, from its rule for the token `name`. */
export const deskCap = (name: string) =>
  Number(new RegExp(`--${name}: var\\(--[a-z-]+, oklch\\(from var\\(--desk-accent\\) min\\(l, ([\\d.]+)\\) c h\\)\\)`).exec(deskCss)![1])

/** `oklch(from <rgb> <l> <c> h)`: the colour's hue at the lightness and chroma given. */
export const atLightnessChroma = (rgb: readonly number[], l: number, c: number) => {
  const [, A, B] = toOklab(rgb)
  const h = Math.atan2(B, A)
  return fromOklab([l, c * Math.cos(h), c * Math.sin(h)])
}

/** sRGB bytes of `hsl(<h> <s>% <l>%)`. */
export const hsl = (h: number, s: number, l: number) => {
  const [S, L] = [s / 100, l / 100]
  const f = (n: number) => {
    const k = (n + h / 30) % 12
    return Math.round(255 * (L - S * Math.min(L, 1 - L) * Math.max(-1, Math.min(k - 3, 9 - k, 1))))
  }
  return [f(0), f(8), f(4)]
}
