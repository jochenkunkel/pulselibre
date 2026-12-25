#!/usr/bin/env python3
"""Build-time conversion of the original challenge medal SVGs to audited Android canvas artwork.

The original SVG files under app/src/main/assets/challenges are preserved unchanged. This script parses the small,
fixed SVG subset used by PR #1380 (paths, circles, ellipses with rotate transforms, linear/radial gradients,
stroke dash arrays) and emits plain Kotlin data consumed by the Android Canvas renderer. No runtime SVG parser,
font, script or network access is involved.

Usage:
  tools/svg_challenge_medals_to_android.py          # write generated Kotlin file
  tools/svg_challenge_medals_to_android.py --check  # fail if generated file is out of date
"""
from __future__ import annotations

import json
import math
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "app/src/main/assets/challenges"
OUTPUT = ROOT / "app/src/main/java/de/pulselibre/gamification/MedalArtworkData.kt"

TOKEN_RE = re.compile(r"[MmLlHhVvCcQqZz]|[-+]?(?:\d*\.\d+|\d+\.?)(?:[eE][-+]?\d+)?")
TRANSFORM_ROTATE_RE = re.compile(r"rotate\(\s*([-+]?[0-9.]+)(?:[\s,]+([-+]?[0-9.]+)[\s,]+([-+]?[0-9.]+))?\s*\)")


def tag_name(element: ET.Element) -> str:
    return element.tag.split("}")[-1]


def parse_color(value: str) -> str:
    value = value.strip()
    if not re.fullmatch(r"#[0-9A-Fa-f]{6}", value):
        raise ValueError(f"unsupported colour {value!r}")
    return value.upper()


def parse_float(value: str | None, default: float) -> float:
    if value is None or value.strip() == "":
        return default
    text = value.strip()
    if text.endswith("%"):
        return float(text[:-1]) / 100.0
    return float(text)


def parse_gradients(root: ET.Element) -> dict[str, dict]:
    gradients: dict[str, dict] = {}
    for element in root.iter():
        name = tag_name(element)
        if name not in ("linearGradient", "radialGradient"):
            continue
        gradient_id = element.get("id")
        stops = []
        for child in element:
            if tag_name(child) == "stop":
                offset = parse_float(child.get("offset"), 0.0)
                color = parse_color(child.get("stop-color", "#000000"))
                stops.append((offset, color))
        info = {
            "type": "linear" if name == "linearGradient" else "radial",
            "x1": parse_float(element.get("x1"), 0.0),
            "y1": parse_float(element.get("y1"), 0.0),
            "x2": parse_float(element.get("x2"), 1.0),
            "y2": parse_float(element.get("y2"), 0.0),
            "cx": parse_float(element.get("cx"), 0.5),
            "cy": parse_float(element.get("cy"), 0.5),
            "r": parse_float(element.get("r"), 0.5),
            "stops": stops,
        }
        gradients[gradient_id] = info
    return gradients


