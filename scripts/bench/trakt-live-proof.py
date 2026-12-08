#!/usr/bin/env python3
"""
Sanitized live Trakt OAuth device-code + Watchlist/Lists/Scrobble verification script for Velvet M2.
Zero hardcoded secrets. Reads TRAKT_CLIENT_ID and TRAKT_CLIENT_SECRET from environment variables.

Usage:
  TRAKT_CLIENT_ID="..." TRAKT_CLIENT_SECRET="..." python3 scripts/bench/trakt-live-proof.py
  # Optional: test single-entry scrobble stop on a synthetic fixture IMDb id:
  TRAKT_CLIENT_ID="..." TRAKT_CLIENT_SECRET="..." python3 scripts/bench/trakt-live-proof.py --scrobble-imdb tt1254207
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request

AUTH_BASE = os.environ.get("TRAKT_AUTH_BASE", "https://auth.trakt.tv").rstrip("/")
API_BASE = os.environ.get("TRAKT_API_BASE", "https://api.trakt.tv").rstrip("/")


def http_json(url, method="GET", headers=None, payload=None):
    hdrs = {
        "Content-Type": "application/json",
        "User-Agent": "VelvetTraktProof/0.1",
        "trakt-api-version": "2",
    }
    if headers:
        hdrs.update(headers)
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            body = resp.read().decode("utf-8")
            return resp.status, dict(resp.headers), json.loads(body) if body else None
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        parsed = None
        try:
            parsed = json.loads(raw) if raw else None
        except Exception:
            pass
        return e.code, dict(e.headers), parsed


def main():
    parser = argparse.ArgumentParser(description="Sanitized Velvet Trakt live device-code verification")
    parser.add_argument("--scrobble-imdb", default=None, help="Optional public IMDb id to verify single scrobble stop")
    args = parser.parse_args()

    client_id = os.environ.get("TRAKT_CLIENT_ID", "").strip()
    client_secret = os.environ.get("TRAKT_CLIENT_SECRET", "").strip()
    if not client_id or not client_secret:
        print("ERROR: Set TRAKT_CLIENT_ID and TRAKT_CLIENT_SECRET in environment.", file=sys.stderr)
        sys.exit(2)

    base_headers = {"trakt-api-key": client_id}

    # 1. Request device code from auth.trakt.tv
    st, _, code_data = http_json(
        f"{AUTH_BASE}/oauth/device/code",
        method="POST",
        headers=base_headers,
        payload={"client_id": client_id},
    )
    if st != 200 or not code_data:
        print(f"DEVICE_CODE_FAIL: http={st}", file=sys.stderr)
        sys.exit(1)

    user_code = code_data["user_code"]
    verification_url = code_data["verification_url"]
    device_code = code_data["device_code"]
    interval = int(code_data.get("interval", 5))
    expires_in = int(code_data.get("expires_in", 600))

    print(f"ACTION_REQUIRED: Visit {verification_url} and enter code: {user_code} (expires in {expires_in}s)")
    sys.stdout.flush()

    # 2. Poll auth.trakt.tv/oauth/device/token
    deadline = time.time() + expires_in
    token = None
    while time.time() < deadline:
        time.sleep(interval)
        pst, _, pdata = http_json(
            f"{AUTH_BASE}/oauth/device/token",
            method="POST",
            headers=base_headers,
            payload={
                "code": device_code,
                "client_id": client_id,
                "client_secret": client_secret,
            },
        )
        if pst == 200 and pdata and pdata.get("access_token"):
            token = pdata["access_token"]
            print(f"DEVICE_AUTH_OK: http=200 expires_in={pdata.get('expires_in')}")
            break
        elif pst == 400:
            continue
        elif pst == 429:
            interval += 2
            continue
        else:
            print(f"DEVICE_AUTH_STOPPED: http={pst}", file=sys.stderr)
            sys.exit(1)

    if not token:
        print("DEVICE_AUTH_EXPIRED", file=sys.stderr)
        sys.exit(1)

    auth_headers = {
        "trakt-api-key": client_id,
        "Authorization": f"Bearer {token}",
    }

    # 3. Verify /sync/last_activities, paginated /sync/watchlist, and /users/me/lists (sanitized counts only)
    st_act, _, act = http_json(f"{API_BASE}/sync/last_activities", headers=auth_headers)
    print(f"LAST_ACTIVITIES_OK: http={st_act} has_all={bool(act and act.get('all'))}")

    wl_total = 0
    page = 1
    while True:
        st_wl, hdrs_wl, wl_page = http_json(
            f"{API_BASE}/sync/watchlist?page={page}&limit=100",
            headers=auth_headers,
        )
        if st_wl != 200:
            print(f"WATCHLIST_FAIL: page={page} http={st_wl}", file=sys.stderr)
            sys.exit(1)
        wl_total += len(wl_page or [])
        page_count = int(hdrs_wl.get("X-Pagination-Page-Count", hdrs_wl.get("x-pagination-page-count", "1")))
        if page >= page_count:
            break
        page += 1
    print(f"WATCHLIST_OK: total_items={wl_total} pages={page}")

    st_lists, _, lists = http_json(f"{API_BASE}/users/me/lists?page=1&limit=100", headers=auth_headers)
    print(f"PERSONAL_LISTS_OK: http={st_lists} count={len(lists or [])}")

    # 4. Optional single-entry scrobble check
    if args.scrobble_imdb:
        st_sc, _, sc_res = http_json(
            f"{API_BASE}/scrobble/stop",
            method="POST",
            headers=auth_headers,
            payload={"movie": {"ids": {"imdb": args.scrobble_imdb}}, "progress": 95.0},
        )
        print(f"SCROBBLE_STOP_1: http={st_sc} action={(sc_res or {}).get('action')}")
        st_sc2, _, _ = http_json(
            f"{API_BASE}/scrobble/stop",
            method="POST",
            headers=auth_headers,
            payload={"movie": {"ids": {"imdb": args.scrobble_imdb}}, "progress": 95.0},
        )
        print(f"SCROBBLE_STOP_DUPLICATE_CHECK: http={st_sc2} (409 expected if immediate duplicate)")


if __name__ == "__main__":
    main()
