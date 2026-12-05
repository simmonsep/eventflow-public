#!/usr/bin/env python3
"""An endpoint that answers 202 and does nothing else.

Calibrating the load generator needs a receiver that never becomes the limit: if the sender's
ceiling is measured against the ingest path, a change in the ingest path looks like a change in the
sender. This answers every POST with 202, keeps the connection alive, and reads the body so the
client's write is actually completed rather than left in the socket buffer.

Usage: null-acceptor.py --port 3299 [--host 127.0.0.1]

The host is an option because in a split run the acceptor lives on the measured machine and the
sender reaches it over the private network: bound to loopback it would be unreachable, and bound to
0.0.0.0 it would listen on the public interface as well.
"""

import argparse
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_POST(self):  # noqa: N802 - the name is the protocol
        length = int(self.headers.get("content-length") or 0)
        if length:
            self.rfile.read(length)
        self.send_response(202)
        self.send_header("content-length", "0")
        self.end_headers()

    def log_message(self, *args):  # keep the calibration output clean
        pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=3299)
    parser.add_argument("--host", default="127.0.0.1",
                        help="the address to listen on; a split run uses the machine's private one")
    args = parser.parse_args()
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    server.daemon_threads = True
    print("null acceptor on %s:%d" % (args.host, args.port), file=sys.stderr, flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
