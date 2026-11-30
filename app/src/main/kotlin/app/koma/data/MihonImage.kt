package app.koma.data

import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Response

internal suspend fun <T> HttpSource.withMihonImage(page: Page, read: suspend (Response) -> T): T {
    if (page.imageUrl == null) page.imageUrl = getImageUrl(page)
    val call = imageCall(page)
    return call.cancelWithCoroutine { call.awaitSuccess().use { read(it) } }
}
