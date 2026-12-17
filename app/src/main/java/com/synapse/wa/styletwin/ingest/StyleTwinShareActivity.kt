package com.synapse.wa.styletwin.ingest

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.synapse.wa.MainActivity
import com.synapse.wa.styletwin.service.StyleTwinNotificationHelper
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** In-memory handoff holding a user-shared `.txt` / `.zip` WhatsApp export URI for Sources UI. */
@Singleton
class PendingSharedExportHolder
    @Inject
    constructor() {
        private val pendingState = MutableStateFlow<Pair<Uri, String?>?>(null)
        val pendingExport: StateFlow<Pair<Uri, String?>?> = pendingState.asStateFlow()

        fun stageSharedExport(
            uri: Uri,
            mimeType: String?,
        ) {
            pendingState.value = uri to mimeType
        }

        fun consume(): Pair<Uri, String?>? {
            val current = pendingState.value
            pendingState.value = null
            return current
        }
    }

/**
 * Target activity for WhatsApp's "Export chat -> Share to Synapse.WA" flow.
 * Never auto-imports samples silently; stages the read-only URI and opens Style Twin Sources
 * where the user explicitly selects contacts & confirms "Which participant is YOU?".
 */
@AndroidEntryPoint
class StyleTwinShareActivity : ComponentActivity() {
    @Inject
    lateinit var sharedExportHolder: PendingSharedExportHolder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val streamUri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            if (streamUri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        streamUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                sharedExportHolder.stageSharedExport(streamUri, intent.type)
            }
        }
        val forward =
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(StyleTwinNotificationHelper.EXTRA_OPEN_CHAT_KEY, ROUTE_SOURCES_TAG)
            }
        startActivity(forward)
        finish()
    }

    companion object {
        const val ROUTE_SOURCES_TAG = "__STYLE_TWIN_SOURCES__"
    }
}
