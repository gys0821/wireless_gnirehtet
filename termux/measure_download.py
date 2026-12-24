"""Measure a user-selected fixed file over the receiver's existing connection."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import http.client
import re
import time
from urllib.parse import urlsplit


def fetch(url):
    parts = urlsplit(url)
    if (parts.scheme not in ("https", "http") or not parts.hostname
            or parts.username is not None or parts.fragment):
        raise ValueError("Expected a direct HTTP(S) URL")
    connection = http.client.HTTPSConnection if parts.scheme == "https" else http.client.HTTPConnection
    target = parts.path or "/"
    if parts.query:
        target += "?" + parts.query
    digest = hashlib.sha256()
    received = 0
    client = connection(parts.hostname, parts.port, timeout=60)
    try:
        client.request("GET", target, headers={
            "Cache-Control": "no-cache", "Accept-Encoding": "identity", "Connection": "close",
        })
        with client.getresponse() as response:
            length = response.getheader("Content-Length", "")
            if (response.status != 200 or not re.fullmatch(r"[0-9]{1,19}", length)
                    or response.getheader("Transfer-Encoding") is not None
                    or response.getheader("Content-Encoding", "identity").lower() != "identity"):
                raise ValueError("Expected a complete unencoded file with Content-Length")
            while chunk := response.read(65536):
                digest.update(chunk)
                received += len(chunk)
            if not received or received != int(length):
                raise ValueError("Incomplete or empty file")
    finally:
        client.close()
    return received, digest.hexdigest()


def measure(url, streams, expected=None):
    # Independent requests download the complete file once per connection.
    start = time.monotonic_ns()
    with ThreadPoolExecutor(max_workers=streams) as pool:
        results = list(pool.map(fetch, [url] * streams))
    elapsed = max(1, time.monotonic_ns() - start)
    size, digest = results[0]
    if len(set(results)) != 1 or (expected is not None and digest != expected.lower()):
        raise ValueError("Files differ")
    total = size * streams
    return (f"streams={streams} bytes={total} seconds={elapsed / 1e9:.3f} "
            f"Mbps={total * 8000 / elapsed:.3f} sha256={digest}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("url", help="Direct URL of a fixed test file with a known length")
    parser.add_argument("--streams", type=int, choices=[1, 4], default=1,
                        help="Each stream downloads the entire file once")
    parser.add_argument("--sha256", help="Expected SHA-256 of one copy")
    args = parser.parse_args()
    if args.sha256 and not re.fullmatch(r"[a-fA-F0-9]{64}", args.sha256):
        parser.error("Supply a 64-digit SHA-256 value.")
    try:
        print(measure(args.url, args.streams, args.sha256))
    except (OSError, http.client.HTTPException, ValueError):
        # Request targets, exception text and reply headers may contain secrets.
        raise SystemExit("Download failed. Check connection, direct URL, file length and SHA-256.") from None
