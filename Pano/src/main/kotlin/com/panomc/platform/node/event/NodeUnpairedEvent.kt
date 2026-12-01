package com.panomc.platform.node.event

import com.panomc.platform.annotation.Event
import com.panomc.platform.db.model.Node
import com.panomc.platform.hosted.PanoHostNodeService
import com.panomc.platform.node.NodeEvent
import com.panomc.platform.node.NodeEventResponse
import com.panomc.platform.node.event.request.NodeUnpairedEventRequest

/**
 * A Pano Host node was unlinked on panomc.com (`NODE_UNPAIRED`, sent by the node right before it
 * closes its socket on `NODE_UNPAIR`): the node becomes unavailable at once, never deleted. Ignored
 * for a node this Pano owns: only a managed node can be unlinked by the control plane.
 */
@Event
class NodeUnpairedEvent(
    private val panoHostNodeService: PanoHostNodeService
) : NodeEvent<NodeUnpairedEventRequest, NodeEventResponse>() {
    override suspend fun handle(request: NodeUnpairedEventRequest, node: Node): NodeEventResponse? {
        panoHostNodeService.markUnpaired(node)

        return null
    }
}
