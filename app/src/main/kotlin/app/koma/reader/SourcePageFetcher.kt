package app.koma.reader

import app.koma.data.ReaderPage
import app.koma.data.withMihonImage
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import okio.Buffer
import okio.Path.Companion.toOkioPath

class SourcePageKeyer : Keyer<ReaderPage> {
    override fun key(data: ReaderPage, options: Options): String = data.cacheKey
}

class SourcePageFetcher(
    private val data: ReaderPage,
    private val options: Options,
    private val cache: DiskCache?,
) : Fetcher {
    override suspend fun fetch(): SourceFetchResult {
        data.localFile?.let { file ->
            return SourceFetchResult(
                ImageSource(file.toOkioPath(), options.fileSystem),
                null,
                DataSource.DISK,
            )
        }
        val key = options.diskCacheKey ?: data.cacheKey
        val files = cache?.fileSystem ?: options.fileSystem
        if (options.diskCachePolicy.readEnabled) {
            cache?.openSnapshot(key)?.let { snapshot ->
                try {
                    val mime = files.read(snapshot.metadata) { readUtf8() }.ifEmpty { null }
                    return SourceFetchResult(
                        ImageSource(snapshot.data, files, key, snapshot),
                        mime,
                        DataSource.DISK,
                    )
                } catch (error: Throwable) {
                    snapshot.close()
                    throw error
                }
            }
        }
        if (!options.networkCachePolicy.readEnabled) throw IOException("Page is not cached.")
        return data.source.withMihonImage(data.page) { response ->
            val bytes = Buffer().apply { writeAll(response.body.source()) }
            val mime = response.body.contentType()?.toString()
            if (options.diskCachePolicy.writeEnabled) {
                cache?.openEditor(key)?.let { editor ->
                    try {
                        files.write(editor.metadata) { writeUtf8(mime.orEmpty()) }
                        files.write(editor.data) { writeAll(bytes.clone()) }
                        coroutineContext.ensureActive()
                        editor.commitAndOpenSnapshot()?.let { snapshot ->
                            return@withMihonImage SourceFetchResult(
                                ImageSource(snapshot.data, files, key, snapshot),
                                mime,
                                DataSource.NETWORK,
                            )
                        }
                    } catch (error: Throwable) {
                        editor.abort()
                        throw error
                    }
                }
            }
            SourceFetchResult(ImageSource(bytes, files), mime, DataSource.NETWORK)
        }
    }

    class Factory : Fetcher.Factory<ReaderPage> {
        override fun create(data: ReaderPage, options: Options, imageLoader: ImageLoader): Fetcher =
            SourcePageFetcher(data, options, imageLoader.diskCache)
    }
}