def path_points(path_data: str) -> list[tuple[float, float, str]]:
    """Returns sampled points and command classes for bounding box calculation."""
    tokens = TOKEN_RE.findall(path_data)
    points: list[tuple[float, float, str]] = []
    i = 0
    cmd = None
    x = y = 0.0
    start_x = start_y = 0.0
    last_ctrl = None

    def number() -> float:
        nonlocal i
        value = float(tokens[i])
        i += 1
        return value

    def add_curve(points_list: list[tuple[float, float]], step: int = 8) -> None:
        for (px, py) in points_list:
            points.append((px, py, "sample"))

    while i < len(tokens):
        token = tokens[i]
        if token.isalpha():
            cmd = token
            i += 1
            if cmd in "Zz":
                x, y = start_x, start_y
                last_ctrl = None
                continue
        if cmd is None:
            raise ValueError(f"path must start with command: {path_data}")
        if cmd in "Mm":
            nx, ny = number(), number()
            if cmd == "m":
                nx, ny = x + nx, y + ny
            x, y = nx, ny
            start_x, start_y = x, y
            points.append((x, y, "end"))
            last_ctrl = None
            cmd = "l" if cmd == "m" else "L"
        elif cmd in "Ll":
            nx, ny = number(), number()
            if cmd == "l":
                nx, ny = x + nx, y + ny
            x, y = nx, ny
            points.append((x, y, "end"))
            last_ctrl = None
        elif cmd in "Hh":
            nx = number()
            x = x + nx if cmd == "h" else nx
            points.append((x, y, "end"))
            last_ctrl = None
        elif cmd in "Vv":
            ny = number()
            y = y + ny if cmd == "v" else ny
            points.append((x, y, "end"))
            last_ctrl = None
        elif cmd in "Qq":
            cx, cy, nx, ny = number(), number(), number(), number()
            if cmd == "q":
                cx, cy, nx, ny = x + cx, y + cy, x + nx, y + ny
            samples = []
            for k in range(1, 9):
                t = k / 8.0
                px = (1 - t) ** 2 * x + 2 * (1 - t) * t * cx + t ** 2 * nx
                py = (1 - t) ** 2 * y + 2 * (1 - t) * t * cy + t ** 2 * ny
                samples.append((px, py))
            add_curve(samples)
            last_ctrl = (cx, cy)
            x, y = nx, ny
        elif cmd in "Cc":
            c1x, c1y, c2x, c2y, nx, ny = [number() for _ in range(6)]
            if cmd == "c":
                c1x, c1y, c2x, c2y, nx, ny = x + c1x, y + c1y, x + c2x, y + c2y, x + nx, y + ny
            samples = []
            for k in range(1, 9):
                t = k / 8.0
                px = (1 - t) ** 3 * x + 3 * (1 - t) ** 2 * t * c1x + 3 * (1 - t) * t ** 2 * c2x + t ** 3 * nx
                py = (1 - t) ** 3 * y + 3 * (1 - t) ** 2 * t * c1y + 3 * (1 - t) * t ** 2 * c2y + t ** 3 * ny
                samples.append((px, py))
            add_curve(samples)
            last_ctrl = (c2x, c2y)
            x, y = nx, ny
        else:
            raise ValueError(f"unsupported path command {cmd!r} in {path_data}")
    return points


def bbox_of_path(path_data: str) -> tuple[float, float, float, float]:
    pts = path_points(path_data)
    xs = [p[0] for p in pts]
    ys = [p[1] for p in pts]
    return min(xs), min(ys), max(xs), max(ys)


def cubic_ellipse_path(cx: float, cy: float, rx: float, ry: float, rotate_deg: float = 0.0) -> str:
    k = 0.5522847498307936
    angle = math.radians(rotate_deg)
    ca, sa = math.cos(angle), math.sin(angle)

    def point(px: float, py: float) -> tuple[float, float]:
        if rotate_deg == 0.0:
            return px, py
        dx, dy = px - cx, py - cy
        return cx + dx * ca - dy * sa, cy + dx * sa + dy * ca

    segments = [
        ((cx + rx, cy), (cx + rx, cy + k * ry), (cx + k * rx, cy + ry), (cx, cy + ry)),
        ((cx, cy + ry), (cx - k * rx, cy + ry), (cx - rx, cy + k * ry), (cx - rx, cy)),
        ((cx - rx, cy), (cx - rx, cy - k * ry), (cx - k * rx, cy - ry), (cx, cy - ry)),
        ((cx, cy - ry), (cx + k * rx, cy - ry), (cx + rx, cy - k * ry), (cx + rx, cy)),
    ]
    out = []
    transformed_start = point(*segments[0][0])
    out.append(f"M {transformed_start[0]:.3f},{transformed_start[1]:.3f}")
    for segment in segments:
        c1, c2, end = point(*segment[1]), point(*segment[2]), point(*segment[3])
        out.append(f"C {c1[0]:.3f},{c1[1]:.3f} {c2[0]:.3f},{c2[1]:.3f} {end[0]:.3f},{end[1]:.3f}")
    out.append("Z")
    return " ".join(out)


