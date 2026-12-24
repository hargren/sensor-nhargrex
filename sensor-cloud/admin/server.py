#!/usr/bin/env python3
"""Sensors admin: one web page showing every site's hub and sensors, and who each site is shared with.

  python server.py              Local: http://127.0.0.1:8770/, using your own gcloud sign-in
                                (gcloud auth login; the account needs Firestore access to the project).
  python server.py --cloud      Cloud Run (the default when K_SERVICE is set): listens on 0.0.0.0:$PORT
                                behind Identity-Aware Proxy, using the service's own account. Every request
                                must carry a valid IAP header for IAP_AUDIENCE, from an address in ALLOWED_EMAILS.

It reads and writes Firestore with full access (no security rules apply), which is why it is the one place
that can change any owner's sharing: in the app only a site's owner can, and az-hub belongs to another account.
What it changes is what the app's Share screen changes: sensorsAccess/<owner uid> (viewers, notify, admins, name).
"""
import argparse, json, os, re, subprocess, sys, time, urllib.request, webbrowser
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PROJECT = os.environ.get("GOOGLE_CLOUD_PROJECT", "sensors-nhargrex")
HUB_ID = "pi"            # sensors/<uid>/hubs/pi, as the bridge and the app name it
PAGE = Path(__file__).with_name("index.html")
MAX_BODY = 4096
EMAIL_RE = re.compile(r"^[^@\s,]+@[^@\s,]+\.[^@\s,]+$")

CLOUD = False
ALLOWED_HOSTS = set()    # local mode: "127.0.0.1:PORT", "localhost:PORT"
IAP_AUDIENCE = os.environ.get("IAP_AUDIENCE", "")   # /projects/NUMBER/locations/REGION/services/NAME
ALLOWED_EMAILS = {e.strip().lower() for e in os.environ.get("ALLOWED_EMAILS", "").split(",") if e.strip()}
IAP_KEYS_URL = "https://www.gstatic.com/iap/verify/public_key"
IAP_ISSUER = "https://cloud.google.com/iap"
_iap_keys = {"keys": None, "at": 0.0}


# ----- Sign-in (Cloud Run): IAP signs every request it lets through

def _iap_public_keys():
    if _iap_keys["keys"] is None or time.time() - _iap_keys["at"] > 3600:
        with urllib.request.urlopen(IAP_KEYS_URL, timeout=10) as r:
            _iap_keys["keys"] = json.loads(r.read())
        _iap_keys["at"] = time.time()
    return _iap_keys["keys"]


def iap_user(headers):
    """The signed-in email if the request carries a valid IAP assertion for this service, else None."""
    token = headers.get("X-Goog-IAP-JWT-Assertion")
    if not token or not IAP_AUDIENCE:
        return None
    from google.auth import jwt
    try:
        claims = jwt.decode(token, certs=_iap_public_keys(), audience=IAP_AUDIENCE, clock_skew_in_seconds=30)
    except Exception as e:
        print(f"IAP assertion rejected: {type(e).__name__}: {e}", file=sys.stderr)
        return None
    email = str(claims.get("email", "")).lower()
    if claims.get("iss") != IAP_ISSUER or not email:
        return None
    if email not in ALLOWED_EMAILS:
        print(f"IAP user {email} not in ALLOWED_EMAILS", file=sys.stderr)
        return None
    return email


# ----- Google credentials: the service account on Cloud Run, the gcloud sign-in locally

class GcloudToken:
    """Local mode: an access token from `gcloud auth print-access-token`, renewed before it expires."""

    def __init__(self):
        self.token, self.at = None, 0.0

    def get(self):
        if self.token is None or time.time() - self.at > 45 * 60:
            gcloud = "gcloud.cmd" if os.name == "nt" else "gcloud"
            out = subprocess.run([gcloud, "auth", "print-access-token"], capture_output=True, text=True, timeout=60)
            if out.returncode != 0:
                raise RuntimeError("gcloud auth print-access-token failed: " + out.stderr.strip()[-300:])
            self.token, self.at = out.stdout.strip(), time.time()
        return self.token


class Google:
    def __init__(self, cloud):
        self.cloud = cloud
        self._local = None if cloud else GcloudToken()
        self._db, self._db_token = None, None
        self._sa = None

    def credentials(self):
        if self.cloud:
            if self._sa is None:
                import google.auth
                self._sa, _ = google.auth.default(scopes=["https://www.googleapis.com/auth/cloud-platform"])
            return self._sa
        from google.oauth2.credentials import Credentials
        return Credentials(self._local.get(), quota_project_id=PROJECT)

    def db(self):
        from google.cloud import firestore
        if self.cloud:
            if self._db is None:
                self._db = firestore.Client(project=PROJECT)
            return self._db
        token = self._local.get()
        if self._db is None or token != self._db_token:
            self._db, self._db_token = firestore.Client(project=PROJECT, credentials=self.credentials()), token
        return self._db

    def accounts(self, uids):
        """Firebase Auth accounts by uid: {uid: {"email", "name"}}. Empty if the lookup isn't allowed."""
        if not uids:
            return {}
        from google.auth.transport.requests import AuthorizedSession
        try:
            r = AuthorizedSession(self.credentials()).post(
                f"https://identitytoolkit.googleapis.com/v1/projects/{PROJECT}/accounts:lookup",
                json={"localId": sorted(uids)}, timeout=15)
            r.raise_for_status()
            users = r.json().get("users", [])
        except Exception as e:
            print(f"account lookup failed: {type(e).__name__}: {e}", file=sys.stderr)
            return {}
        return {u["localId"]: {"email": u.get("email", ""), "name": u.get("displayName", "")} for u in users}


