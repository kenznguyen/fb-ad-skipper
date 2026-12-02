from __future__ import annotations

import argparse

from .server import serve


def main():
    parser = argparse.ArgumentParser(description="Bot Control Center dashboard")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    serve(host=args.host, port=args.port)


if __name__ == "__main__":
    main()