def ellipse_bbox(cx: float, cy: float, rx: float, ry: float, rotate_deg: float) -> tuple[float, float, float, float]:
    angle = math.radians(rotate_deg)
    ca, sa = math.cos(angle), math.sin(angle)
    xs, ys = [], []
    for k in range(72):
        t = 2 * math.pi * k / 72
        dx, dy = rx * math.cos(t), ry * math.sin(t)
        xs.append(cx + dx * ca - dy * sa)
        ys.append(cy + dx * sa + dy * ca)
    return min(xs), min(ys), max(xs), max(ys)


def resolve_paint(value: str | None, gradients: dict[str, dict], bbox: tuple[float, float, float, float], inherited: str | None) -> tuple[str | None, dict | None]:
    raw = value if value is not None else inherited
    if raw is None or raw.strip() == "" or raw.strip() == "none":
        return None, None
    raw = raw.strip()
    ref = re.fullmatch(r"url\(#([A-Za-z0-9_-]+)\)", raw)
    if ref:
        gradient = gradients[ref.group(1)]
        minx, miny, maxx, maxy = bbox
        w, h = maxx - minx, maxy - miny
        stops = [(offset, color) for offset, color in gradient["stops"]]
        if gradient["type"] == "linear":
            resolved = {
                "type": "linear",
                "x1": minx + w * gradient["x1"],
                "y1": miny + h * gradient["y1"],
                "x2": minx + w * gradient["x2"],
                "y2": miny + h * gradient["y2"],
                "cx": 0.0, "cy": 0.0, "radius": 0.0,
                "stops": stops,
            }
        else:
            diagonal = math.hypot(w, h) / math.sqrt(2.0)
            resolved = {
                "type": "radial",
                "x1": 0.0, "y1": 0.0, "x2": 0.0, "y2": 0.0,
                "cx": minx + w * gradient["cx"],
                "cy": miny + h * gradient["cy"],
                "radius": diagonal * gradient["r"],
                "stops": stops,
            }
        return None, resolved
    return parse_color(raw), None


def collect_shapes(svg_root: ET.Element, gradients: dict[str, dict]) -> list[dict]:
    shapes: list[dict] = []

    def walk(element: ET.Element, inherited_fill: str | None, inherited_stroke: str | None) -> None:
        tag = tag_name(element)
        if tag in ("defs", "title", "desc"):
            return
        fill_attr = element.get("fill") if element.get("fill") is not None else inherited_fill
        stroke_attr = element.get("stroke") if element.get("stroke") is not None else inherited_stroke
        if tag in ("svg", "g"):
            for child in element:
                walk(child, fill_attr, stroke_attr)
            return
        shape: dict = {}
        if tag == "path":
            path_data = element.get("d", "").strip()
            bbox = bbox_of_path(path_data)
        elif tag == "circle":
            cx, cy, r = parse_float(element.get("cx"), 0.0), parse_float(element.get("cy"), 0.0), parse_float(element.get("r"), 0.0)
            path_data = cubic_ellipse_path(cx, cy, r, r)
            bbox = (cx - r, cy - r, cx + r, cy + r)
        elif tag == "ellipse":
            cx, cy = parse_float(element.get("cx"), 0.0), parse_float(element.get("cy"), 0.0)
            rx, ry = parse_float(element.get("rx"), 0.0), parse_float(element.get("ry"), 0.0)
            rotate = 0.0
            transform = element.get("transform")
            if transform:
                match = TRANSFORM_ROTATE_RE.search(transform)
                if not match or match.group(2) is None or match.group(3) is None:
                    raise ValueError(f"unsupported ellipse transform {transform!r}")
                rotate = float(match.group(1))
                cx, cy = float(match.group(2)), float(match.group(3))
            path_data = cubic_ellipse_path(cx, cy, rx, ry, rotate)
            bbox = ellipse_bbox(cx, cy, rx, ry, rotate)
        else:
            raise ValueError(f"unsupported SVG element {tag!r}")
        fill_color, fill_gradient = resolve_paint(fill_attr, gradients, bbox, None)
        stroke_color, stroke_gradient = resolve_paint(stroke_attr, gradients, bbox, None)
        if fill_attr is None and stroke_attr is None:
            fill_color = "#000000"
        stroke_width = parse_float(element.get("stroke-width"), 1.0)
        dash_value = element.get("stroke-dasharray")
        dash = [float(part) for part in re.split(r"[\s,]+", dash_value.strip()) if part] if dash_value else []
        shape.update({
            "path": path_data,
            "fill_color": fill_color,
            "fill_gradient": fill_gradient,
            "stroke_color": stroke_color,
            "stroke_gradient": stroke_gradient,
            "stroke_width": stroke_width,
            "stroke_cap": element.get("stroke-linecap"),
            "stroke_join": element.get("stroke-linejoin"),
            "dash": dash,
        })
        shapes.append(shape)

    walk(svg_root, None, None)
    return shapes


