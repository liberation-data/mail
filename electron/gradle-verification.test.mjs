import { readFileSync, readdirSync } from 'node:fs'
import { expect, it } from 'vitest'

const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8')

// Gradle checks the service's libraries only while this file is there, and says nothing when it isn't (#616).
it("pins the service's libraries and Gradle plugins by SHA-256", () => {
  const list = read('service/gradle/verification-metadata.xml')
  expect(list).toContain('<verify-metadata>true</verify-metadata>')
  // Let through unchecked: an editor's files only.
  expect(list.match(/<trust .*/g)).toEqual([expect.stringContaining('file=".*-(sources|javadoc)[.]jar" regex="true"')])
  const files = list.match(/<artifact [\s\S]*?<\/artifact>/g) ?? []
  expect(files.length).toBeGreaterThan(0)
  expect(files.filter(f => !/<sha256 value="[0-9a-f]{64}"/.test(f))).toEqual([])
})

it('never turns that check off or down', () => {
  const workflows = readdirSync(new URL('../.github/workflows/', import.meta.url)).map(f => `.github/workflows/${f}`)
  const builds = ['service/gradle.properties', 'service/build.gradle.kts', 'service/settings.gradle.kts', 'service/gradlew',
    'service/gradlew.bat', 'electron/build-service.sh', 'package.json', ...workflows]
  // --dependency-verification or -F, org.gradle.dependency.verification, disableDependencyVerification(); and
  // --write-verification-metadata or -M, which lists what it downloads instead of checking it.
  const off = /([Dd]ependency[.-]?|write-)[Vv]erification|gradlew.*\s-[FM]/
  expect(builds.filter(f => off.test(read(f)))).toEqual([])
})
