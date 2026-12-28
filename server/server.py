"""Token server. Env: GEMINI_API_KEY, APP_SECRET, PORT. Put it behind HTTPS."""
import datetime, hmac, json, os, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

class H(BaseHTTPRequestHandler):
    def do_GET(self):
        given = self.headers.get("X-App-Secret", "").encode()
        if not hmac.compare_digest(given, os.environ["APP_SECRET"].encode()):
            return self.send_error(401)
        exp = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(minutes=60)
        req = urllib.request.Request(
            "https://generativelanguage.googleapis.com/v1beta/auth_tokens",
            json.dumps({"uses": 1, "expireTime": exp.strftime("%Y-%m-%dT%H:%M:%SZ")}).encode(),
            {"x-goog-api-key": os.environ["GEMINI_API_KEY"], "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=15) as r:
                body = json.dumps({"token": json.load(r)["name"]}).encode()
        except Exception as e:
            print(e)
            return self.send_error(502)
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(body)

ThreadingHTTPServer(("", int(os.environ.get("PORT", 8080))), H).serve_forever()
