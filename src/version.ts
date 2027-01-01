/*
 * Which Mail this is, as About and the splash say it. Only a release build stamps its tag's version into package.json
 * (.github/workflows/release.yml), and that isn't committed, so package.json's is right in a packaged Mail alone. Run
 * from source (the desktop app's `app.isPackaged`, or a browser tab) Mail says its commit instead (#845).
 */

/** package.json's version, and the commit the page was built from (null: not from a git checkout): vite.config.ts. */
declare const __MAIL_VERSION__: string
declare const __MAIL_COMMIT__: { readonly hash: string; readonly date: string } | null

/** Whether this Mail is packaged. Read as the page loads: the app says so at once (electron/preload.cjs). */
const PACKAGED = (globalThis as { mailNative?: { packaged?: boolean } }).mailNative?.packaged === true

/** This Mail's version; null run from source. */
export const RELEASE: string | null = PACKAGED ? __MAIL_VERSION__ : null

/** What to call a Mail run from source, with the commit it was built from when that is known. */
export const developmentBuild = (commit: { readonly hash: string; readonly date: string } | null = __MAIL_COMMIT__): string =>
  commit ? `Development build ${commit.hash} (${commit.date})` : 'Development build'
