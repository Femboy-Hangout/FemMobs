"""Custom looks for FemMobs' event mobs and bosses: worn armour layers, 3D masks and weapon icons.

Everything is drawn from vanilla 26.3 textures (recoloured, trims baked in) plus procedurally painted masks, and
written as a FemItems content pack (namespace `femmobs`): FemItems builds it into the server resource pack, and
FemMobs' mob profiles point at it with `model: femmobs:<id>` and `worn: femmobs:<set>` (see config.yml).

usage: python make_looks.py <vanilla assets/minecraft/textures dir> <content pack output dir> [preview dir <custom: content pack dir>]

The vanilla textures come from the client jar (%APPDATA%/.minecraft/versions/26.3/26.3.jar).
"""
import json
import os
import random
import sys

from PIL import Image

VAN, OUT = sys.argv[1], sys.argv[2]
PREVIEW = sys.argv[3] if len(sys.argv) > 3 else None


# ------------------------------------------------------------------ helpers

def load(path):
    return Image.open(os.path.join(VAN, path)).convert("RGBA")


def save(im, path):
    full = os.path.join(OUT, path)
    os.makedirs(os.path.dirname(full), exist_ok=True)
    im.save(full)


def lum(c):
    return 0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2]


def lerp(a, b, t):
    return tuple(round(a[i] + (b[i] - a[i]) * t) for i in range(3))


def ramp(stops, t):
    t = max(0.0, min(1.0, t))
    f = t * (len(stops) - 1)
    i = min(int(f), len(stops) - 2)
    return lerp(stops[i], stops[i + 1], f - i)


def gradient_map(im, stops, mask=None):
    """Recolours by brightness: the darkest pixel gets stops[0], the brightest stops[-1]."""
    out = im.copy()
    pts = [(x, y) for y in range(im.height) for x in range(im.width)
           if im.getpixel((x, y))[3] and (mask is None or mask(im.getpixel((x, y))))]
    if not pts:
        return out
    ls = [lum(im.getpixel(p)) for p in pts]
    lo, hi = min(ls), max(ls)
    for p, l in zip(pts, ls):
        t = 0 if hi == lo else (l - lo) / (hi - lo)
        out.putpixel(p, ramp(stops, t) + (im.getpixel(p)[3],))
    return out


def hue_sat(c):
    r, g, b = (v / 255 for v in c[:3])
    mx, mn = max(r, g, b), min(r, g, b)
    if mx == mn:
        return 0.0, 0.0
    d = mx - mn
    s = d / mx
    if mx == r:
        h = ((g - b) / d) % 6
    elif mx == g:
        h = (b - r) / d + 2
    else:
        h = (r - g) / d + 4
    return h * 60, s


def is_wood(c):
    h, s = hue_sat(c)
    return 10 <= h <= 50 and s > 0.25


# ------------------------------------------------------------------ worn armour

BASE = [load("trims/color_palettes/trim_palette.png" if os.path.exists(os.path.join(VAN, "trims/color_palettes/trim_palette.png"))
             else "palettes/trim_base.png").getpixel((x, 0))[:3] for x in range(8)]


def trim(path, material):
    """A vanilla trim texture with its key palette swapped for the trim material's colours."""
    src = load(path)
    pal = load(f"palettes/trim/{material}.png")
    lookup = {BASE[i]: pal.getpixel((i, 0))[:3] for i in range(8)}
    out = Image.new("RGBA", src.size)
    for y in range(src.height):
        for x in range(src.width):
            p = src.getpixel((x, y))
            if p[3] and p[:3] in lookup:
                out.putpixel((x, y), lookup[p[:3]] + (p[3],))
    return out


# name: (vanilla base material, 4 colour stops dark -> light, trim pattern, trim material)
SETS = {
    # event mobs
    "forsaken": ("iron", [(30, 24, 22), (78, 62, 52), (140, 112, 88), (196, 170, 140)], "coast", "copper"),
    "forsaken_ranger": ("leather", [(22, 26, 18), (52, 60, 40), (96, 104, 72), (160, 164, 122)], "wayfinder", "iron"),
    "forsaken_guard": ("iron", [(20, 20, 24), (50, 50, 58), (98, 98, 110), (170, 170, 182)], "ward", "gold"),
    "dreadbound": ("netherite", [(14, 8, 20), (42, 22, 58), (86, 48, 112), (150, 110, 180)], "rib", "amethyst"),
    "championplate": ("netherite", [(16, 14, 12), (48, 40, 30), (120, 96, 50), (230, 190, 90)], "sentry", "gold"),
    # boss minions (bosses themselves wear their own drop set from the custom: pack)
    "cinder": ("leather", [(24, 10, 8), (70, 24, 14), (150, 56, 20), (240, 140, 60)], "rib", "gold"),
    "astral": ("leather", [(10, 6, 24), (30, 16, 64), (80, 50, 150), (180, 160, 240)], "spire", "amethyst"),
    "grave": ("leather", [(12, 12, 12), (36, 34, 32), (80, 76, 70), (150, 146, 138)], "silence", "iron"),
    "rime": ("leather", [(20, 40, 60), (60, 110, 150), (150, 200, 230), (230, 248, 255)], "ward", "diamond"),
    "squall": ("leather", [(40, 32, 10), (110, 86, 20), (200, 160, 40), (250, 236, 170)], "bolt", "copper"),
    "blight": ("leather", [(10, 22, 10), (28, 60, 24), (70, 120, 40), (170, 210, 110)], "eye", "emerald"),
}


def make_sets():
    for name, (material, stops, pattern, trim_material) in SETS.items():
        for layer, folder in (("layer_1", "humanoid"), ("layer_2", "humanoid_leggings")):
            worn = gradient_map(load(f"entity/equipment/{folder}/{material}.png"), stops)
            if material == "leather":
                worn.alpha_composite(gradient_map(load(f"entity/equipment/{folder}/leather_overlay.png"), stops[:3]))
            worn.alpha_composite(trim(f"trims/entity/{folder}/{pattern}.png", trim_material))
            save(worn, f"textures/armor/{name}_{layer}.png")


# ------------------------------------------------------------------ weapons