G: Google = None


# ----- Reading: every site, as the page shows it

def iso(v):
    """Firestore timestamps (datetime) as ISO strings; anything else unchanged, recursively."""
    if isinstance(v, datetime):
        return v.astimezone(timezone.utc).isoformat()
    if isinstance(v, dict):
        return {k: iso(x) for k, x in v.items()}
    if isinstance(v, list):
        return [iso(x) for x in v]
    return v


def strings(d, field):
    v = (d or {}).get(field)
    return [s for s in v if isinstance(s, str)] if isinstance(v, list) else []


def people(access):
    """sensorsAccess document -> [{email, notify, admin}], in the order they were added."""
    notify, admins = set(strings(access, "notify")), set(strings(access, "admins"))
    return [{"email": e, "notify": e in notify, "admin": e in admins} for e in strings(access, "viewers")]


DEVICE_FIELDS = ("name", "icon", "location", "type", "board", "online", "status", "status_detail",
                 "status_since", "readings", "reading_time", "rssi", "alert", "last_clip")


def owners(db):
    """Every uid with sensors or a sharing document."""
    ids = {d.id for d in db.collection("sensors").list_documents()}
    ids |= {d.id for d in db.collection("sensorsAccess").list_documents()}
    return ids


def last_hourly(db, uid, device_ids):
    """About when the hub last wrote an hourly summary: it does every hour while it's up and online,
    even when nothing changed (the hub document itself is only rewritten on a change). A summary's
    start is the hour it covers, and it's written when that hour ends."""
    latest = None
    for dev in device_ids[:3]:
        for d in db.collection(f"sensors/{uid}/devices/{dev}/hourly").order_by("start", direction="DESCENDING").limit(1).stream():
            start = d.to_dict().get("start")
            if isinstance(start, datetime) and (latest is None or start > latest):
                latest = start
    return latest + timedelta(hours=1) if latest else None


def sites():
    db = G.db()
    uids = owners(db)
    accounts = G.accounts(uids)
    out = []
    for uid in uids:
        access_doc = db.document(f"sensorsAccess/{uid}").get()
        access = access_doc.to_dict() if access_doc.exists else None
        hub_doc = db.document(f"sensors/{uid}/hubs/{HUB_ID}").get()
        hub = hub_doc.to_dict() if hub_doc.exists else None
        devices = []
        for d in db.collection(f"sensors/{uid}/devices").stream():
            x = d.to_dict()
            devices.append({"id": d.id, **{k: x.get(k) for k in DEVICE_FIELDS}})
        devices.sort(key=lambda d: (str(d.get("location") or ""), str(d.get("name") or d["id"])))
        acct = accounts.get(uid, {})
        out.append(iso({
            "owner": uid,
            "owner_email": acct.get("email", ""),
            "owner_name": acct.get("name", ""),
            "name": (access or {}).get("name") or "",
            "shared": access is not None,
            "people": people(access),
            "hub": hub,
            "last_hourly": last_hourly(db, uid, [d["id"] for d in devices]) if devices else None,
            "devices": devices,
        }))
    # sites with a hub first, then by name
    out.sort(key=lambda s: (s["hub"] is None, (s["name"] or s["owner_email"]).lower()))
    return out


# ----- Changes: the same writes the app's Share screen makes

def clean_email(v):
    email = str(v or "").strip().lower()
    if len(email) > 254 or not EMAIL_RE.match(email):
        raise ValueError(f"not an email address: {v!r}")
    return email


def known_owner(db, v):
    uid = str(v or "")
    if not uid or uid not in owners(db):
        raise ValueError("unknown site")
    return uid


def default_name(uid):
    """ "Nicholas's sensors", as the app names a newly shared site, else "Shared sensors". """
    first = G.accounts({uid}).get(uid, {}).get("name", "").strip().split(" ")[0]
    return f"{first}'s sensors" if first else "Shared sensors"


