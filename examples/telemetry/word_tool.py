# /// script
# requires-python = ">=3.10"
# dependencies = [
#     "mcp==2.4.0",
#     "opentelemetry-sdk==1.41.0",
#     "opentelemetry-exporter-otlp-proto-http==1.41.0",
# ]
# ///
"""An MCP tool in Python that puts its own span in the calling agent's trace.

LangBraid sends the trace in the tool call's _meta when McpServers has
callMeta(() -> TraceContext.inject(openTelemetry)). The span goes to the endpoint in
OTEL_EXPORTER_OTLP_ENDPOINT, over OTLP/HTTP.

Run with: uv run --script word_tool.py
"""

import os

from mcp.server.mcpserver import Context, MCPServer
from opentelemetry import propagate
from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.trace import SpanKind

provider = TracerProvider(resource=Resource.create(
    {"service.name": os.environ.get("OTEL_SERVICE_NAME", "word-tool")}))
# Sent at once: a stdio server can be stopped as soon as its caller is done.
provider.add_span_processor(SimpleSpanProcessor(OTLPSpanExporter()))
tracer = provider.get_tracer("word-tool")

server = MCPServer("langbraid-word-tool")


@server.tool(description="Counts the words in a text.")
def word_count(text: str, ctx: Context) -> int:
    meta = ctx.request_context.meta or {}
    caller = propagate.extract(dict(meta))
    with tracer.start_as_current_span("tools/call word_count", context=caller,
                                      kind=SpanKind.SERVER) as span:
        span.set_attribute("gen_ai.tool.name", "word_count")
        span.set_attribute("mcp.method.name", "tools/call")
        return len(text.split())


if __name__ == "__main__":
    server.run()
