import json
from pathlib import Path

state_path = Path("/var/lib/vehicle-gateway/state.json")
state = json.loads(state_path.read_text(encoding="utf-8"))
devices = state.get("devices", {})

# 保留最近一条同时含定位或硬件状态的记录，作为单车初始历史。
candidates = [
    (device_id, item)
    for device_id, item in devices.items()
    if item.get("location") or item.get("hardware_status")
]
if candidates:
    _, kept = max(candidates, key=lambda pair: pair[1].get("last_seen") or "")
else:
    kept = max(devices.values(), key=lambda item: item.get("last_seen") or "", default={})

kept = dict(kept)
kept["connected"] = False
state["devices"] = {"niu-g0": kept}
state_path.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
print("kept_location", bool(kept.get("location")))
print("kept_last_seen", kept.get("last_seen"))
