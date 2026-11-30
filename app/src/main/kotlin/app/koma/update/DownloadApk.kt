package app.koma.update

import app.koma.data.HttpException
import app.koma.data.cancelWithCoroutine
import java.io.File
import java.io.IOException
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.buffer
import okio.sink

/**
 * Downloads [url] into [apk], reporting the bytes done and the total, null when unknown. Blocks.
 */
fun downloadApk(
    http: OkHttpClient,
    url: String,
    apk: File,
    onProgress: (done: Long, total: Long?) -> Unit,
) = downloadApk(http.newCall(Request.Builder().url(url).build()), apk, onProgress)

internal suspend fun downloadApkCancellable(
    http: OkHttpClient,
    url: String,
    apk: File,
    onProgress: (done: Long, total: Long?) -> Unit,
) {
    val call = http.newCall(Request.Builder().url(url).build())
    call.cancelWithCoroutine { downloadApk(call, apk, onProgress) }
}

private fun downloadApk(call: Call, apk: File, onProgress: (Long, Long?) -> Unit) {
    checkNotNull(apk.parentFile).mkdirs()
    // A download cut short never leaves a partial APK at [apk].
    val partial = File(apk.path + ".part")
    try {
        call.execute().use { response ->
            if (!response.isSuccessful) throw HttpException(response.code)
            val total = response.body.contentLength().takeIf { it >= 0 }
            if (total != null) onProgress(0L, total)
            val source = response.body.source()
            partial.sink().buffer().use { sink ->
                var done = 0L
                while (true) {
                    val read = source.read(sink.buffer, 64 * 1024L)
                    if (read == -1L) break
                    sink.emitCompleteSegments()
                    done += read
                    onProgress(done, total)
                }
            }
        }
        if (!partial.renameTo(apk)) throw IOException("Could not move the APK into place.")
    } finally {
        partial.delete()
    }
}
