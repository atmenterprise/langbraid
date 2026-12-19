# /// script
# requires-python = ">=3.10"
# dependencies = ["mcp==2.4.0"]
# ///
"""An MCP tool written in Python, for a LangBraid agent to call over stdio.

Run with: uv run --script server.py
"""

from mcp.server.mcpserver import MCPServer
from mcp.types import ToolAnnotations

server = MCPServer("langbraid-python-tools")


@server.tool(
    description="Counts the words in a text.",
    # Only a claim. LangBraid ignores it unless the application gives the tool a rating.
    annotations=ToolAnnotations(readOnlyHint=True),
)
def word_count(text: str) -> int:
    return len(text.split())


if __name__ == "__main__":
    server.run()
