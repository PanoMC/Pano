package com.panomc.platform.db.migration

import com.panomc.platform.annotation.Migration
import com.panomc.platform.db.DatabaseMigration
import io.vertx.sqlclient.SqlClient

/**
 * Pano Host pairing (host-api.md §Pano pairing): a node can be managed by the Pano Host control plane.
 *
 * - `node.managedBy`: null = this Pano's own node, `PANO_HOST` = a linked Pano Host Minecraft server.
 * - `node.hostWorkloadId`: that server's workload, so a re-pair refreshes the same row.
 * - `node.hostUnavailable`: the control plane stopped listing it; kept with its servers, refused on the socket.
 *
 * Every existing node is this Pano's own, which is what the defaults say.
 */
@Migration
class DatabaseMigration72to73 : DatabaseMigration(
    72,
    73,
    "Add Pano Host managed nodes"
) {
    override val handlers: List<suspend (SqlClient) -> Unit> = listOf(
        addColumn("`managedBy` varchar(16) DEFAULT NULL"),
        addColumn("`hostWorkloadId` varchar(64) DEFAULT NULL"),
        addColumn("`hostUnavailable` tinyint(1) NOT NULL DEFAULT 0")
    )

    private fun addColumn(definition: String): suspend (sqlClient: SqlClient) -> Unit =
        { sqlClient: SqlClient ->
            addMissingColumns(
                sqlClient,
                "${getTablePrefix()}node",
                definition.substringAfter('`').substringBefore('`') to definition.substringAfter("` ")
            )
        }
}
