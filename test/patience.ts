/* How long waitFor and findBy… wait in a page's test: its 1 s is too short on a busy computer (test times: vite.config.ts). */
if (typeof document !== 'undefined') {
  const { configure } = await import('@testing-library/react')
  configure({ asyncUtilTimeout: 10_000 })
}
