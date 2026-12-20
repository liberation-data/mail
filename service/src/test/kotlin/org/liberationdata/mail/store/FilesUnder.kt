package org.liberationdata.mail.store

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Every plain file under [top], as Mail goes on writing there: one taken away between being listed and looked at isn't
 * there. `Files.walk` fails at that, and whoever is cut off as they write takes their temporary file away when they can.
 */
fun filesUnder(top: Path): List<Path> {
    val found = mutableListOf<Path>()
    Files.walkFileTree(top, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
            if (attributes.isRegularFile) found.add(file)
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, e: IOException): FileVisitResult = if (e is NoSuchFileException) FileVisitResult.CONTINUE else throw e
    })
    return found
}
