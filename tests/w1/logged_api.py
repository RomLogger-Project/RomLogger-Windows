"""製品Server（実物）をそのまま動かし、計測データの要求の Content-Encoding だけを1行ずつ W1_BATCH_LOG へ書く。試験専用。"""
import os

from product_v1.api import app as api


async def app(scope, receive, send):
    if scope["type"] == "http" and scope["path"] == "/api/agent/v1/telemetry/batches":
        encoding = dict(scope["headers"]).get(b"content-encoding", b"-").decode("latin-1")
        with open(os.environ["W1_BATCH_LOG"], "a", encoding="utf-8") as f:
            f.write(encoding + "\n")
    await api(scope, receive, send)
