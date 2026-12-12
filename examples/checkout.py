"""One local test checkout per run. Use only with a disposable Prism installation."""
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from threading import Lock
from urllib.request import Request, urlopen
from uuid import uuid4

PAGE = """<!doctype html><html lang="ko"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Prism 결제 예제</title>
<style>
body{background:#eff3f9;color:#142947;font:17px/1.6 system-ui;margin:10vh auto;padding:16px}
main{background:white;margin:auto;padding:32px;max-width:360px;border-radius:18px}
main.wide{max-width:600px}main.compact{padding:16px}main.compact p{display:none}
button{background:#254eac;color:white;border:0;font:inherit;border-radius:10px;width:100%;padding:12px}
button:disabled{opacity:.6}small,output{display:block;margin:12px 0}
</style>
<main class="@layout"><small>테스트 주문 · @layout</small><h1>주문 요약</h1>
<p>실제 결제는 발생하지 않습니다.</p>
<button disabled>USD 32.50 모의 결제</button><output aria-live="polite"></output></main>
<script>
const pay = document.querySelector("button"), message = document.querySelector("output");
async function record(path) {
    pay.disabled = true;
    try {
        const response = await fetch(path, {method:"POST"});
        message.textContent = await response.text();
        pay.disabled = !response.ok && path === "shown";
    } catch {
        message.textContent = "연결 실패. 새로고침해 재시도하세요.";
    }
}
pay.onclick = () => record("purchase");
const visibility = new IntersectionObserver(([entry], observer) => {
    if (entry.isIntersecting && !document.hidden) {
        observer.disconnect();
        record("shown");
    }
});
function observeWhenVisible() {
    if (document.hidden) return;
    document.removeEventListener("visibilitychange", observeWhenVisible);
    visibility.observe(document.querySelector("main"));
}
document.addEventListener("visibilitychange", observeWhenVisible);
observeWhenVisible();
</script></html>"""


def checkout_server(api, key):
    def prism(path, payload):
        request = Request(api.rstrip("/") + "/v1/features/" + path, json.dumps(payload).encode(),
                          {"Content-Type": "application/json", "X-Prism-Api-Key": key})
        with urlopen(request, timeout=3) as response:
            return json.load(response)

    order = prism("evaluate", dict(featureKey="checkout.summary", defaults={"layout": "standard"},
                                   userId="demo-" + str(uuid4())))
    layout = order["values"]["layout"]
    if layout not in ("standard", "compact", "wide"):
        raise ValueError("Register standard, compact and wide as the layout options.")
    # One private order. Keep the original decision, timestamps and IDs on the server across retries.
    path = "/" + uuid4().hex + "/"
    events = {}
    accepted = set()
    successes = {"ACCEPTED", "DUPLICATE", "QUEUED"}
    lock = Lock()

    def record(action):
        if not order.get("decision"):
            return "NO_EXPERIMENT"
        if action not in events:
            body = dict(decision=order["decision"], timestamp=datetime.now(timezone.utc).isoformat())
            if action == "purchase":
                body.update(eventId=str(uuid4()), eventName="purchase", revenue=dict(amountMinor=3250, currency="USD"))
            events[action] = body
        result = prism("exposures" if action == "shown" else "conversions", events[action])["status"]
        if result in successes:
            accepted.add(action)
        return result

    class Checkout(BaseHTTPRequestHandler):
        def reply(self, content, *, html=False, status=200):
            self.send_response(status)
            self.send_header("Content-Type", ("text/html" if html else "text/plain") + "; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Referrer-Policy", "no-referrer")
            self.end_headers()
            self.wfile.write(content.encode())

        def do_GET(self):
            if self.path != path:
                return self.send_error(404)
            self.reply(PAGE.replace("@layout", layout), html=True)

        def do_POST(self):
            if self.headers.get("Origin") != origin or self.path not in (path + "shown", path + "purchase"):
                return self.send_error(403)
            action = self.path.removeprefix(path)
            try:
                with lock:
                    if action == "purchase" and "shown" not in accepted:
                        return self.reply("먼저 주문 화면을 표시하세요.", status=409)
                    result = record(action)
            except (OSError, ValueError, KeyError):
                return self.reply("전송 실패. 새로고침해 재시도하세요.", status=502)
            if result == "NO_EXPERIMENT":
                return self.reply("실험에 배정되지 않았습니다. 활성 상태와 참여 조건을 확인하세요.", status=409)
            label = "노출" if action == "shown" else "구매"
            self.reply(label + " · " + result, status=200 if result in successes else 409)

        def log_message(self, *_):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Checkout)
    origin = f"http://127.0.0.1:{server.server_port}"
    return server, origin + path


if __name__ == "__main__":
    server, url = checkout_server(os.environ["PRISM_API_URL"], os.environ["PRISM_CLIENT_API_KEY"])
    with server:
        print(url, flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
