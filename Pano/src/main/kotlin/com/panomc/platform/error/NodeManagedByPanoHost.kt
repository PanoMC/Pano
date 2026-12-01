package com.panomc.platform.error

import com.panomc.platform.model.Error

/**
 * The node is a Pano Host Minecraft server paired by the control plane (`managedBy = PANO_HOST`): it is
 * renamed, unlinked and deleted on panomc.com, never from the panel. `extras.manageUrl` links there.
 */
class NodeManagedByPanoHost(
    statusMessage: String = "",
    extras: Map<String, Any?> = mapOf()
) : Error("NODE_MANAGED_BY_PANO_HOST", 409, statusMessage, extras)
