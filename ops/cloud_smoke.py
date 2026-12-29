"""Test a freshly started, isolated synthetic demo (no private credentials needed)."""
import argparse
import concurrent.futures
import json
import time
import urllib.error
import urllib.request

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--url", default="http://localhost:18080")
parser.add_argument("--direct", action="store_true", help="Native Java test: skip proxy-only checks")
parser.add_argument("--fixture", action="store_true", help="CI inserted a fake private tenant and key")
parser.add_argument("--quota", action="store_true", help="After ageing seed events, expect exhausted daily quota")
args = parser.parse_args()
URL = args.url.rstrip("/")
MARKER = "public-demo"

def request(path, method="GET", body=None, marker=MARKER, expected=200, headers=None):
    h = {"X-API-Key": marker} if marker is not None else {}
    h.update(headers or {})
    if body is not None:
        h["Content-Type"] = "application/json"
    req = urllib.request.Request(URL + path, data=body, method=method, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            status, data, response_headers = r.status, r.read(), r.headers
    except urllib.error.HTTPError as e:
        status, data, response_headers = e.code, e.read(), e.headers
    assert status == expected, f"{method} {path}: expected {expected}, got {status}: {data[:300]!r}"
    if "application/json" in response_headers.get("Content-Type", ""):
        return json.loads(data) if data else None, response_headers
    return data, response_headers

def get(path): return request(path)[0]
def reject(path, status, method="POST", body=b"", marker=MARKER):
    request(path, method, body, marker, status)
def preset(name):
    return request("/api/demo/actions/" + name, "POST", b"")[0]

for _ in range(40):
    try:
        config = request("/api/demo/status", marker=None)[0]
        if config == {"enabled": True, "publicOnly": True}:
            break
    except (OSError, AssertionError):
        pass
    time.sleep(2)
else:
    raise AssertionError("Public demo is not ready")

if args.quota:
    reject("/api/demo/actions/retry",429)
    assert get("/api/jobs")
    print("PASS: persisted quota blocks fresh runs; results remain readable")
    raise SystemExit(0)

page, h = request("/", marker=None)
assert b"Public sandbox" in page
if not args.direct:
    assert "frame-ancestors 'none'" in h.get("Content-Security-Policy","")
    assert h.get("X-Content-Type-Options") == "nosniff"
    reject("/actuator/health", 404, method="GET", body=None, marker=None)
    reject("/actuator/prometheus", 404, method="GET", body=None, marker=None)
print("PASS: public dashboard and mode" + ("" if args.direct else "; security headers and private actuator"))

reject("/api/jobs",401,method="GET",body=None,marker=None)
reject("/api/jobs",401,method="GET",body=None,marker="invalid-private-key")
reject("/api/jobs",401,body=b'{"type":"echo","payload":{}}')
reject("/api/workflows",401,body=b'{"name":"forbidden","steps":[]}')
reject("/api/demo/actions/not-a-preset",404)
reject("/api/demo/actions/transform",400,body=b'{"text":"arbitrary"}')
reject("/api/demo/actions/transform",413,body=b"x"*(256*1024+1))
print("PASS: authentication, custom writes, unknown presets and oversized bodies rejected")
if args.fixture:
    private_job = "c1c10000-0000-4000-8000-000000000003"
    assert all(j["id"] != private_job for j in get("/api/jobs"))
    reject("/api/jobs/" + private_job,404,method="GET",body=None)
    reject("/api/jobs",401,method="GET",body=None,marker="ci-fixture-not-a-real-key-1234567890")
    print("PASS: real private tenant data and private API credentials are isolated")

# Concurrent requests for a single preset should resolve to the same actual run.
with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
    results = list(pool.map(lambda _: preset("retry"), range(4)))
assert len({x["id"] for x in results}) == 1
assert all(x["reused"] for x in results)
actions = {name:preset(name) for name in ["transform","retry","dead-letter","workflow"]}
assert all(v["reused"] for v in actions.values())
print("PASS: concurrent public actions reuse persisted recent runs")

# Bound polling frequency to avoid the deliberately strict request limiter.
time.sleep(10)
for _ in range(45):
    transform = get("/api/jobs/" + actions["transform"]["id"])
    retry = get("/api/jobs/" + actions["retry"]["id"])
    dead = get("/api/jobs/" + actions["dead-letter"]["id"])
    steps = get("/api/runs/" + actions["workflow"]["id"] + "/steps")
    if (transform["status"] == "completed" and retry["status"] == "completed"
        and dead["status"] == "dead_lettered" and len(steps) == 4
        and all(s["status"] == "completed" for s in steps)):
        break
    time.sleep(3)
else:
    raise AssertionError(f"Demo execution did not complete: {transform['status']}, {retry['status']}, {dead['status']}, {steps}")
assert transform["result"]["text"] == "HELLO FLOWFORGE"
assert retry["attempt_count"] == 2 and dead["attempt_count"] == 2
history = get("/api/jobs/" + retry["id"] + "/attempts")
assert [x["status"] for x in history] == ["failed","succeeded"]
analysis = get("/api/jobs/" + dead["id"] + "/analysis")
assert analysis["method"]=="rules" and analysis["category"]=="handler"
assert get("/api/outbox")
print("PASS: real worker result, automatic retry, DLQ terminal state, four-step DAG, outbox and advisor")

reject("/api/jobs/"+transform["id"]+"/cancel",401)
reject("/api/jobs/"+dead["id"]+"/recover",401,body=b'{"requestId":"00000000-0000-0000-0000-000000000001"}')
workflows = get("/api/workflows")
assert len(workflows)==1
reject("/api/workflows/"+workflows[0]["id"]+"/runs",401)
reject("/api/jobs/00000000-0000-0000-0000-000000000001",404,method="GET",body=None)
print("PASS: no public cancellation, recovery, arbitrary workflow starts or unknown-job reads")

# Burst against the same TCP client; upstream supplied X-Forwarded-For is ignored.
limited = False
for i in range(85):
    try:
        if args.direct:
            get("/api/stats")
        else:
            # The proxy must overwrite a forged custom IP header and ignore XFF.
            request("/api/stats",headers={"X-FlowForge-Client-IP": f"198.51.100.{i+1}", "X-Forwarded-For": f"198.51.100.{i+1}"})
    except AssertionError as e:
        if "got 429" in str(e):
            limited = True
            break
        raise
assert limited, "Rate limiting did not activate"
print("PASS: burst rate limit")
time.sleep(11)
assert get("/api/jobs")
print("PASS: rate limit expires; demo is still readable")