# id: (vanilla icon, metal stops, handle stops or None to keep the vanilla handle)
WEAPONS = {
    "grunt_sword": ("iron_sword", [(40, 30, 26), (98, 74, 58), (150, 120, 96), (204, 184, 160)], [(30, 22, 16), (66, 48, 32), (104, 78, 52)]),
    "guard_sword": ("iron_sword", [(22, 22, 28), (60, 60, 72), (120, 120, 134), (200, 200, 214)], [(60, 40, 8), (150, 110, 30), (230, 190, 80)]),
    "ravager_axe": ("iron_axe", [(26, 24, 26), (70, 66, 70), (130, 124, 128), (210, 200, 196)], [(40, 20, 14), (90, 40, 26), (140, 70, 44)]),
    "dreadbound_sword": ("iron_sword", [(20, 10, 30), (60, 30, 90), (120, 70, 170), (210, 180, 250)], [(16, 12, 20), (40, 32, 48), (80, 66, 90)]),
    "champion_blade": ("iron_sword", [(70, 50, 10), (160, 120, 30), (230, 190, 80), (255, 244, 200)], [(40, 10, 10), (110, 24, 24), (170, 50, 40)]),
    "cinder_sword": ("iron_sword", [(40, 14, 8), (120, 40, 14), (220, 100, 30), (255, 200, 110)], [(20, 14, 12), (50, 36, 30), (90, 66, 56)]),
    "shade_sword": ("iron_sword", [(14, 8, 30), (40, 24, 80), (100, 70, 180), (200, 180, 255)], [(10, 8, 16), (30, 24, 40), (60, 50, 76)]),
    "grave_sword": ("iron_sword", [(20, 20, 20), (56, 54, 50), (110, 106, 98), (180, 176, 166)], [(24, 18, 14), (54, 42, 32), (86, 70, 56)]),
    "rime_sword": ("iron_sword", [(30, 60, 90), (80, 140, 190), (160, 214, 240), (240, 252, 255)], [(30, 40, 56), (70, 90, 120), (120, 150, 180)]),
    "squall_sword": ("iron_sword", [(50, 40, 12), (130, 104, 26), (220, 180, 50), (255, 246, 190)], [(20, 20, 30), (50, 50, 70), (90, 90, 120)]),
    "blight_sword": ("iron_sword", [(14, 30, 12), (40, 80, 30), (90, 150, 50), (190, 230, 130)], [(26, 20, 12), (60, 46, 26), (96, 76, 44)]),
}

# id: (wood stops, string stops)
BOWS = {
    "forsaken_bow": ([(26, 20, 16), (64, 50, 38), (110, 88, 64)], [(120, 110, 96), (200, 190, 170)]),
    "astral_bow": ([(16, 10, 36), (50, 30, 100), (120, 90, 210)], [(150, 140, 220), (240, 236, 255)]),
    "grave_bow": ([(18, 18, 18), (50, 48, 44), (100, 96, 88)], [(110, 110, 110), (190, 190, 190)]),
    "rime_bow": ([(40, 70, 100), (100, 160, 200), (190, 230, 250)], [(170, 210, 230), (250, 255, 255)]),
    "blight_bow": ([(14, 30, 12), (40, 80, 30), (100, 150, 60)], [(130, 170, 90), (210, 240, 170)]),
}


def make_weapons():
    for name, (base, metal, handle) in WEAPONS.items():
        src = load(f"item/{base}.png")
        out = gradient_map(src, metal, mask=lambda c: not is_wood(c))
        if handle:
            out = gradient_map(out, handle, mask=is_wood)
        save(out, f"textures/item/{name}.png")
    for name, (wood, string) in BOWS.items():
        for suffix in ("", "_pulling_0", "_pulling_1", "_pulling_2"):
            src = load(f"item/bow{suffix}.png")
            out = gradient_map(src, wood, mask=is_wood)
            out = gradient_map(out, string, mask=lambda c: not is_wood(c) and hue_sat(c)[1] < 0.25)
            save(out, f"textures/item/{name}{suffix}.png")


# ------------------------------------------------------------------ 3D masks
#
# A head item is drawn as a block at 0.625 scale centred on the head, so in model units the head is the cube
# 1.6..14.4 (one head pixel = 1.6 units) and the north face looks forward. Each mask is a shell just outside the
# head plus decorations, textured from a 64x64 sheet of 16x16 tiles.

TILE = 16
H0, H1 = 0.8, 15.2  # the shell: half a head pixel outside the head (1.6..14.4)


