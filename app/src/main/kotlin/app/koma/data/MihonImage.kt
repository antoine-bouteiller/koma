package app.koma.data

import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.Response

internal suspend fun <T> HttpSource.withMihonImage(page: Page, read: suspend (Response) -> T): T =
    coroutineScope {
        if (page.imageUrl == null) page.imageUrl = getImageUrl(page)
        val call = imageCall(page)
        val finished = CompletableDeferred<Unit>()
        // awaitSuccess wires cancellation only until headers; this also unblocks a stalled read.
        launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try {
                finished.await()
            } catch (error: CancellationException) {
                call.cancel()
                throw error
            }
        }
        try {
            call.awaitSuccess().use { read(it) }
        } finally {
            finished.complete(Unit)
        }
    }
