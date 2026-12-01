package com.panomc.platform.node

/**
 * Who owns a node's connection when it is not this Pano. [PANO_HOST]: a Pano Host Minecraft server the
 * control plane paired with this hosted instance (host-api.md §Pano pairing). It is linked, renamed and
 * unlinked on panomc.com; the panel cannot delete it or change its connection.
 */
enum class NodeManagedBy {
    PANO_HOST
}