def kotlin_color(color: str | None) -> str:
    if color is None:
        return "null"
    return f"0xFF{color.lstrip('#')}.toInt()"


def kotlin_float(value: float) -> str:
    text = f"{value:.4f}".rstrip("0").rstrip(".")
    if text in ("-0", ""):
        text = "0"
    return f"{text}f"


def kotlin_string(value: str | None) -> str:
    if value is None:
        return "null"
    return '"' + value.replace('\\', '\\\\').replace('"', '\\"') + '"'


def kotlin_gradient(gradient: dict | None, indent: str) -> str:
    if gradient is None:
        return "null"
    stops = ", ".join(
        f"MedalGradientStop({kotlin_float(offset)}, {kotlin_color(color)})" for offset, color in gradient["stops"]
    )
    return (
        f"MedalGradient(\n{indent}    type = {kotlin_string(gradient['type'])},\n"
        f"{indent}    x1 = {kotlin_float(gradient['x1'])}, y1 = {kotlin_float(gradient['y1'])},\n"
        f"{indent}    x2 = {kotlin_float(gradient['x2'])}, y2 = {kotlin_float(gradient['y2'])},\n"
        f"{indent}    cx = {kotlin_float(gradient['cx'])}, cy = {kotlin_float(gradient['cy'])},\n"
        f"{indent}    radius = {kotlin_float(gradient['radius'])},\n"
        f"{indent}    stops = listOf({stops}),\n{indent})"
    )


def kotlin_shape(shape: dict, indent: str = "        ") -> str:
    dash = "null" if not shape["dash"] else "listOf(" + ", ".join(kotlin_float(v) for v in shape["dash"]) + ")"
    return (
        f"{indent}MedalShape(\n"
        f"{indent}    pathData = {kotlin_string(shape['path'])},\n"
        f"{indent}    fillColor = {kotlin_color(shape['fill_color'])},\n"
        f"{indent}    fillGradient = {kotlin_gradient(shape['fill_gradient'], indent + '    ')},\n"
        f"{indent}    strokeColor = {kotlin_color(shape['stroke_color'])},\n"
        f"{indent}    strokeGradient = {kotlin_gradient(shape['stroke_gradient'], indent + '    ')},\n"
        f"{indent}    strokeWidth = {kotlin_float(shape['stroke_width'])},\n"
        f"{indent}    strokeCap = {kotlin_string(shape['stroke_cap'])},\n"
        f"{indent}    strokeJoin = {kotlin_string(shape['stroke_join'])},\n"
        f"{indent}    dash = {dash},\n"
        f"{indent})"
    )


