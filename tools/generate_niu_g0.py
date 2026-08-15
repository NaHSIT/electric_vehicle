"""在 Blender 中生成个人使用的 G0 风格低多边形电动车模型并导出 GLB。

用法：blender -b --python tools/generate_niu_g0.py
输出：app/app/src/main/assets/aima_g0.glb
模型为基于公开外观资料的原创风格化模型，不复制商业网格。
"""
import bpy
import math
from mathutils import Vector

OUT = "app/app/src/main/assets/aima_g0.glb"

def mat(name, color, metallic=0.0, rough=0.45, emission=None):
    m = bpy.data.materials.new(name)
    m.diffuse_color = (*color, 1.0)
    m.use_nodes = True
    bs = m.node_tree.nodes.get("Principled BSDF")
    bs.inputs["Base Color"].default_value = (*color, 1.0)
    bs.inputs["Metallic"].default_value = metallic
    bs.inputs["Roughness"].default_value = rough
    if emission:
        bs.inputs["Emission Color"].default_value = (*emission, 1.0)
        bs.inputs["Emission Strength"].default_value = 3.0
    return m

BODY = mat("G0 pearl grey", (0.55, 0.62, 0.68), metallic=0.15, rough=0.28)
BLACK = mat("rubber", (0.015, 0.025, 0.04), rough=0.7)
METAL = mat("brushed metal", (0.22, 0.28, 0.34), metallic=0.8, rough=0.25)
LED = mat("headlight LED", (0.45, 0.8, 1.0), emission=(0.2, 0.65, 1.0), rough=0.18)
SCREEN = mat("dashboard screen", (0.02, 0.09, 0.19), emission=(0.02, 0.16, 0.55), rough=0.2)

def cube(name, loc, scale, material, bevel=0.0):
    bpy.ops.mesh.primitive_cube_add(location=loc)
    o = bpy.context.object; o.name = name; o.scale = scale
    bpy.ops.object.transform_apply(location=False, rotation=False, scale=True)
    if bevel:
        mod = o.modifiers.new("soft rounded edges", "BEVEL"); mod.width = bevel; mod.segments = 3
    o.data.materials.append(material); return o

def cyl(name, loc, radius, depth, material, rot=(math.pi/2, 0, 0), vertices=32):
    bpy.ops.mesh.primitive_cylinder_add(vertices=vertices, radius=radius, depth=depth, location=loc, rotation=rot)
    o = bpy.context.object; o.name = name; o.data.materials.append(material); return o

def sphere(name, loc, scale, material):
    bpy.ops.mesh.primitive_uv_sphere_add(segments=24, ring_count=12, location=loc)
    o = bpy.context.object; o.name = name; o.scale = scale
    bpy.ops.object.transform_apply(location=False, rotation=False, scale=True); o.data.materials.append(material); return o

def empty(name):
    o = bpy.data.objects.new(name, None); bpy.context.collection.objects.link(o); return o

def build():
    bpy.ops.object.select_all(action="SELECT"); bpy.ops.object.delete(use_global=False)
    root = empty("AIMA_G0_ROOT")
    # 车轮沿 Y 轴，车头朝 -Y；尺寸按移动端展示比例缩放。
    for name, y in (("front", -1.08), ("rear", 1.02)):
        # 轮轴必须沿 X 轴，车轮平面朝向车辆两侧。
        w = cyl(f"{name}_wheel", (0, y, 0.43), 0.42, 0.16, BLACK, rot=(0, math.pi / 2, 0))
        w.parent = root
        hub = cyl(f"{name}_hub", (0, y-0.09, 0.43), 0.13, 0.19, METAL, rot=(0, math.pi / 2, 0)); hub.parent = root
    body = cube("rounded_body", (0, 0.16, 0.91), (0.48, 0.82, 0.38), BODY, 0.20); body.parent = root
    foot = cube("footboard", (0, 0.35, 0.62), (0.43, 0.62, 0.10), BLACK, 0.08); foot.parent = root
    seat = cube("seat", (0, 0.76, 1.38), (0.38, 0.52, 0.11), BLACK, 0.12); seat.parent = root
    front = cube("front_fairing", (0, -0.72, 1.17), (0.43, 0.26, 0.52), BODY, 0.16); front.parent = root
    lamp = cube("rectangular_led", (0, -0.99, 1.32), (0.25, 0.035, 0.12), LED, 0.05); lamp.parent = root
    for x in (-0.22, 0.22):
        fork = cyl("front_fork", (x, -0.93, 0.70), 0.045, 0.88, METAL, rot=(0.12, 0, 0), vertices=16); fork.parent = root
    handle = cube("handlebar", (0, -0.66, 1.75), (0.63, 0.055, 0.055), METAL, 0.04); handle.parent = root
    dash = cube("dashboard", (0, -0.70, 1.80), (0.18, 0.08, 0.10), SCREEN, 0.04); dash.parent = root
    for x in (-0.73, 0.73):
        mirror = sphere("round_mirror", (x, -0.62, 1.92), (0.13, 0.06, 0.13), BLACK); mirror.parent = root
    # 简洁尾灯与 NIU 风格装饰线
    tail = cube("rear_light", (0, 1.00, 1.15), (0.25, 0.04, 0.08), LED, 0.03); tail.parent = root
    stripe = cube("side_accent", (0.49, 0.05, 1.08), (0.015, 0.45, 0.035), LED, 0.02); stripe.parent = root
    bpy.ops.wm.save_as_mainfile(filepath="aima_g0_working.blend")
    bpy.ops.export_scene.gltf(filepath=OUT, export_format="GLB", export_apply=True)

if __name__ == "__main__":
    build()
