"""
A SIMULATED S3 for the rehearsal only: stores what is PUT and serves it on GET, in memory. It accepts any signature,
so it says nothing about IAM, bucket policy, presigned URL expiry or anything else S3 enforces.
"""
import http.server, os, urllib.parse

objects = {}


def decode_chunks(body):
    """The SDK may send `aws-chunked` bodies: size;signature CRLF data CRLF ... 0 CRLF trailers."""
    out, at = b"", 0
    while True:
        end = body.index(b"\r\n", at)
        size = int(body[at:end].split(b";")[0], 16)
        if size == 0:
            return out
        out += body[end + 2:end + 2 + size]
        at = end + 2 + size + 2


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def key(self):
        """bucket/key, whether the bucket came in the host name or in the path."""
        path = urllib.parse.unquote(urllib.parse.urlsplit(self.path).path).lstrip("/")
        bucket = os.environ.get("BUCKET", "")
        host = self.headers.get("Host", "")
        return "%s/%s" % (bucket, path) if bucket and host.startswith(bucket + ".") else path

    def answer(self, status, body=b"", content_type="application/octet-stream"):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("ETag", '"synthetic"')
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def do_PUT(self):
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            body = b""
            while True:
                size = int(self.rfile.readline().split(b";")[0], 16)
                if size == 0:
                    while self.rfile.readline() not in (b"\r\n", b"\n", b""):
                        pass
                    break
                body += self.rfile.read(size)
                self.rfile.readline()
        else:
            body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        if "aws-chunked" in self.headers.get("Content-Encoding", "") or \
                self.headers.get("x-amz-content-sha256", "").startswith("STREAMING"):
            body = decode_chunks(body)
        objects[self.key()] = (body, self.headers.get("Content-Type", "application/octet-stream"))
        self.answer(200)

    def do_GET(self):
        found = objects.get(self.key())
        if found:
            self.answer(200, found[0], found[1])
        else:
            self.answer(404, b"<Error><Code>NoSuchKey</Code></Error>", "application/xml")

    do_HEAD = do_GET

    def log_message(self, *args):
        pass  # presigned query strings must not be logged, even synthetic ones


def server(port):
    return http.server.ThreadingHTTPServer(("", port), Handler)


if __name__ == "__main__":
    server(int(os.environ.get("PORT", "9000"))).serve_forever()
