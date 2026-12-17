package com.synapse.wa.service.accessibility

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/** Live UI progress snapshot published while a confirmed cleanup run is executing. */
data class CleanupProgressState(
    val runId: String,
    val isDryRun: Boolean,
    val currentIndex: Int,
    val totalCount: Int,
    val currentChatTitle: String,
    val statusText: String,
)

/**
 * Coordinates the UI, Notification Abort receiver, CleanupOrchestrator, and bound
 * [SynapseAccessibilityService] without fixed polling loops.
 */
@Singleton
class CleanupExecutionBridge
    @Inject
    constructor() {
        private val driverRef = AtomicReference<AccessibilityDriver?>(null)
        private val abortFlag = AtomicBoolean(false)
        private val abortReasonRef = AtomicReference<String?>(null)

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _progress = MutableStateFlow<CleanupProgressState?>(null)
        val progress: StateFlow<CleanupProgressState?> = _progress.asStateFlow()

        private val _serviceConnected = MutableStateFlow(false)
        val serviceConnected: StateFlow<Boolean> = _serviceConnected.asStateFlow()

        internal val windowEvents = Channel<Long>(capacity = Channel.CONFLATED)

        fun attachDriver(driver: AccessibilityDriver) {
            driverRef.set(driver)
            _serviceConnected.value = true
        }

        fun detachDriver() {
            driverRef.set(null)
            _serviceConnected.value = false
            if (_isRunning.value) {
                requestAbort("ACCESSIBILITY_SERVICE_DISCONNECTED")
            }
        }

        fun currentDriver(): AccessibilityDriver? = driverRef.get()

        fun beginRun(progress: CleanupProgressState) {
            abortFlag.set(false)
            abortReasonRef.set(null)
            _isRunning.value = true
            _progress.value = progress
        }

        fun updateProgress(progress: CleanupProgressState) {
            _progress.value = progress
        }

        fun endRun() {
            _isRunning.value = false
            _progress.value = null
        }

        fun requestAbort(reason: String = "USER_ABORT") {
            abortReasonRef.compareAndSet(null, reason)
            abortFlag.set(true)
            windowEvents.trySend(System.nanoTime())
        }

        fun isAbortRequested(): Boolean = abortFlag.get()

        fun abortReason(): String = abortReasonRef.get() ?: "USER_ABORT"

        fun onAccessibilityWindowEvent(timestampMs: Long) {
            if (_isRunning.value) {
                windowEvents.trySend(timestampMs)
            }
        }
    }
