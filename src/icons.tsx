/* Line icons in one weight, drawn at 16px and coloured by currentColor. Decorative: names come from labels. */

const PATHS = {
  inbox: 'M3 13l2.5-7h13L21 13v5a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1zM3 13h5l1.5 2.5h5L16 13h5',
  flag: 'M5 21V4M5 4h11l-2 4 2 4H5',
  draft: 'M4 20h4L19 9l-4-4L4 16zM14 6l4 4',
  sent: 'M21 3L10 14M21 3l-7 18-4-7-7-4z',
  archive: 'M3 4h18v4H3zM5 8v11h14V8M10 12h4',
  trash: 'M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13M10 11v6M14 11v6',
  junk: 'M5 4h14v16H5zM9 9l6 6M15 9l-6 6',
  quiet: 'M18 8a6 6 0 0 0-12 0c0 7-3 9-3 9h18s-3-2-3-9M13.7 21a2 2 0 0 1-3.4 0M3 3l18 18',
  sound: 'M4 9v6h4l5 4V5L8 9zM16 9a4.2 4.2 0 0 1 0 6M18.5 6.5a7.8 7.8 0 0 1 0 11',
  photo: 'M4 5h16v14H4zM4 16l5-5 4 4 3-3 4 4M15 9.5a1 1 0 1 0 0-.01',
  reply: 'M10 9V5l-7 7 7 7v-4c5 0 8 1.5 11 5-1-6-4-11-11-11',
  replyAll: 'M7 9V5l-6 7 6 7v-4M13 9V5l-6 7 6 7v-4c4 0 7 1.5 10 5-1-6-4-11-10-11',
  forward: 'M14 9V5l7 7-7 7v-4C9 15 6 16.5 3 20c1-6 4-11 11-11',
  compose: 'M12 20h9M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4z',
  search: 'M11 18a7 7 0 1 0 0-14 7 7 0 0 0 0 14zM21 21l-5-5',
  paperclip: 'M21 11l-9 9a5 5 0 0 1-7-7l9-9a3.5 3.5 0 0 1 5 5l-9 9a2 2 0 0 1-3-3l8-8',
  sparkle: 'M12 3l1.8 5.2L19 10l-5.2 1.8L12 17l-1.8-5.2L5 10l5.2-1.8zM19 16l.8 2.2L22 19l-2.2.8L19 22l-.8-2.2L16 19l2.2-.8z',
  person: 'M12 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM4 21a8 8 0 0 1 16 0',
  doc: 'M6 3h8l4 4v14H6zM14 3v4h4M9 12h6M9 16h6',
  chevron: 'M9 6l6 6-6 6',
  expand: 'M7 10l5 5 5-5',
  unread: 'M12 12m-4 0a4 4 0 1 0 8 0 4 4 0 1 0-8 0',
  close: 'M6 6l12 12M18 6L6 18',
  lock: 'M6 11h12v10H6zM8 11V7a4 4 0 0 1 8 0v4',
  update: 'M20 11a8 8 0 0 0-14.6-3.5L3 10M3 4v6h6M4 13a8 8 0 0 0 14.6 3.5L21 14M21 20v-6h-6',
  calendar: 'M4 6h16v14H4zM4 10h16M8 3v5M16 3v5',
  warning: 'M10.3 4.2 2.5 18a2 2 0 0 0 1.7 3h15.6a2 2 0 0 0 1.7-3L13.7 4.2a2 2 0 0 0-3.4 0zM12 9v4M12 17h.01',
} as const

export type IconName = keyof typeof PATHS

export function Icon({ name, size = 16, className }: { readonly name: IconName; readonly size?: number; readonly className?: string }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" className={className}>
      <path d={PATHS[name]} />
    </svg>
  )
}
