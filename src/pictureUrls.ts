const ICON = '?icon'
/** Whether a sender's picture is only the icon of their domain's website, which nobody has checked: drawn as one ([Avatar]). */
export const isDomainIcon = (picture: string): boolean => picture.endsWith(ICON)

/** Where the service serves a sender's picture, by its hash (only ever drawn as an <img>): a logo, one from the web, their domain's [icon], or a photo from the address books. */
export const senderPictureUrl = (hash: string, icon = false) => `/api/pictures/${encodeURIComponent(hash)}${icon ? ICON : ''}`

/** A picture's URL from a hash the service gave, or none: anything else it might say isn't one. */
export const pictureFrom = (hash: string | null | undefined, icon = false): string | undefined => (hash && /^[0-9a-f]{64}$/.test(hash) ? senderPictureUrl(hash, icon) : undefined)
