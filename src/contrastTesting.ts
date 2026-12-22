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

/** The light value of one of Desk's colour tokens: its first `#rrggbb`, which is the light theme's. */
export const deskToken = (name: string) => hex(new RegExp(`--desk-${name}: (#[0-9a-f]{6});`).exec(deskCss)![1]!)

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

/** `oklch(from <rgb> min(l, max) c h)`: through OKLab, keeping the hue and chroma. */
export const holdLightness = (rgb: readonly number[], max: number) => {
  const [r, g, b] = rgb.map(lin) as [number, number, number]
  const [l, m, s] = [
    0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b,
    0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b,
    0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b,
  ].map(Math.cbrt) as [number, number, number]
  const L = Math.min(0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s, max)
  const A = 1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s
  const B = 0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s
  const [l2, m2, s2] = [L + 0.3963377774 * A + 0.2158037573 * B, L - 0.1055613458 * A - 0.0638541728 * B, L - 0.0894841775 * A - 1.291485548 * B].map(
    x => x ** 3,
  ) as [number, number, number]
  return [
    4.0767416621 * l2 - 3.3077115913 * m2 + 0.2309699292 * s2,
    -1.2684380046 * l2 + 2.6097574011 * m2 - 0.3413193965 * s2,
    -0.0041960863 * l2 - 0.7034186147 * m2 + 1.707614701 * s2,
  ].map(unlin)
}

/** The cap Desk holds a derived colour's OKLCH lightness to, from its rule for the token `name`. */
export const deskCap = (name: string) =>
  Number(new RegExp(`--${name}: var\\(--[a-z-]+, oklch\\(from var\\(--desk-accent\\) min\\(l, ([\\d.]+)\\) c h\\)\\)`).exec(deskCss)![1])
