import http.server
from pathlib import Path
import tempfile
import shutil
import webbrowser

# Serve only reviewed application assets, never the whole repository.
ROOT=Path(__file__).resolve().parent
FILES=("index.html","core.js","adapters.js","vault.js","manifest.webmanifest","icon.svg","sw.js")
with tempfile.TemporaryDirectory(prefix="activity-local-") as tmp:
    for name in FILES:
        shutil.copyfile(ROOT/name,Path(tmp)/name)
    from functools import partial
    handler=partial(http.server.SimpleHTTPRequestHandler,directory=tmp)
    with http.server.ThreadingHTTPServer(("127.0.0.1",8765),handler) as server:
        print("Private local viewer: http://127.0.0.1:8765/ (Ctrl+C to stop)")
        webbrowser.open("http://127.0.0.1:8765/")
        try:server.serve_forever()
        except KeyboardInterrupt:pass
