package app.koma.data

import java.io.Closeable
import java.io.File
import java.io.IOException

internal class DownloadFiles(private val root: File) {
    private val held = mutableMapOf<String, Int>()
    private val removed = mutableSetOf<String>()

    /** The database publishes the attempt directory and page count as one ordered manifest. */
    fun stage(attempt: String): File =
        root.resolve(attempt).also {
            if (!it.mkdirs()) throw IOException("Couldn't stage chapter download.")
        }

    @Synchronized
    fun lease(attempt: String, count: Int): Lease? {
        val pages = List(count) { root.resolve(attempt).resolve(it.toString()) }
        if (pages.any { !it.isFile }) return null
        held[attempt] = (held[attempt] ?: 0) + 1
        return Lease(pages) { release(attempt) }
    }

    @Synchronized
    fun discard(attempt: String) {
        if (attempt in held) removed.add(attempt) else root.resolve(attempt).deleteRecursively()
    }

    fun cleanUnpublished(published: Set<String>) {
        root.listFiles()?.filterNot { it.name in published }?.forEach { discard(it.name) }
    }

    @Synchronized
    private fun release(attempt: String) {
        val count = held.getValue(attempt)
        if (count > 1) held[attempt] = count - 1
        else {
            held.remove(attempt)
            if (removed.remove(attempt)) discard(attempt)
        }
    }

    class Lease(val pages: List<File>, private val release: () -> Unit) : Closeable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            release()
        }
    }
}
