import art from './assets/splash-art.webp'

/** The top of each of first run's screens: the splash's picture, which it follows, with the app's name or its welcome in its sky. */
export function FirstRunPicture({ title }: { readonly title: string }) {
  return (
    <header className="first-run-picture">
      {/* Decorative: the words say what it is. */}
      <img src={art} alt="" width={1280} height={800} draggable={false} />
      <h1>{title}</h1>
    </header>
  )
}
