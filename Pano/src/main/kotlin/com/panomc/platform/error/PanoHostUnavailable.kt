package com.panomc.platform.error

import com.panomc.platform.model.Error

/** The Pano Host control plane could not be reached (network, 5xx, 429); the caller should retry. */
class PanoHostUnavailable(
    statusMessage: String = "",
    extras: Map<String, Any?> = mapOf()
) : Error("PANO_HOST_UNAVAILABLE", 503, statusMessage, extras)
