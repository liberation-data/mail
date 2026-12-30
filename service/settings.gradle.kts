rootProject.name = "mail-service"

dependencyResolutionManagement {
    // Here rather than in the build script: one place says where every dependency may come from.
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
        // Embabel's own repository, for embabel-agent-rag-graph's 0.6.0 snapshot (#413), whose first release with SQLite
        // isn't out (embabel-agent-rag-graph#92), and its build parent, which isn't on Maven Central. Only Embabel's
        // groups are looked for there, and nothing else could come from it; the build verifies each file's checksum
        // (gradle/verification-metadata.xml) wherever it comes from. Goes with the snapshot.
        maven("https://repo.embabel.com/artifactory/libs-snapshot") {
            name = "embabel"
            content { includeGroupByRegex("com\\.embabel(\\..+)?") }
        }
    }
}
