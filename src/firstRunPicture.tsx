import art from './assets/splash-art.webp'

/** The top of each of first run's screens: the splash's picture, which it follows, with the screen's title in its sky. */
export function FirstRunPicture({ id, title }: { readonly id?: string; readonly title: string }) {
  return (
    <header className="first-run-picture">
      {/* Decorative: the words say what it is. */}
      <img src={art} alt="" width={1280} height={800} draggable={false} />
      <h1 id={id}>{title}</h1>
    </header>
  )
}
