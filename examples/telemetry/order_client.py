# /// script
# requires-python = ">=3.10"
# dependencies = [
#     "opentelemetry-sdk==1.41.0",
#     "opentelemetry-exporter-otlp-proto-http==1.41.0",
# ]
# ///
"""A Python program that starts a run on a LangBraid server inside its own span.

The client sends the span's traceparent, so the server's run, and the tools the run calls, join
this trace. Needs the langbraid client on PYTHONPATH (clients/python), LANGBRAID_URL, and
OTEL_EXPORTER_OTLP_ENDPOINT. Prints the trace ID.

Run with: PYTHONPATH=clients/python uv run --script order_client.py
"""

import os

from langbraid import Client
from opentelemetry import trace
from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor

provider = TracerProvider(resource=Resource.create(
    {"service.name": os.environ.get("OTEL_SERVICE_NAME", "order-client")}))
provider.add_span_processor(BatchSpanProcessor(OTLPSpanExporter()))
trace.set_tracer_provider(provider)
tracer = trace.get_tracer("order-client")

client = Client(os.environ["LANGBRAID_URL"], token=os.environ.get("LANGBRAID_TOKEN"))
with tracer.start_as_current_span("place order") as span:
    run = client.start(os.environ.get("LANGBRAID_TARGET", "counter"), "Count: tea for two")
    final = client.wait(run["id"])
    if final["status"] != "completed":
        raise SystemExit(f"The run is {final['status']}")
    trace_id = format(span.get_span_context().trace_id, "032x")
provider.shutdown()
print(trace_id)
