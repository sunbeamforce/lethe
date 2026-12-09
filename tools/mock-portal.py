#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
"""A stand-in for the Maven Central Portal's publisher API, for rehearsals on localhost (tools/central-rehearsal.sh): accepts the plugin's bundle upload, stores it
as the file given as argv[2] (default /tmp/mock-bundle.zip) and reports the deployment as VALIDATED. It validates nothing and contacts nothing. Usage: tools/mock-portal.py [port] [bundle-file]"""
import http.server, sys, re, json, uuid, os
OUT = sys.argv[2] if len(sys.argv) > 2 else "/tmp/mock-bundle.zip"; DEP = str(uuid.uuid4())
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, f, *a): sys.stderr.write("MOCK " + (f % a) + "\n")
    def do_POST(self):
        n = int(self.headers.get("Content-Length", 0)); body = self.rfile.read(n) if n else b""
        if self.path.startswith("/api/v1/publisher/upload"):
            ctype = self.headers.get("Content-Type", ""); b = re.search(r'boundary=([^;]+)', ctype).group(1).strip('"').encode()
            part = body.split(b"--" + b)[1]; data = part.split(b"\r\n\r\n", 1)[1].rsplit(b"\r\n", 1)[0]
            open(OUT, "wb").write(data); sys.stderr.write(f"MOCK upload {self.path} bundle {len(data)} bytes auth={'yes' if self.headers.get('Authorization') else 'no'}\n")
            self.send_response(201); self.send_header("Content-Type", "text/plain"); self.end_headers(); self.wfile.write(DEP.encode())
        elif self.path.startswith("/api/v1/publisher/status"):
            self.send_response(200); self.send_header("Content-Type", "application/json"); self.end_headers()
            self.wfile.write(json.dumps({"deploymentId": DEP, "deploymentName": "mock", "deploymentState": "VALIDATED", "purls": []}).encode())
        else: self.send_response(404); self.end_headers()
http.server.HTTPServer(("127.0.0.1", int(sys.argv[1]) if len(sys.argv) > 1 else 18765), H).serve_forever()
