package application.mcp.server

import io.modelcontextprotocol.server.McpSyncServer

/** Optional lifecycle hook for tool providers that need to update the active MCP server. */
interface McpServerAwareToolProvider {
    /** Called after the server has been built and before the stdio session starts. */
    fun onServerReady(server: McpSyncServer)
}
