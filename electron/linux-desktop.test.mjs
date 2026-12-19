import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

const pkg = JSON.parse(readFileSync(new URL('../package.json', import.meta.url), 'utf8'))

// As Drivine Studio's linux-desktop.test.mjs: a Linux desktop puts a running window under the launcher whose .desktop
// entry's StartupWMClass is the window's class. Electron takes the class from package.json's desktopName, and
// electron-builder, with syncDesktopName, names the entry and its StartupWMClass after it: one name for all three.
describe('the Linux launcher', () => {
  it("names the window's class and the launcher's entry the same, liberation-mail", () => {
    expect(pkg.desktopName).toBe('liberation-mail.desktop')
    expect(pkg.build.linux.syncDesktopName).toBe(true)
  })

  it('asks for startup notification, so the dock shows Mail launching until its window comes (#51)', () => {
    // electron-builder writes StartupWMClass from desktopName by itself, but StartupNotify only when asked; both are
    // said here, so the entry never depends on what it guesses.
    expect(pkg.build.linux.desktop.entry.StartupNotify).toBe('true')
    expect(pkg.build.linux.desktop.entry.StartupWMClass).toBe(pkg.desktopName.replace(/\.desktop$/, ''))
  })

  it('is the entry the packages install, named as the executable', () => {
    expect(pkg.build.linux.executableName ?? pkg.name).toBe(pkg.desktopName.replace(/\.desktop$/, ''))
  })

  it('never installs a command called mail, which is mailx’s', () => {
    expect(pkg.build.linux.executableName).not.toBe('mail')
  })

  it('shows as Liberation Mail, with the icons the packages carry', () => {
    expect(pkg.build.linux.desktop.entry.Name).toBe('Liberation Mail')
    for (const size of [16, 32, 48, 128, 256, 512]) {
      expect(readFileSync(new URL(`build/icons/${size}x${size}.png`, import.meta.url)).subarray(1, 4).toString()).toBe('PNG')
    }
  })

  it('packs the service the app starts, with its Java runtime', () => {
    const [service] = pkg.build.extraResources
    expect(service).toMatchObject({ from: 'electron/service', to: 'service' })
    expect(service.filter).toEqual(expect.arrayContaining(['lib/**/*', 'jre/**/*', 'classpath.txt', 'parent-watch.jar']))
    expect(pkg.mailService.jre.modules).toEqual([...pkg.mailService.jre.modules].sort())
  })
})
