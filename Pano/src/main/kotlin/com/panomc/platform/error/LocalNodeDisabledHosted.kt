package com.panomc.platform.error

import com.panomc.platform.model.Error

/**
 * This Pano runs on Pano Host, where a local node is never allowed, whatever `local-node.enabled`
 * says: Minecraft servers run apart from the website and are added from the Pano Host account.
 *
 * Its own error code so the panel can say exactly that and link to Pano Host instead of showing a
 * generic "could not start" message. Remote node pairing is unaffected.
 */
class LocalNodeDisabledHosted(
    statusMessage: String = "",
    extras: Map<String, Any?> = mapOf()
) : Error("LOCAL_NODE_DISABLED_HOSTED", 400, statusMessage, extras)
