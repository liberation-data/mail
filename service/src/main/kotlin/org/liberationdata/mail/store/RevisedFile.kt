package org.liberationdata.mail.store

import com.fasterxml.jackson.module.kotlin.KotlinFeature
import com.fasterxml.jackson.module.kotlin.jsonMapper
import com.fasterxml.jackson.module.kotlin.kotlinModule
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * What someone made in Mail and it keeps whole, one [T] in a [file] of its own (null: in memory only, as in tests), each
 * change on top of the [rev] it was read as: so an older Mail, which doesn't know it, doesn't leave it out of a file it writes,
 * and one window's change isn't made over another's. [none] is what there is before the first.
 */
class RevisedFile<T : Any>(private val file: Path?, private val type: Class<T>, private val none: T, private val rev: (T) -> Long) {
    /** Strict: by default a null in a list would be taken for one of its things. */
    private val json = jsonMapper { addModule(kotlinModule { enable(KotlinFeature.StrictNullChecks) }) }
    private var cached: T? = null

    @Synchronized
    fun get(): T = cached ?: read().also { cached = it }

    /**
     * A damaged file is kept beside the new one, not written over. One the disk doesn't give, or that can't be put
     * aside, isn't nothing: that is thrown, and it is read again when next asked for.
     */
    private fun read(): T = onDisk {
        val file = file?.takeIf { Files.exists(it) } ?: return@onDisk none
        val bytes = Files.readAllBytes(file)
        runCatching { requireNotNull(json.readValue(bytes, type)) }.getOrElse {
            Files.move(file, file.resolveSibling("${file.fileName}.damaged"), StandardCopyOption.REPLACE_EXISTING)
            none
        }
    }

    /** What the disk fails at, told apart from a window that went away (an [IOException] too, which the API doesn't answer). */
    private fun <R> onDisk(work: () -> R): R = try {
        work()
    } catch (e: IOException) {
        throw UncheckedIOException(e)
    }

    /**
     * Keeps [next] in place of that of [before], its own rev one more; null, and nothing is kept, where another window has
     * changed it since.
     *
     * @throws UncheckedIOException it couldn't be written, and the one before is kept
     */
    @Synchronized
    fun put(before: Long, next: T): T? {
        if (before != rev(get())) return null
        if (file != null) onDisk { OwnerOnly.write(file, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(next)) }
        cached = next
        return next
    }
}
