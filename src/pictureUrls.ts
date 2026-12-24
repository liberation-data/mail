/** Where the service serves a sender's picture, by its hash (only ever drawn as an <img>): a logo, or a photo from the address books. */
export const senderPictureUrl = (hash: string) => `/api/pictures/${encodeURIComponent(hash)}`

/** A picture's URL from a hash the service gave, or none: anything else it might say isn't one. */
export const pictureFrom = (hash: string | null | undefined): string | undefined => (hash && /^[0-9a-f]{64}$/.test(hash) ? senderPictureUrl(hash) : undefined)