def change(action, body, who):
    from google.cloud import firestore
    db = G.db()
    uid = known_owner(db, body.get("owner"))
    ref = db.document(f"sensorsAccess/{uid}")
    if action == "share":
        email = clean_email(body.get("email"))
        data = {"viewers": firestore.ArrayUnion([email]), "notify": firestore.ArrayUnion([email])}
        if not ref.get().exists:
            data["name"] = default_name(uid)
        ref.set(data, merge=True)
        what = f"shared with {email}"
    elif action == "unshare":
        email = clean_email(body.get("email"))
        ref.update({k: firestore.ArrayRemove([email]) for k in ("viewers", "notify", "admins")})
        what = f"stopped sharing with {email}"
    elif action == "set":
        email = clean_email(body.get("email"))
        field = {"notify": "notify", "admin": "admins"}.get(body.get("field"))
        on = body.get("on")
        if field is None or not isinstance(on, bool):
            raise ValueError("field must be notify or admin, and on true or false")
        if email not in strings(ref.get().to_dict(), "viewers"):
            raise ValueError(f"{email} isn't a viewer of this site")
        ref.update({field: firestore.ArrayUnion([email]) if on else firestore.ArrayRemove([email])})
        what = f"{field} {'on' if on else 'off'} for {email}"
    elif action == "rename":
        name = str(body.get("name") or "").strip()
        if not 1 <= len(name) <= 60:
            raise ValueError("the name must be 1 to 60 characters")
        ref.set({"name": name}, merge=True)
        what = f"renamed to {name!r}"
    else:
        raise LookupError(action)
    print(f"{who}: site {uid}: {what}", flush=True)   # Cloud Run keeps these in its logs
    return {"ok": True}


# ----- HTTP

class Handler(BaseHTTPRequestHandler):
    server_version = "SensorsAdmin"

    def log_message(self, fmt, *args):
        pass

    def _send(self, code, body, ctype="application/json; charset=utf-8"):
        data = body.encode("utf-8") if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Content-Security-Policy",
                         "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
                         "connect-src 'self'; frame-ancestors 'none'")
        self.end_headers()
        self.wfile.write(data)

    def _json(self, code, obj):
        self._send(code, json.dumps(obj))

    def _user(self):
        """Who is asking, or None (after answering 403)."""
        if CLOUD:
            email = iap_user(self.headers)
        else:  # blocks DNS rebinding: only requests addressed to this machine by name/IP
            email = "local" if self.headers.get("Host", "") in ALLOWED_HOSTS else None
        if email is None:
            self._send(403, "Forbidden", "text/plain")
        return email

    def do_GET(self):
        who = self._user()
        if who is None:
            return
        path = self.path.split("?", 1)[0]
        try:
            if path == "/":
                self._send(200, PAGE.read_bytes(), "text/html; charset=utf-8")
            elif path == "/api/sites":
                self._json(200, {"me": who, "now": datetime.now(timezone.utc).isoformat(), "sites": sites()})
            else:
                self._send(404, "Not found", "text/plain")
        except Exception as e:
            print(f"GET {path} failed: {type(e).__name__}: {e}", file=sys.stderr)
            self._json(500, {"error": f"{type(e).__name__}: {e}"})

    def do_POST(self):
        who = self._user()
        if who is None:
            return
        # same-origin JSON only: stops other web pages from posting here
        origin = self.headers.get("Origin")
        host = self.headers.get("Host", "")
        if origin is not None and origin != (f"https://{host}" if CLOUD else f"http://{host}"):
            return self._json(403, {"error": "cross-origin request refused"})
        if not self.headers.get("Content-Type", "").startswith("application/json"):
            return self._json(415, {"error": "expected application/json"})
        length = int(self.headers.get("Content-Length") or 0)
        if length > MAX_BODY:
            return self._json(413, {"error": "request too large"})
        try:
            body = json.loads(self.rfile.read(length) or b"{}")
            if not isinstance(body, dict):
                raise ValueError
        except ValueError:
            return self._json(400, {"error": "invalid JSON"})
        path = self.path.split("?", 1)[0]
        if not path.startswith("/api/"):
            return self._json(404, {"error": "not found"})
        try:
            self._json(200, change(path[len("/api/"):], body, who))
        except LookupError:
            self._json(404, {"error": "not found"})
        except ValueError as e:
            self._json(400, {"error": str(e)})
        except Exception as e:
            print(f"POST {path} failed: {type(e).__name__}: {e}", file=sys.stderr)
            self._json(500, {"error": f"{type(e).__name__}: {e}"})


def main():
    global CLOUD, G
    ap = argparse.ArgumentParser(description="Sensors admin web page")
    ap.add_argument("--port", type=int, default=8770)
    ap.add_argument("--no-browser", action="store_true")
    ap.add_argument("--cloud", action="store_true", default=bool(os.environ.get("K_SERVICE")),
                    help="Cloud Run mode (see the top of this file)")
    a = ap.parse_args()
    CLOUD = a.cloud
    G = Google(CLOUD)
    if CLOUD:
        if not IAP_AUDIENCE or not ALLOWED_EMAILS:
            sys.exit("IAP_AUDIENCE and ALLOWED_EMAILS must be set; refusing to start without the sign-in check")
        port = int(os.environ.get("PORT", "8080"))
        print(f"Listening on 0.0.0.0:{port} for {', '.join(sorted(ALLOWED_EMAILS))}", flush=True)
        ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
        return
    ALLOWED_HOSTS.update({f"127.0.0.1:{a.port}", f"localhost:{a.port}"})
    url = f"http://127.0.0.1:{a.port}/"
    srv = ThreadingHTTPServer(("127.0.0.1", a.port), Handler)
    print(f"Sensors admin: {url}   (Ctrl+C to stop)", flush=True)
    if not a.no_browser:
        webbrowser.open(url)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
