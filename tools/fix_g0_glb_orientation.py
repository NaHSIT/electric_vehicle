import json
import struct

path = "app/app/src/main/assets/aima_g0.glb"
data = bytearray(open(path, "rb").read())
length = struct.unpack_from("<I", data, 8)[0]
offset = 12
while offset < length:
    chunk_len, chunk_type = struct.unpack_from("<II", data, offset)
    if chunk_type == 0x4E4F534A:
        start = offset + 8
        document = json.loads(bytes(data[start:start + chunk_len]).rstrip(b" \\0").decode("utf-8"))
        for node in document.get("nodes", []):
            if node.get("name", "").startswith(("front_wheel", "rear_wheel", "front_hub", "rear_hub")):
                # glTF 默认圆柱轴为 Y；轮轴沿 X，轮面垂直车身方向。
                node["rotation"] = [0.0, 0.0, 0.70710678, 0.70710678]
            if node.get("name", "") == "dashboard":
                # 驾驶员视角下仪表盘应是车体的一部分，适当放大实体屏幕而非用 UI 叠层替代。
                node["scale"] = [1.55, 1.55, 1.55]
        encoded = json.dumps(document, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
        encoded += b" " * (chunk_len - len(encoded))
        data[start:start + chunk_len] = encoded
        break
    offset += 8 + chunk_len
open(path, "wb").write(data)
