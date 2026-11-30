package app.koma

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import app.koma.ui.KomaApp
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

class MainActivity : ComponentActivity() {
    private val opens = Channel<DownloadTarget>(Channel.CONFLATED)
    private val openRequests = opens.receiveAsFlow()

    private val app
        get() = application as KomaApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        app.browser.attach(this)
        setContent { KomaApp(app.container, openRequests) }
        if (savedInstanceState == null) {
            openDownload(intent)
            askToNotify()
        }
    }

    /** Android 13 hides notifications unless allowed. */
    private fun askToNotify() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}.launch(permission)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openDownload(intent)
        val uri = intent.data ?: return
        if (uri.scheme == "koma" && uri.host == "auth") app.browser.onRedirect(uri)
    }

    private fun openDownload(intent: Intent) {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        DownloadTarget.entries
            .firstOrNull { it.openAction == intent.action }
            ?.let {
                opens.trySend(it)
            }
    }

    override fun onPause() {
        super.onPause()
        app.browser.onPause()
    }

    override fun onResume() {
        super.onResume()
        app.browser.onResume()
    }
}
