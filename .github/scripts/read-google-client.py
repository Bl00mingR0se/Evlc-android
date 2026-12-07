#!/usr/bin/env python3
"""Reads the client file that the Google Cloud Console lets you download (client_secret_....json) from the standard
input, and prints the client ID on the first line and the client secret on the second.

Used by the build workflow, so that the whole file can be pasted into one GitHub secret instead of copying two long
values by hand. Nothing but those two lines is ever printed; a problem is reported without echoing the content,
because the content holds a secret. Run it with python3 -I.
"""
import json
import sys

try:
    data = json.load(sys.stdin)
    # "installed" for desktop and TV clients, "web" for web clients
    client = data.get("installed") or data.get("web") or data
    client_id = str(client["client_id"]).strip()
    client_secret = str(client["client_secret"]).strip()
    if not client_id or not client_secret:
        raise ValueError("empty")
except Exception:
    print("not a Google client file (no client_id and client_secret in it)", file=sys.stderr)
    sys.exit(1)

print(client_id)
print(client_secret)
