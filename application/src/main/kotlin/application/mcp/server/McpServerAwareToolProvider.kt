package application.mcp.server

import io.modelcontextprotocol.server.McpSyncServer

interface McpServerAwareToolProvider: McpToolProvider {
    fun onServerReady(server: McpSyncServer)
}
