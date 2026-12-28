#!/usr/bin/env bash
# Signs a correction to how the app reads the banks' offer pages.
#   tool/sign_offers_config.sh payload.json > offers-config.json
# The payload: {"version": 2, "banks": {"chase": {"ids": {"add": "new-name"}}}}
# To take back what phones synced while a bank's page was read wrongly, name the
# time in ms, and leave it in every later version until those phones are gone:
#   "usbank": {"undo": {"from": 1798761600000, "until": 1798848000000}}
# Keys and limits: lib/offers/offer_settings.dart. The version must be higher
# than any that was published: phones never go back.
set -euo pipefail
payload=${1:?which payload file?}
key=${SWIPEWISE_SECRETS_DIR:-$HOME/.secrets/swipewise}/offers-config.key.pem
[ -r "$key" ] || { echo "no signing key at $key" >&2; exit 1; }
python3 -I - "$payload" "$key" <<'PY'
import base64, json, subprocess, sys

payload = open(sys.argv[1], encoding="utf-8").read().strip()
data = json.loads(payload)
if not isinstance(data.get("version"), int) or data["version"] < 2:
    sys.exit("the version must be a whole number above 1")
if set(data.get("banks", {})) - {"chase", "usbank"} or not data.get("banks"):
    sys.exit("banks must name chase or usbank")
signature = subprocess.run(
    ["openssl", "dgst", "-sha256", "-sign", sys.argv[2]],
    input=payload.encode(), capture_output=True, check=True,
).stdout
print(json.dumps({"payload": payload, "signature": base64.b64encode(signature).decode()}))
PY
