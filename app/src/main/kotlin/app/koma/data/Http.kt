package app.koma.data

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** A reply whose status is not 2xx. */
class HttpException(val status: Int) : IOException("HTTP $status")

val json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}

/**
 * The app's HTTP client. GitHub refuses API requests without a User-Agent; a source's own reaches
 * its site.
 */
fun httpClient(): OkHttpClient =
    OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            chain.proceed(
                if (request.header("User-Agent") != null) request
                else request.newBuilder().header("User-Agent", "koma").build()
            )
        }
        .build()

/** Runs [request] and hands its response to [read], closing it after. Blocks. */
inline fun <T> OkHttpClient.call(request: Request, read: (Response) -> T): T =
    newCall(request).execute().use(read)

/** Cancels a call even while [work] is blocked reading the body, after headers have arrived. */
internal suspend fun <T> Call.cancelWithCoroutine(work: suspend () -> T): T = coroutineScope {
    val finished = CompletableDeferred<Unit>()
    // Start the watcher before the read, and let it run even if the reader's dispatcher is blocked.
    launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        try {
            finished.await()
        } catch (error: CancellationException) {
            cancel()
            throw error
        }
    }
    try {
        work()
    } catch (error: IOException) {
        // A closed socket may report IOException rather than the caller's cancellation.
        ensureActive()
        throw error
    } finally {
        finished.complete(Unit)
    }
}

/** The body of a 2xx reply to a GET of [url]. */
fun OkHttpClient.getText(url: String): String =
    call(Request.Builder().url(url).build()) { response ->
        if (!response.isSuccessful) throw HttpException(response.code)
        response.body.string()
    }

/** Runs [work], answering whether it failed on the network or on a reply it could not read. */
inline fun failed(work: () -> Unit): Boolean =
    try {
        work()
        false
    } catch (_: IOException) {
        true
    } catch (_: SerializationException) {
        true
    }
