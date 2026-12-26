package com.synapse.wa.service.accessibility

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.PowerManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import androidx.core.view.setPadding
import com.synapse.wa.R
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.ingest.AccessibilityCaptureCoordinator
import com.synapse.wa.styletwin.ingest.CaptureTextEvent
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

/**
 * Package-scoped AccessibilityService driving WhatsApp & WhatsApp Business deletion UI
 * strictly when invoked by [CleanupOrchestrator] with a valid UI [ConfirmToken].
 */
@AndroidEntryPoint
class SynapseAccessibilityService : AccessibilityService() {
    @Inject
    lateinit var bridge: CleanupExecutionBridge

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var overlayJob: Job? = null
    private var abortHudView: View? = null

    private val driver =
        object : AccessibilityDriver {
            override suspend fun launchPackage(packageName: String): Boolean {
                val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                return runCatching {
                    startActivity(launchIntent)
                    true
                }.getOrDefault(false)
            }

            override suspend fun awaitWindowUpdate(timeoutMs: Long): Boolean {
                val event =
                    withTimeoutOrNull(timeoutMs) {
                        bridge.windowEvents.receive()
                    }
                return event != null
            }

            override fun rootNode(): UiNode? = resolveBestWindowRoot()?.let { AndroidUiNode(it) }

            override fun performGlobalBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

            override fun isDeviceLockedOrScreenOff(): Boolean {
                val km = getSystemService(KeyguardManager::class.java)
                val pm = getSystemService(PowerManager::class.java)
                val locked = km?.isKeyguardLocked ?: false
                val interactive = pm?.isInteractive ?: true
                return locked || !interactive
            }
        }

    override fun onServiceConnected() {
        super.onServiceConnected()
        bridge.attachDriver(driver)
        overlayJob?.cancel()
        overlayJob =
            serviceScope.launch {
                bridge.isRunning.collectLatest { running ->
                    if (running) showAbortHud() else hideAbortHud()
                }
            }
        Timber.i("SynapseAccessibilityService connected")
    }

    @Inject
    lateinit var styleTwinPrefs: StyleTwinPreferences

    @Inject
    lateinit var styleTwinCaptureCoordinator: AccessibilityCaptureCoordinator

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        if (bridge.isRunning.value) {
            if (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b" || pkg == "android") {
                bridge.onAccessibilityWindowEvent(event.eventTime)
            }
            return
        }
        handleStyleTwinCaptureEvent(event, pkg)
    }

    private fun handleStyleTwinCaptureEvent(
        event: AccessibilityEvent,
        pkg: String?,
    ) {
        if (!::styleTwinCaptureCoordinator.isInitialized || !::styleTwinPrefs.isInitialized) return
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") {
            styleTwinCaptureCoordinator.clearEphemeralBuffer()
            return
        }
        val eventType = event.eventType
        if (eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
            eventType != AccessibilityEvent.TYPE_VIEW_CLICKED
        ) {
            return
        }
        val src = event.source ?: return
        val rootSnapshot = rootInActiveWindow?.let { AndroidUiNode(it) }
        val activeTitle =
            rootSnapshot?.let { root ->
                WhatsAppNodeMatcher.findFirstNode(root) { node ->
                    node.viewIdResourceName in WhatsAppSelectorRegistry.conversationScreenMarkerIds &&
                        !(node.className.orEmpty().contains("EditText", ignoreCase = true)) &&
                        !node.text.isNullOrBlank()
                }?.text
            }
        val viewId = src.viewIdResourceName
        val desc = src.contentDescription?.toString().orEmpty()
        val isSend =
            eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
                (
                    viewId == "com.whatsapp:id/send" ||
                        viewId == "com.whatsapp.w4b:id/send" ||
                        desc.equals("Send", ignoreCase = true)
                )
        val captureEvent =
            CaptureTextEvent(
                packageName = pkg,
                viewIdResourceName = viewId,
                className = src.className?.toString(),
                isPasswordField = src.isPassword,
                activeChatTitle = activeTitle,
                textValue = src.text?.toString().orEmpty(),
                isSendClick = isSend,
                rootNode = rootSnapshot,
            )
        serviceScope.launch {
            styleTwinCaptureCoordinator.onEvent(captureEvent)
        }
    }

    override fun onInterrupt() {
        bridge.requestAbort("ACCESSIBILITY_INTERRUPTED")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        hideAbortHud()
        bridge.detachDriver()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        hideAbortHud()
        bridge.detachDriver()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun resolveBestWindowRoot() =
        rootInActiveWindow?.takeIf { node ->
            val pkg = node.packageName?.toString()
            pkg in WHATSAPP_PACKAGES
        } ?: windows.orEmpty()
            .asSequence()
            .filter { win ->
                win.type == AccessibilityWindowInfo.TYPE_APPLICATION
            }
            .sortedByDescending { it.layer }
            .mapNotNull { it.root }
            .firstOrNull { root ->
                root.packageName?.toString() in WHATSAPP_PACKAGES
            }
            ?: rootInActiveWindow

    private fun showAbortHud() {
        if (abortHudView != null) return
        runCatching {
            val wm = getSystemService(WindowManager::class.java) ?: return
            val pillBg =
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 999f
                    setColor(Color.parseColor("#FCA5A5"))
                    setStroke(2, Color.parseColor("#1C2333"))
                }
            val btn =
                Button(this).apply {
                    text = getString(R.string.action_abort_cleanup)
                    background = pillBg
                    setTextColor(Color.parseColor("#0E1118"))
                    typeface = Typeface.DEFAULT_BOLD
                    isAllCaps = false
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(28)
                    contentDescription = getString(R.string.action_abort_cleanup)
                    setOnClickListener { bridge.requestAbort("OVERLAY_ABORT_BUTTON") }
                }
            val params =
                WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    x = 24
                    y = 120
                }
            wm.addView(btn, params)
            abortHudView = btn
        }.onFailure { err ->
            Timber.w(err, "Unable to attach accessibility abort overlay")
        }
    }

    private fun hideAbortHud() {
        val view = abortHudView ?: return
        abortHudView = null
        runCatching {
            getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }
    }

    companion object {
        private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
    }
}