def generate() -> str:
    manifest = json.loads((ASSETS / "medals.json").read_text())
    if manifest.get("schemaVersion") != 1:
        raise ValueError("unsupported medals.json schemaVersion")
    view = manifest["viewBox"]
    tiers = manifest["tiers"]
    parts: list[str] = []
    parts.append("package de.pulselibre.gamification\n")
    parts.append("/**")
    parts.append(" * GENERATED by tools/svg_challenge_medals_to_android.py from the original SVG assets in")
    parts.append(" * app/src/main/assets/challenges (PR #1380). Do not edit by hand; the originals stay untouched.")
    parts.append(" */")
    parts.append("internal data class MedalGradientStop(val offset: Float, val color: Int)")
    parts.append("")
    parts.append("internal data class MedalGradient(")
    parts.append("    val type: String,")
    parts.append("    val x1: Float, val y1: Float, val x2: Float, val y2: Float,")
    parts.append("    val cx: Float, val cy: Float, val radius: Float,")
    parts.append("    val stops: List<MedalGradientStop>,")
    parts.append(")")
    parts.append("")
    parts.append("internal data class MedalShape(")
    parts.append("    val pathData: String,")
    parts.append("    val fillColor: Int?,")
    parts.append("    val fillGradient: MedalGradient?,")
    parts.append("    val strokeColor: Int?,")
    parts.append("    val strokeGradient: MedalGradient?,")
    parts.append("    val strokeWidth: Float,")
    parts.append("    val strokeCap: String?,")
    parts.append("    val strokeJoin: String?,")
    parts.append("    val dash: List<Float>?,")
    parts.append(")")
    parts.append("")
    parts.append("internal data class MedalArtwork(")
    parts.append("    val tierId: String,")
    parts.append("    val rank: Int,")
    parts.append("    val sourceAsset: String,")
    parts.append("    val viewBoxWidth: Float,")
    parts.append("    val viewBoxHeight: Float,")
    parts.append("    val shapes: List<MedalShape>,")
    parts.append(")")
    parts.append("")
    parts.append("internal data class MedalPalette(")
    parts.append("    val background: Int, val glow: Int, val mint: Int, val ink: Int, val orange: Int")
    parts.append(")")
    parts.append("")
    parts.append("internal object MedalArtworkData {")
    palette = manifest["palette"]
    parts.append("    val palette = MedalPalette(")
    parts.append(f"        background = {kotlin_color(palette['background'])},")
    parts.append(f"        glow = {kotlin_color(palette['glow'])},")
    parts.append(f"        mint = {kotlin_color(palette['mint'])},")
    parts.append(f"        ink = {kotlin_color(palette['ink'])},")
    parts.append(f"        orange = {kotlin_color(palette['orange'])},")
    parts.append("    )")
    parts.append("")
    parts.append("    val tiers: List<String> = listOf(" + ", ".join(kotlin_string(t["id"]) for t in tiers) + ")")
    parts.append("")
    for tier in tiers:
        tier_id = tier["id"]
        asset = tier["asset"]
        svg_path = ASSETS / asset
        root = ET.parse(svg_path).getroot()
        gradients = parse_gradients(root)
        shapes = collect_shapes(root, gradients)
        parts.append(f"    val {tier_id.upper()}: MedalArtwork = MedalArtwork(")
        parts.append(f"        tierId = {kotlin_string(tier_id)},")
        parts.append(f"        rank = {int(tier['rank'])},")
        parts.append(f"        sourceAsset = {kotlin_string(asset)},")
        parts.append(f"        viewBoxWidth = {kotlin_float(float(view[2]))},")
        parts.append(f"        viewBoxHeight = {kotlin_float(float(view[3]))},")
        parts.append("        shapes = listOf(")
        for shape in shapes:
            parts.append(kotlin_shape(shape) + ",")
        parts.append("        ),")
        parts.append("    )")
        parts.append("")
    parts.append("    fun artwork(tierId: String): MedalArtwork? = when (tierId) {")
    for tier in tiers:
        tier_id = tier["id"]
        parts.append(f"        {kotlin_string(tier_id)} -> {tier_id.upper()}")
    parts.append("        else -> null")
    parts.append("    }")
    parts.append("}")
    parts.append("")
    return "\n".join(parts)


def main(argv: list[str]) -> int:
    content = generate()
    if "--check" in argv:
        if not OUTPUT.exists() or OUTPUT.read_text() != content:
            print(f"{OUTPUT} is out of date; run tools/svg_challenge_medals_to_android.py", file=sys.stderr)
            return 1
        print("Medal artwork Kotlin is up to date.")
        return 0
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_text(content)
    print(f"Wrote {OUTPUT}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