class Mask:
    def __init__(self, name, stops, seed):
        self.name = name
        self.stops = stops
        self.rng = random.Random(seed)
        self.sheet = Image.new("RGBA", (64, 64))
        self.elements = []
        self.next_tile = 0

    # --- painting
    def tile(self):
        t = self.next_tile
        self.next_tile += 1
        return t

    def uv(self, t, x0=0, y0=0, x1=16, y1=16):
        cx, cy = (t % 4) * TILE, (t // 4) * TILE
        return [(cx + x0) / 4, (cy + y0) / 4, (cx + x1) / 4, (cy + y1) / 4]

    def paint(self, t, fn):
        """fn(x, y) -> (r, g, b[, a]) or None for each pixel of the 16x16 tile."""
        cx, cy = (t % 4) * TILE, (t // 4) * TILE
        for y in range(TILE):
            for x in range(TILE):
                c = fn(x, y)
                if c is not None:
                    self.sheet.putpixel((cx + x, cy + y), tuple(c[:3]) + ((c[3],) if len(c) > 3 else (255,)))

    def metal(self, t, base=0.55, rim=True, noise=0.12, chunky=2):
        """A worn surface: noisy shading, darker rim, a lighter top edge."""
        cells = {}

        def fn(x, y):
            key = (x // chunky, y // chunky)
            if key not in cells:
                cells[key] = self.rng.uniform(-noise, noise)
            v = base + cells[key] - 0.15 * (y / TILE)
            if rim and (x in (0, TILE - 1) or y == TILE - 1):
                v -= 0.25
            if rim and y == 0:
                v += 0.15
            return ramp(self.stops, v)
        self.paint(t, fn)

    # --- geometry
    def box(self, frm, to, tiles, rotation=None, glow=False, skip=()):
        """tiles: one tile for every face, or a dict face -> tile (missing faces use 'all')."""
        if isinstance(tiles, int):
            tiles = {"all": tiles}
        faces = {}
        for face in ("north", "south", "east", "west", "up", "down"):
            if face in skip:
                continue
            t = tiles.get(face, tiles.get("all"))
            if t is None:
                continue
            faces[face] = {"uv": self.uv(t), "texture": "#0"}
        el = {"from": [round(v, 3) for v in frm], "to": [round(v, 3) for v in to], "faces": faces}
        if rotation:
            el["rotation"] = rotation
        if glow:
            el["light_emission"] = 15
        self.elements.append(el)

    def shell(self, front, side, top, back=None):
        self.box([H0, H0, H0], [H1, H1, H1], {"north": front, "south": back if back is not None else side,
                                              "east": side, "west": side, "up": top, "down": side})

    def eyes(self, color, y=7.6, gap=1.6, w=1.6, h=0.8, z=None):
        """Two glowing eyes on the front, a sliver in front of the shell."""
        t = self.tile()
        self.paint(t, lambda x, yy: color)
        z = H0 - 0.05 if z is None else z
        for cx in (8 - gap - w, 8 + gap):
            self.box([cx, y, z - 0.1], [cx + w, y + h, z], {"north": t}, glow=True, skip=("south", "east", "west", "up", "down"))

    def write(self):
        model = {"textures": {"0": f"{self.name}", "particle": f"{self.name}"}, "elements": self.elements}
        os.makedirs(os.path.join(OUT, "models/masks"), exist_ok=True)
        with open(os.path.join(OUT, f"models/masks/{self.name}.json"), "w") as f:
            json.dump(model, f, indent=1)
        self.sheet.save(os.path.join(OUT, f"models/masks/{self.name}.png"))


def face_with(m, base_tile_fn, overlay):
    """A front tile: the shell's surface with an overlay(x, y) -> colour or None painted on top."""
    t = m.tile()
    base_tile_fn(t)
    cx, cy = (t % 4) * TILE, (t // 4) * TILE
    for y in range(TILE):
        for x in range(TILE):
            c = overlay(x, y)
            if c is not None:
                m.sheet.putpixel((cx + x, cy + y), tuple(c[:3]) + (255,))
    return t


def visor_slit(m, y0=6, y1=8, color=(10, 8, 8)):
    return lambda x, y: color if y0 <= y < y1 and 2 <= x <= 13 else None


def hood(m, eye_color, rim=2, top_peak=True, void=(8, 6, 10)):
    """A hood: a deeper shell with a dark opening on the front and glowing eyes in it."""
    side = m.tile(); m.metal(side, 0.45, noise=0.1)
    top = m.tile(); m.metal(top, 0.5, rim=False, noise=0.1)
    front = face_with(m, lambda t: m.metal(t, 0.45, noise=0.1),
                      lambda x, y: void if rim <= x < TILE - rim and y >= 4 else None)
    m.box([H0 - 0.8, H0 - 0.4, H0 - 0.8], [H1 + 0.8, H1 + 0.8, H1 + 0.8], {"north": front, "south": side, "east": side, "west": side, "up": top})
    if top_peak:
        m.box([6.8, H1 + 0.8, H0 - 1.2], [9.2, H1 + 2.0, H0 + 3.0], side)
    m.eyes(eye_color, y=7.0, z=H0 - 0.9)
    return side


def horns(m, tile, length=4.8, up=True, thick=1.2):
    """Two horns that sweep out and up from the sides of the helm."""
    y = H1 - 3.2
    for side, x0, angle in (("west", H0 - length, -22.5 if up else 22.5), ("east", H1, 22.5 if up else -22.5)):
        m.box([x0, y, 7.2], [x0 + length, y + thick, 7.2 + thick], tile,
              rotation={"angle": angle, "axis": "z", "origin": [H0 if side == "west" else H1, y, 8]})
        tip_x = x0 - 1.2 if side == "west" else x0 + length + 0.0
        m.box([tip_x, y + 1.6, 7.4], [tip_x + 1.2, y + 3.6, 7.4 + 0.8], tile,
              rotation={"angle": angle * 2 if abs(angle * 2) <= 45 else angle, "axis": "z", "origin": [tip_x + 0.6, y + 1.6, 8]})


def spikes(m, tile, count=5, height=2.4, y=H1, z0=7.2, glow=False):
    step = (H1 - H0 - 1.6) / (count - 1)
    for i in range(count):
        x = H0 + 0.4 + i * step
        h = height * (1.4 if i == count // 2 else 1.0)
        m.box([x, y, z0], [x + 0.8, y + h, z0 + 0.8], tile, glow=glow)


def solid(m, color):
    t = m.tile()
    m.paint(t, lambda x, y: color)
    return t


# --- the masks ---------------------------------------------------------------

def mask_grunt():
    m = Mask("grunt_helm", SETS["forsaken"][1], 1)
    side = m.tile(); m.metal(side)
    top = m.tile(); m.metal(top, 0.6, rim=False)
    front = face_with(m, lambda t: m.metal(t), lambda x, y: (12, 8, 6) if (6 <= y <= 7 and 2 <= x <= 13) or (x in (7, 8) and 8 <= y <= 12) else None)
    m.shell(front, side, top)
    m.box([H0 - 0.4, H0 + 3.2, H0 - 0.4], [H1 + 0.4, H0 + 4.0, H1 + 0.4], side)  # brim
    m.eyes((200, 60, 40), y=8.4, gap=1.4, w=1.2, h=0.6)
    m.write()


def mask_archer():
    m = Mask("archer_hood", SETS["forsaken_ranger"][1], 2)
    hood(m, (140, 255, 120))
    m.write()


def mask_ravager():
    m = Mask("ravager_mask", SETS["forsaken_guard"][1], 3)
    side = m.tile(); m.metal(side)
    top = m.tile(); m.metal(top, 0.6, rim=False)
    fang = (220, 210, 190)
    front = face_with(m, lambda t: m.metal(t), lambda x, y: (10, 8, 8) if 5 <= y <= 6 and 2 <= x <= 13 else
                      fang if y in (11, 12) and x in (4, 6, 9, 11) else (10, 8, 8) if y == 10 and 3 <= x <= 12 else None)
    m.shell(front, side, top)
    horn = m.tile(); m.paint(horn, lambda x, y: ramp([(120, 110, 90), (200, 190, 160), (240, 232, 210)], 1 - y / 16))
    horns(m, horn, length=5.6)
    # A vindicator's nose sticks out 2 pixels: a muzzle plate covers it.
    muzzle = face_with(m, lambda t: m.metal(t, 0.5), lambda x, y: fang if y in (10, 11) and x % 3 == 1 else (10, 8, 8) if y == 9 else None)
    m.box([5.6, H0 - 1.6, H0 - 3.6], [10.4, H0 + 4.8, H0], {"north": muzzle, "east": side, "west": side, "up": top, "down": side})
    m.eyes((255, 90, 40), y=8.4, gap=1.6, w=1.4, h=0.6)
    m.write()


def mask_dreadbound():
    m = Mask("dreadbound_helm", SETS["dreadbound"][1], 4)
    side = m.tile(); m.metal(side)
    top = m.tile(); m.metal(top, 0.55, rim=False)
    front = face_with(m, lambda t: m.metal(t), lambda x, y: (12, 4, 18) if (y == 6 and 2 <= x <= 13) or (x in (7, 8) and 6 <= y <= 12) else None)
    m.shell(front, side, top)
    spike = m.tile(); m.metal(spike, 0.75, rim=False)
    spikes(m, spike, count=5, height=2.8)
    m.eyes((190, 90, 255), y=8.6, gap=1.2, w=1.6, h=0.5)
    m.write()


def mask_guard():
    m = Mask("guard_helm", SETS["forsaken_guard"][1], 5)
    gold = [(80, 60, 10), (170, 130, 30), (240, 200, 80), (255, 245, 190)]
    side = m.tile(); m.metal(side)
    top = m.tile(); m.metal(top, 0.6, rim=False)
    front = face_with(m, lambda t: m.metal(t), lambda x, y: (8, 8, 10) if (y == 7 and 2 <= x <= 13) or (x in (7, 8) and 9 <= y <= 13) else
                      ramp(gold, 0.7) if x in (7, 8) and y < 7 else None)
    m.shell(front, side, top)
    plume = m.tile(); m.paint(plume, lambda x, y: ramp([(90, 10, 10), (170, 30, 30), (220, 70, 60)], (x % 4) / 4 + 0.2))
    m.box([7.2, H1, 4.0], [8.8, H1 + 2.4, 12.8], plume)
    m.write()


def mask_champion():
    m = Mask("champion_helm", SETS["championplate"][1], 6)
    gold = [(90, 66, 10), (180, 140, 40), (245, 205, 90), (255, 248, 210)]
    side = m.tile(); m.metal(side, 0.35)
    top = m.tile(); m.metal(top, 0.4, rim=False)
    front = face_with(m, lambda t: m.metal(t, 0.35), lambda x, y: (6, 4, 4) if (6 <= y <= 7 and 2 <= x <= 13) else
                      ramp(gold, 0.8) if (x in (7, 8) and (y < 6 or y > 7)) or y in (5, 8) and 2 <= x <= 13 else None)
    m.shell(front, side, top)
    crown = m.tile(); m.paint(crown, lambda x, y: ramp(gold, 1 - y / 20 + (0.1 if x % 3 == 0 else 0)))
    m.box([H0 - 0.2, H1 - 0.8, H0 - 0.2], [H1 + 0.2, H1 + 0.4, H1 + 0.2], crown)  # crown band
    for x in (H0 + 0.2, 7.2, H1 - 1.0):
        for z in (H0 - 0.2, H1 - 0.6):
            m.box([x, H1 + 0.4, z], [x + 0.8, H1 + 2.0, z + 0.8], crown)
    plume = m.tile(); m.paint(plume, lambda x, y: ramp([(110, 14, 14), (190, 34, 34), (240, 90, 70)], (x % 4) / 4 + 0.15))
    m.box([7.2, H1 + 0.4, 6.0], [8.8, H1 + 3.2, 14.4], plume)
    m.eyes((255, 220, 120), y=6.6 * 1 + 0.6, gap=1.6, w=1.4, h=0.5)
    m.write()


def mask_molten():
    m = Mask("molten_helm", [(28, 14, 10), (64, 36, 30), (110, 60, 40), (160, 90, 50)], 7)
    lava = [(160, 40, 10), (240, 110, 20), (255, 200, 80)]
    side = m.tile(); m.metal(side, 0.35)
    crack = lambda x, y: ramp(lava, 0.6) if (x + y * 3) % 11 == 0 or (x * 2 + y) % 13 == 0 else None
    side = face_with(m, lambda t: m.metal(t, 0.35), crack)
    top = face_with(m, lambda t: m.metal(t, 0.4, rim=False), crack)
    front = face_with(m, lambda t: m.metal(t, 0.35), lambda x, y: (8, 4, 2) if 6 <= y <= 7 and 2 <= x <= 13 else crack(x, y) if y > 9 else None)
    m.shell(front, side, top)
    obsidian = m.tile(); m.paint(obsidian, lambda x, y: ramp([(10, 6, 16), (40, 24, 60), (80, 50, 110)], ((x * 7 + y * 3) % 10) / 10))
    horns(m, obsidian, length=5.2)
    ember = m.tile(); m.paint(ember, lambda x, y: ramp(lava, 1 - y / 16))
    spikes(m, ember, count=3, height=1.6, glow=True)
    m.eyes((255, 160, 40), y=7.6, gap=1.6, w=1.6, h=0.8)
    m.write()


def mask_cosmic():
    m = Mask("cosmic_hood", [(14, 4, 30), (44, 12, 78), (90, 40, 160), (170, 130, 230)], 8)
    rng = random.Random(80)
    stars = {(rng.randrange(16), rng.randrange(16)) for _ in range(9)}
    side = face_with(m, lambda t: m.metal(t, 0.4, noise=0.08), lambda x, y: (240, 230, 255) if (x, y) in stars else None)
    top = face_with(m, lambda t: m.metal(t, 0.45, rim=False, noise=0.08), lambda x, y: (240, 230, 255) if (y, x) in stars else None)
    front = face_with(m, lambda t: m.metal(t, 0.4, noise=0.08), lambda x, y: (4, 2, 10) if 2 <= x <= 13 and y >= 4 else None)
    m.box([H0 - 0.8, H0 - 0.4, H0 - 0.8], [H1 + 0.8, H1 + 0.8, H1 + 0.8], {"north": front, "south": side, "east": side, "west": side, "up": top})
    m.box([6.8, H1 + 0.8, H0 - 1.2], [9.2, H1 + 2.0, H0 + 3.0], side)
    m.eyes((235, 210, 255), y=7.0, z=H0 - 0.9)
    halo = m.tile(); m.paint(halo, lambda x, y: (220, 190, 255))
    r0, r1, y = 4.0, 12.0, H1 + 3.2
    for frm, to in (([r0, y, r0], [r1, y + 0.4, r0 + 0.6]), ([r0, y, r1 - 0.6], [r1, y + 0.4, r1]),
                    ([r0, y, r0], [r0 + 0.6, y + 0.4, r1]), ([r1 - 0.6, y, r0], [r1, y + 0.4, r1])):
        m.box(frm, to, halo, glow=True)
    m.write()


def mask_reaper():
    m = Mask("reaper_hood", [(8, 8, 9), (24, 24, 27), (50, 50, 56), (90, 90, 100)], 9)
    bone = [(150, 146, 130), (210, 206, 190), (240, 238, 228)]
    side = m.tile(); m.metal(side, 0.45, noise=0.1)
    top = m.tile(); m.metal(top, 0.5, rim=False, noise=0.1)

    def skull(x, y):
        if not (3 <= x <= 12 and y >= 4):
            return None
        if y in (7, 8) and (4 <= x <= 6 or 9 <= x <= 11):
            return (6, 6, 6)
        if y == 10 and x in (7, 8):
            return (20, 20, 20)
        if y == 13 and x % 2 == 0:
            return (40, 40, 40)
        return ramp(bone, 1 - (y - 4) / 14)
    front = face_with(m, lambda t: m.metal(t, 0.45, noise=0.1), lambda x, y: (6, 6, 7) if (x in (2, 13) and y >= 4) else skull(x, y))
    m.box([H0 - 0.8, H0 - 0.4, H0 - 0.8], [H1 + 0.8, H1 + 0.8, H1 + 0.8], {"north": front, "south": side, "east": side, "west": side, "up": top})
    m.box([6.8, H1 + 0.8, H0 - 1.2], [9.2, H1 + 2.0, H0 + 3.0], side)
    m.eyes((120, 255, 160), y=7.4, gap=1.5, w=1.4, h=0.6, z=H0 - 0.9)
    m.write()


def mask_frost():
    m = Mask("frost_helm", [(12, 38, 64), (40, 120, 184), (100, 180, 230), (224, 247, 255)], 10)
    side = m.tile(); m.metal(side, 0.5)
    top = m.tile(); m.metal(top, 0.6, rim=False)
    front = face_with(m, lambda t: m.metal(t, 0.5), lambda x, y: (6, 16, 30) if (6 <= y <= 7 and 2 <= x <= 13) or (x in (7, 8) and 6 <= y <= 10) else None)
    m.shell(front, side, top)
    horn = m.tile(); m.paint(horn, lambda x, y: ramp([(160, 150, 130), (220, 212, 190), (250, 248, 240)], 1 - y / 16))
    horns(m, horn, length=6.0)
    beard = m.tile(); m.paint(beard, lambda x, y: ramp([(150, 200, 230), (210, 240, 255), (250, 255, 255)], ((x * 5 + y) % 7) / 7))
    m.box([4.0, H0 - 3.2, H0 - 1.0], [12.0, H0 + 2.4, H0 + 0.6], beard)
    m.eyes((180, 240, 255), y=8.2, gap=1.6, w=1.4, h=0.5)
    m.write()


def mask_storm():
    m = Mask("storm_kabuto", [(20, 20, 26), (50, 50, 64), (100, 100, 120), (170, 170, 190)], 11)
    gold = [(120, 90, 10), (220, 180, 40), (255, 240, 150)]
    side = m.tile(); m.metal(side, 0.45)
    top = m.tile(); m.metal(top, 0.5, rim=False)
    bolt = {(9, 4), (8, 5), (7, 6), (8, 6), (9, 6), (8, 7), (7, 8)}
    front = face_with(m, lambda t: m.metal(t, 0.4), lambda x, y: (8, 8, 10) if (y == 7 and 2 <= x <= 13) else
                      ramp(gold, 0.8) if (x, y) in bolt else (30, 30, 36) if y >= 10 and (x + y) % 3 == 0 else None)
    m.shell(front, side, top)
    m.box([H0 - 1.6, H0 + 1.2, H0 - 1.6], [H1 + 1.6, H0 + 2.0, H1 + 1.6], side)  # shikoro (neck and side guard)
    crest = m.tile(); m.paint(crest, lambda x, y: ramp(gold, 1 - y / 16))
    m.box([7.6, H1 - 1.2, H0 - 0.6], [8.4, H1 + 0.4, H0 + 0.2], crest)
    for angle, x0 in ((22.5, 8.0), (-22.5, 3.2)):
        m.box([x0, H1 - 0.8, H0 - 0.6], [x0 + 4.8, H1 + 0.0, H0 + 0.0], crest, glow=True,
              rotation={"angle": angle, "axis": "z", "origin": [8, H1 - 0.8, H0 - 0.3]})
    m.eyes((255, 240, 120), y=8.4, gap=1.6, w=1.4, h=0.5)
    m.write()


def mask_venom():
    m = Mask("venom_hood", [(8, 26, 8), (31, 77, 31), (60, 120, 50), (150, 210, 100)], 12)
    side = hood(m, (190, 255, 80))
    m.box([H0 - 2.4, H0 + 2.4, 6.4], [H0 - 0.8, H1 + 0.4, 9.6], side)  # cobra flare
    m.box([H1 + 0.8, H0 + 2.4, 6.4], [H1 + 2.4, H1 + 0.4, 9.6], side)
    fang = m.tile(); m.paint(fang, lambda x, y: (235, 235, 215))
    for x in (6.0, 9.4):
        m.box([x, H0 + 1.0, H0 - 1.0], [x + 0.6, H0 + 2.6, H0 - 0.4], fang)
    m.write()


def mask_simple(name, set_name, seed, eye, kind):
    m = Mask(name, SETS[set_name][1], seed)
    if kind == "hood":
        hood(m, eye)
    elif kind == "crown":  # ice or ember crown over a plain helm
        side = m.tile(); m.metal(side)
        top = m.tile(); m.metal(top, 0.6, rim=False)
        front = face_with(m, lambda t: m.metal(t), lambda x, y: (8, 8, 10) if 6 <= y <= 7 and 2 <= x <= 13 else None)
        m.shell(front, side, top)
        spike = m.tile(); m.metal(spike, 0.8, rim=False)
        spikes(m, spike, count=4, height=2.0, glow=name == "cinder_mask")
        m.eyes(eye, y=8.4, gap=1.4, w=1.2, h=0.5)
    elif kind == "jingasa":  # a wide conical straw-and-lacquer hat over a cloth mask
        side = m.tile(); m.metal(side, 0.4)
        top = m.tile(); m.metal(top, 0.5, rim=False)
        front = face_with(m, lambda t: m.metal(t, 0.4), lambda x, y: (10, 8, 6) if 6 <= y <= 7 and 2 <= x <= 13 else None)
        m.shell(front, side, top)
        hat = m.tile(); m.metal(hat, 0.7, rim=False)
        m.box([H0 - 3.2, H1 - 0.4, H0 - 3.2], [H1 + 3.2, H1 + 0.4, H1 + 3.2], hat)
        m.box([H0 - 0.8, H1 + 0.4, H0 - 0.8], [H1 + 0.8, H1 + 1.2, H1 + 0.8], hat)
        m.box([5.6, H1 + 1.2, 5.6], [10.4, H1 + 2.0, 10.4], hat)
        m.eyes(eye, y=8.4, gap=1.4, w=1.2, h=0.5)
    m.write()


MASKS = [mask_grunt, mask_archer, mask_ravager, mask_dreadbound, mask_guard, mask_champion, mask_molten,
         mask_cosmic, mask_reaper, mask_frost, mask_storm, mask_venom]
SIMPLE_MASKS = [
    ("cinder_mask", "cinder", 20, (255, 150, 40), "crown"),
    ("shade_hood", "astral", 21, (220, 200, 255), "hood"),
    ("grave_hood", "grave", 22, (160, 255, 170), "hood"),
    ("rime_crown", "rime", 23, (200, 245, 255), "crown"),
    ("squall_hat", "squall", 24, (255, 240, 120), "jingasa"),
    ("blight_hood", "blight", 25, (190, 255, 80), "hood"),
]


# ------------------------------------------------------------------ content pack yml

def write_items():
    lines = [
        "# FemMobs mob looks: worn armour, 3D masks and weapons for the event mobs and bosses.",
        "# Generated by FemMobs tools/looks/make_looks.py; mobs use them through `model:` and `worn:` in",
        "# FemMobs' config.yml. The items are hidden from /items (player-menu: false); they exist so FemItems",
        "# puts their models in the resource pack.",
        "categories:",
        "  Mob Looks:",
        "    color: \"#9ca3af\"",
        "    pane: gray",
        "    description: [\"Worn by FemMobs event mobs and bosses\"]",
        "",
        "equipment:",
    ]
    for name in SETS:
        lines += [f"  {name}:", f"    layer-1: armor/{name}_layer_1", f"    layer-2: armor/{name}_layer_2"]
    lines += ["", "items:"]
    mask_names = [f.__name__ for f in MASKS]
    names = ["grunt_helm", "archer_hood", "ravager_mask", "dreadbound_helm", "guard_helm", "champion_helm", "molten_helm",
             "cosmic_hood", "reaper_hood", "frost_helm", "storm_kabuto", "venom_hood"] + [s[0] for s in SIMPLE_MASKS]
    assert len(names) == len(mask_names) + len(SIMPLE_MASKS)
    for name in names:
        lines += [f"  {name}:", f"    name: \"{name.replace('_', ' ').title()}\"", "    material: PAPER",
                  f"    model-file: masks/{name}", "    slot: head", "    category: Mob Looks", "    player-menu: false"]
    for name, (base, _, _) in WEAPONS.items():
        material = "IRON_AXE" if base.endswith("axe") else "IRON_SWORD"
        lines += [f"  {name}:", f"    name: \"{name.replace('_', ' ').title()}\"", f"    material: {material}",
                  f"    texture: item/{name}", "    category: Mob Looks", "    player-menu: false"]
    for name in BOWS:
        lines += [f"  {name}:", f"    name: \"{name.replace('_', ' ').title()}\"", "    material: BOW",
                  f"    texture: item/{name}", "    category: Mob Looks", "    player-menu: false"]
    with open(os.path.join(OUT, "items.yml"), "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines) + "\n")


# ------------------------------------------------------------------ which mob wears what

# profile: (body, skin, {slot: (model, worn)}). worn "none" = 3D mask on the head; None = keep the vanilla layer.
C, F = "custom", "femmobs"
MOBS = {
    "grunt": ("zombie", "zombie/zombie", {"main-hand": (f"{F}:grunt_sword", None), "helmet": (f"{F}:grunt_helm", "none"),
              "chestplate": (None, f"{F}:forsaken"), "leggings": (None, f"{F}:forsaken"), "boots": (None, f"{F}:forsaken")}),
    "archer": ("skeleton", "skeleton/skeleton", {"main-hand": (f"{F}:forsaken_bow", None), "helmet": (f"{F}:archer_hood", "none"),
               "chestplate": (None, f"{F}:forsaken_ranger"), "leggings": (None, f"{F}:forsaken_ranger"), "boots": (None, f"{F}:forsaken_ranger")}),
    "ravager": ("illager", "illager/vindicator", {"main-hand": (f"{F}:ravager_axe", None), "helmet": (f"{F}:ravager_mask", "none")}),
    "dreadbound": ("zombie", "zombie/husk", {"main-hand": (f"{F}:dreadbound_sword", None), "helmet": (f"{F}:dreadbound_helm", "none"),
                   "chestplate": (None, f"{F}:dreadbound"), "leggings": (None, f"{F}:dreadbound"), "boots": (None, f"{F}:dreadbound")}),
    "champion": ("skeleton", "skeleton/wither_skeleton", {"main-hand": (f"{F}:champion_blade", None), "helmet": (f"{F}:champion_helm", "none"),
                 "chestplate": (None, f"{F}:championplate"), "leggings": (None, f"{F}:championplate"), "boots": (None, f"{F}:championplate")}),
    "forsaken_guard": ("zombie", "zombie/zombie", {"main-hand": (f"{F}:guard_sword", None), "helmet": (f"{F}:guard_helm", "none"),
                       "chestplate": (None, f"{F}:forsaken_guard")}),
    "molten_warden": ("zombie", "zombie/husk", {"main-hand": (f"{C}:molten_mace", None), "helmet": (f"{F}:molten_helm", None),
                      "chestplate": (None, f"{C}:magmaforged"), "leggings": (None, f"{C}:magmaforged"), "boots": (None, f"{C}:magmaforged")}),
    "cosmic_wraith": ("skeleton", "skeleton/wither_skeleton", {"main-hand": (f"{C}:cosmic_sword", None), "helmet": (f"{F}:cosmic_hood", None),
                      "chestplate": (None, f"{C}:voidwoven"), "leggings": (None, f"{C}:voidwoven"), "boots": (None, f"{C}:voidwoven")}),
    "cosmic_shade": ("skeleton", "skeleton/wither_skeleton", {"main-hand": (f"{F}:shade_sword", None), "helmet": (f"{F}:shade_hood", None)}),
    "hollow_reaper": ("skeleton", "skeleton/skeleton", {"main-hand": (f"{C}:reapers_scythe", None), "helmet": (f"{F}:reaper_hood", "none"),
                      "chestplate": (None, f"{C}:gravebound"), "leggings": (None, f"{C}:gravebound"), "boots": (None, f"{C}:gravebound")}),
    "frost_jarl": ("skeleton", "skeleton/stray", {"main-hand": (f"{C}:frost_axe", None), "helmet": (f"{F}:frost_helm", None),
                   "chestplate": (None, f"{C}:jarlsplate"), "leggings": (None, f"{C}:jarlsplate"), "boots": (None, f"{C}:jarlsplate")}),
    "frost_wisp": ("skeleton", "skeleton/stray", {"main-hand": (f"{F}:rime_bow", None), "helmet": (f"{F}:rime_crown", "none")}),
    "storm_ronin": ("zombie", "zombie/zombie", {"main-hand": (f"{C}:storm_katana", None), "helmet": (f"{F}:storm_kabuto", None),
                    "chestplate": (None, f"{C}:stormcaller"), "leggings": (None, f"{C}:stormcaller"), "boots": (None, f"{C}:stormcaller")}),
    "venom_stalker": ("skeleton", "skeleton/bogged", {"main-hand": (f"{C}:poison_dagger", None), "helmet": (f"{F}:venom_hood", "none"),
                      "chestplate": (None, f"{C}:venomweave"), "leggings": (None, f"{C}:venomweave"), "boots": (None, f"{C}:venomweave")}),
    "cinder_thrall": ("zombie", "zombie/husk", {"main-hand": (f"{F}:cinder_sword", None), "helmet": (f"{F}:cinder_mask", None),
                      "chestplate": (None, f"{F}:cinder")}),
    "astral_archer": ("skeleton", "skeleton/skeleton", {"main-hand": (f"{F}:astral_bow", None), "helmet": (f"{F}:shade_hood", None),
                      "chestplate": (None, f"{F}:astral")}),
    "restless_dead": ("zombie", "zombie/zombie", {"main-hand": (f"{F}:grave_sword", None), "helmet": (f"{F}:grave_hood", "none"),
                      "chestplate": (None, f"{F}:grave")}),
    "grave_archer": ("skeleton", "skeleton/skeleton", {"main-hand": (f"{F}:grave_bow", None), "helmet": (f"{F}:grave_hood", "none"),
                     "chestplate": (None, f"{F}:grave")}),
    "frozen_thrall": ("zombie", "zombie/zombie", {"main-hand": (f"{F}:rime_sword", None), "helmet": (f"{F}:rime_crown", None),
                      "chestplate": (None, f"{F}:rime")}),
    "storm_disciple": ("zombie", "zombie/zombie", {"main-hand": (f"{F}:squall_sword", None), "helmet": (f"{F}:squall_hat", "none"),
                       "chestplate": (None, f"{F}:squall")}),
    "venom_bogged": ("skeleton", "skeleton/bogged", {"main-hand": (f"{F}:blight_bow", None), "helmet": (f"{F}:blight_hood", "none")}),
    "blighted_husk": ("zombie", "zombie/husk", {"main-hand": (f"{F}:blight_sword", None), "helmet": (f"{F}:blight_hood", "none"),
                      "chestplate": (None, f"{F}:blight")}),
}


# ------------------------------------------------------------------ preview renders (needs the custom: pack's textures)

import math


def rot_y(p, a):
    c, s = math.cos(a), math.sin(a)
    return (p[0] * c + p[2] * s, p[1], -p[0] * s + p[2] * c)


def rot_x(p, a):
    c, s = math.cos(a), math.sin(a)
    return (p[0], p[1] * c - p[2] * s, p[1] * s + p[2] * c)


def rot_axis(p, axis, deg, origin):
    a = math.radians(deg)
    x, y, z = (p[i] - origin[i] for i in range(3))
    c, s = math.cos(a), math.sin(a)
    if axis == "x":
        y, z = y * c - z * s, y * s + z * c
    elif axis == "y":
        x, z = x * c + z * s, -x * s + z * c
    else:
        x, y = x * c - y * s, x * s + y * c
    return (x + origin[0], y + origin[1], z + origin[2])


FACES = {  # corners TL, TR, BR, BL of each face of the box (x0..x1, y0..y1, z0..z1), the front facing -z
    "north": lambda a, b: [(a[0], b[1], a[2]), (b[0], b[1], a[2]), (b[0], a[1], a[2]), (a[0], a[1], a[2])],
    "south": lambda a, b: [(b[0], b[1], b[2]), (a[0], b[1], b[2]), (a[0], a[1], b[2]), (b[0], a[1], b[2])],
    "west": lambda a, b: [(a[0], b[1], b[2]), (a[0], b[1], a[2]), (a[0], a[1], a[2]), (a[0], a[1], b[2])],
    "east": lambda a, b: [(b[0], b[1], a[2]), (b[0], b[1], b[2]), (b[0], a[1], b[2]), (b[0], a[1], a[2])],
    "up": lambda a, b: [(a[0], b[1], b[2]), (b[0], b[1], b[2]), (b[0], b[1], a[2]), (a[0], b[1], a[2])],
    "down": lambda a, b: [(a[0], a[1], a[2]), (b[0], a[1], a[2]), (b[0], a[1], b[2]), (a[0], a[1], b[2])],
}


class Scene:
    def __init__(self, yaw=-28, pitch=-14):
        self.quads = []  # (depth, screen polygon, colour)
        self.yaw, self.pitch = math.radians(yaw), math.radians(pitch)

    def view(self, p):
        q = rot_x(rot_y(p, self.yaw), self.pitch)
        return q

    def face(self, corners, tex, rect, glow=False):
        """corners: TL, TR, BR, BL in world space; rect: (x0, y0, x1, y1) pixels of tex (may be reversed)."""
        v = [self.view(c) for c in corners]
        e1 = [v[1][i] - v[0][i] for i in range(3)]
        e2 = [v[3][i] - v[0][i] for i in range(3)]
        nz = e1[0] * e2[1] - e1[1] * e2[0]
        if nz >= 0:  # facing away
            return
        x0, y0, x1, y1 = rect
        w, h = abs(x1 - x0), abs(y1 - y0)
        if w == 0 or h == 0:
            return
        sx, sy = (1 if x1 > x0 else -1), (1 if y1 > y0 else -1)
        for j in range(h):
            for i in range(w):
                px, py = x0 + sx * i + (0 if sx > 0 else -1), y0 + sy * j + (0 if sy > 0 else -1)
                if not (0 <= px < tex.width and 0 <= py < tex.height):
                    continue
                col = tex.getpixel((px, py))
                if col[3] < 128:
                    continue

                def at(u, t):
                    top = [v[0][k] + (v[1][k] - v[0][k]) * u for k in range(3)]
                    bot = [v[3][k] + (v[2][k] - v[3][k]) * u for k in range(3)]
                    return [top[k] + (bot[k] - top[k]) * t for k in range(3)]
                pts = [at(i / w, j / h), at((i + 1) / w, j / h), at((i + 1) / w, (j + 1) / h), at(i / w, (j + 1) / h)]
                depth = sum(p[2] for p in pts) / 4
                self.quads.append((depth, [(p[0], -p[1]) for p in pts], col[:3]))

    def skin_box(self, tex, a, b, u, v, size, inflate=0.0):
        w, h, d = size
        a = [a[i] - inflate for i in range(3)]
        b = [b[i] + inflate for i in range(3)]
        rects = {"west": (u, v + d, u + d, v + d + h), "north": (u + d, v + d, u + d + w, v + d + h),
                 "east": (u + d + w, v + d, u + 2 * d + w, v + d + h), "south": (u + 2 * d + w, v + d, u + 2 * d + 2 * w, v + d + h),
                 "up": (u + d, v, u + d + w, v + d), "down": (u + d + w, v + d, u + d + 2 * w, v)}
        for name, rect in rects.items():
            self.face(FACES[name](a, b), tex, rect)

    def model(self, model, tex, head_center):
        for el in model["elements"]:
            a, b = el["from"], el["to"]
            rot = el.get("rotation")
            for name, f in el["faces"].items():
                corners = FACES[name](a, b)
                if rot:
                    corners = [rot_axis(c, rot["axis"], rot["angle"], rot["origin"]) for c in corners]
                corners = [((c[0] - 8) / 1.6 + head_center[0], (c[1] - 8) / 1.6 + head_center[1], (c[2] - 8) / 1.6 + head_center[2]) for c in corners]
                u0, v0, u1, v1 = (x * tex.width / 16 for x in f["uv"])
                self.face(corners, tex, (round(u0), round(v0), round(u1), round(v1)))

    def render(self, scale=10, size=(260, 400), offset=(130, 330)):
        im = Image.new("RGBA", size, (0, 0, 0, 0))
        from PIL import ImageDraw
        d = ImageDraw.Draw(im)
        for depth, poly, col in sorted(self.quads, key=lambda q: -q[0]):
            d.polygon([(offset[0] + x * scale, offset[1] + y * scale) for x, y in poly], fill=col)
        return im


def texture_of(key, kind, custom_dir):
    ns, name = key.split(":")
    root = OUT if ns == "femmobs" else custom_dir
    if kind == "worn1":
        return Image.open(os.path.join(root, f"textures/armor/{name}_layer_1.png")).convert("RGBA")
    if kind == "worn2":
        return Image.open(os.path.join(root, f"textures/armor/{name}_layer_2.png")).convert("RGBA")
    return Image.open(os.path.join(root, f"textures/item/{name}.png")).convert("RGBA")


def render_mob(profile, custom_dir):
    body, skin_path, gear = MOBS[profile]
    skin = load(f"entity/{skin_path}.png")
    s = Scene()
    thin = body == "skeleton"
    arm, leg = (2, 2) if thin else (4, 4)
    tall = skin.height == 64
    s.skin_box(skin, (-4, 24, -4), (4, 32, 4), 0, 0, (8, 8, 8))
    if body == "illager":
        s.skin_box(skin, (-4, 12, -3), (4, 24, 3), 16, 20, (8, 12, 6))
        s.skin_box(skin, (-4, 15, -5), (4, 19, -1), 40, 38, (8, 4, 4))  # folded arms
        s.skin_box(skin, (-4, 0, -2), (0, 12, 2), 0, 22, (4, 12, 4))
        s.skin_box(skin, (0, 0, -2), (4, 12, 2), 0, 22, (4, 12, 4))
    else:
        s.skin_box(skin, (-4, 12, -2), (4, 24, 2), 16, 16, (8, 12, 4))
        s.skin_box(skin, (-4 - arm, 12, -arm / 2), (-4, 24, arm / 2), 40, 16, (arm, 12, arm))
        s.skin_box(skin, (4, 12, -arm / 2), (4 + arm, 24, arm / 2), 32 if tall else 40, 48 if tall else 16, (arm, 12, arm))
        s.skin_box(skin, (-leg / 2 - (1 if thin else 2), 0, -leg / 2), (leg / 2 - (1 if thin else 2), 12, leg / 2), 0, 16, (leg, 12, leg))
        s.skin_box(skin, (-leg / 2 + (1 if thin else 2), 0, -leg / 2), (leg / 2 + (1 if thin else 2), 12, leg / 2), 16 if tall else 0, 48 if tall else 16, (leg, 12, leg))
    for slot, (model, worn) in gear.items():
        if slot in ("chestplate", "leggings", "boots") and worn and body != "illager":
            l1, l2 = texture_of(worn, "worn1", custom_dir), texture_of(worn, "worn2", custom_dir)
            if slot == "chestplate":
                s.skin_box(l1, (-4, 12, -2), (4, 24, 2), 16, 16, (8, 12, 4), inflate=1.0)
                s.skin_box(l1, (-8, 12, -2), (-4, 24, 2), 40, 16, (4, 12, 4), inflate=1.0)
                s.skin_box(l1, (4, 12, -2), (8, 24, 2), 40, 16, (4, 12, 4), inflate=1.0)
            if slot == "leggings":
                s.skin_box(l2, (-4, 12, -2), (4, 24, 2), 16, 16, (8, 12, 4), inflate=0.5)
                s.skin_box(l2, (-4, 0, -2), (0, 12, 2), 0, 16, (4, 12, 4), inflate=0.5)
                s.skin_box(l2, (0, 0, -2), (4, 12, 2), 0, 16, (4, 12, 4), inflate=0.5)
            if slot == "boots":
                s.skin_box(l1, (-4, 0, -2), (0, 12, 2), 0, 16, (4, 12, 4), inflate=1.0)
                s.skin_box(l1, (0, 0, -2), (4, 12, 2), 0, 16, (4, 12, 4), inflate=1.0)
        if slot == "helmet" and model:
            name = model.split(":")[1]
            with open(os.path.join(OUT, f"models/masks/{name}.json")) as f:
                m = json.load(f)
            s.model(m, Image.open(os.path.join(OUT, f"models/masks/{name}.png")).convert("RGBA"), (0, 28, 0))
    im = s.render()
    weapon = gear.get("main-hand", (None, None))[0]
    if weapon:
        icon = texture_of(weapon, "item", custom_dir).resize((64, 64), Image.NEAREST)
        im.alpha_composite(icon, (4, 4))
    return im


def make_previews(custom_dir):
    from PIL import ImageDraw
    os.makedirs(PREVIEW, exist_ok=True)
    tiles = [(p, render_mob(p, custom_dir)) for p in MOBS]
    cols = 6
    sheet = Image.new("RGBA", (cols * 260, ((len(tiles) + cols - 1) // cols) * 420), (58, 62, 70, 255))
    d = ImageDraw.Draw(sheet)
    for i, (name, im) in enumerate(tiles):
        x, y = (i % cols) * 260, (i // cols) * 420
        sheet.alpha_composite(im, (x, y))
        d.text((x + 8, y + 400), name, fill=(255, 255, 255))
    sheet.save(os.path.join(PREVIEW, "mobs.png"))
    print("preview", os.path.join(PREVIEW, "mobs.png"))


# ------------------------------------------------------------------ main

if __name__ == "__main__":
    make_sets()
    make_weapons()
    for fn in MASKS:
        fn()
    for args in SIMPLE_MASKS:
        mask_simple(*args)
    write_items()
    print("wrote", OUT)
    if PREVIEW:
        make_previews(sys.argv[4])
