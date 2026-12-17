package com.synapse.wa.styletwin.domain.ml

import javax.inject.Inject
import javax.inject.Singleton

/**
 * `localOffline` flavor implementation compiling zero network clients or HTTP libraries.
 */
@Singleton
class FlavorCloudStyleProvider
    @Inject
    constructor() : CloudOptInProviderHook {
        override val isAvailableInBuild: Boolean = false

        override suspend fun isConfigured(): Boolean = false

        override suspend fun sanitizedPayloadPreview(request: StyleGenerationRequest): String = ""

        override suspend fun generateWithByoKey(request: StyleGenerationRequest): StyleGenerationResponse? = null
    }
