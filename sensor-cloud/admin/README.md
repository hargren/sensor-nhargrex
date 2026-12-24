# Sensors admin page

One web page for every site: the hub's health (last heard from, Wi-Fi and IP address, uptime, services,
last outage), its boards and sensors, and who the site is shared with. From it you can share a site with
someone by Google email, turn their alerts or admin on and off, stop sharing, and rename the site.

It makes the same changes as the app's Share screen (`sensorsAccess/<owner uid>`), but it uses Firestore
with full access, so it can change any owner's sharing. The app can't do that, because only a site's owner
may change it there, and az-hub's site belongs to a different account from yours.

"Last heard" is the later of the hub document's `last_seen` and the end of the latest hourly summary.
The hub document is only rewritten when something changes. The hourly summaries arrive every hour while
the hub is up and online, so a site shows **Not heard from** after 75 minutes without either.

## Run it on the PC

```
cd sensor-cloud\admin
py -3 -m venv .venv
.venv\Scripts\pip install -r requirements.txt
.venv\Scripts\python server.py
```

It opens http://127.0.0.1:8770/ and uses your gcloud sign-in (`gcloud auth login`). It answers only
requests addressed to 127.0.0.1 or localhost.

## On Cloud Run: https://sensors.x-nhargre-1.uk

This works the same way as the portfolio tracker's web app. It runs as the Cloud Run service `sensors-admin`
(project `sensors-nhargrex`, us-west1), behind Identity-Aware Proxy (IAP). Google sign-in is required, and
only accounts with the `IAP-secured Web App User` role get through. The server also checks IAP's signed
header and its own `ALLOWED_EMAILS` list. It won't start without both, and refuses anything that didn't
come through IAP. Every change is logged with who made it: Cloud Console → Cloud Run → sensors-admin → Logs.

- To redeploy after a code change, run `.\deploy.ps1` in PowerShell. Only `Dockerfile`, `requirements.txt`,
  `server.py` and `index.html` are uploaded.
- The pieces:
  - `sensors-admin`: the service account it runs as. It has `roles/datastore.user` and
    `roles/firebaseauth.viewer` (owners' names and emails), and no keys.
  - `sensors-admin-builder`: builds the image.
  - Sign-in goes through an OAuth client in Google Auth Platform, in Testing mode.
- To let another Google account in, add it as a test user in Google Auth Platform → Audience, grant it
  `roles/iap.httpsResourceAccessor` on the service, and add it to `ALLOWED_EMAILS`.
- The custom domain is a Cloud Run domain mapping with a Google-managed certificate. At Cloudflare it's
  `CNAME sensors → ghs.googlehosted.com`, set to **DNS only** (grey cloud), as for `portfolio`.
- Cost: it scales to zero when unused, and should stay within the free tiers.
