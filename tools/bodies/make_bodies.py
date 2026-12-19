"""
Makes the player-style skins FemMobs' humanoid mobs wear as their bodies (mob-bodies in config.yml).

    python make_bodies.py [preview.png]

Writes 64x64 skins to tools/bodies/pack/assets/femmobs/textures/entity/body/<mob>.png. That folder goes into
FemItems' resourcepack/include/ (so the skins are in the server's resource pack), and FemMobs shows each body
with the skin `femmobs:entity/body/<mob>` (a Mannequin skin patch, no skin upload needed).

Each skin is painted from a theme: skin or face, eyes, hair/hood, shirt, trim, belt, sleeves, gloves, trousers and
boots, plus extras (beards, skull faces, glowing cracks, stars, cloaks, sashes). Most of it is under the mob's
armour and mask; what shows (arms, legs, faces, the shape) is what makes it not look like a zombie any more.
"""
import os
import random
import sys
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "pack", "assets", "femmobs", "textures", "entity", "body")


def rgb(h):
    h = h.lstrip("#")
    return tuple(int(h[i:i + 2], 16) for i in (0, 2, 4))


def shade(c, f):
    return tuple(max(0, min(255, int(v * f))) for v in c[:3]) + (255,)


class Skin:
    def __init__(self, seed, slim):
        self.img = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
        self.px = self.img.load()
        self.r = random.Random(seed)
        self.slim = slim

    def put(self, x, y, c, noise=0.06):
        if c is None:
            return
        if len(c) == 4 and c[3] == 0:
            return
        f = 1 + self.r.uniform(-noise, noise)
        self.px[x, y] = shade(c, f) if len(c) < 4 or c[3] == 255 else c

    def box(self, u, v, w, h, d, paint):
        """A cuboid in the skin layout; paint(face, x, y, w, h) -> colour for each pixel of each face."""
        faces = {
            "top": (u + d, v, w, d), "bottom": (u + d + w, v, w, d),
            "right": (u, v + d, d, h), "front": (u + d, v + d, w, h),
            "left": (u + d + w, v + d, d, h), "back": (u + 2 * d + w, v + d, w, h),
        }
        for face, (fx, fy, fw, fh) in faces.items():
            for y in range(fh):
                for x in range(fw):
                    self.put(fx + x, fy + y, paint(face, x, y, fw, fh))


def band(y, h, rows):
    """rows: list of (from_fraction, colour), top to bottom; returns the colour for row y of h."""
    c = rows[0][1]
    for start, colour in rows:
        if y >= start * h - 1e-9:
            c = colour
    return c


def paint_skin(t, seed):
    s = Skin(seed, t.get("slim", False))
    skin, eyes = rgb(t["skin"]), rgb(t["eyes"])
    hair = rgb(t["hair"]) if t.get("hair") else None
    shirt, trim = rgb(t["shirt"]), rgb(t.get("trim", t["shirt"]))
    belt = rgb(t.get("belt", t["shirt"]))
    sleeve, glove = rgb(t.get("sleeve", t["shirt"])), rgb(t.get("gloves", t["skin"]))
    pants, boots = rgb(t["pants"]), rgb(t["boots"])
    glow = rgb(t["glow"]) if t.get("glow") else None
    face = t.get("face", "human")

    # ---- head (base)
    def head(face_name, x, y, w, h):
        if face_name == "top":
            return hair or skin
        if face_name == "bottom":
            return skin
        c = skin
        if hair and (y <= 1 or (face_name in ("right", "left", "back") and y <= 5)):
            c = hair
        if face_name == "back" and hair:
            c = hair
        if face_name == "front":
            if face == "skull":
                # bone with dark sockets, a nose hole and teeth
                if y in (3, 4) and x in (1, 2, 5, 6):
                    return glow or (20, 20, 24)
                if y == 5 and x in (3, 4):
                    return (30, 28, 30)
                if y == 6 and x in (1, 3, 5):
                    return shade(skin, 0.55)
                return skin
            if face == "void":
                if y == 3 and x in (1, 2, 5, 6):
                    return eyes
                if t.get("stars") and s.r.random() < 0.08:
                    return (240, 230, 255)
                return skin
            if hair and y <= 1:
                return hair
            if y == 3 and x in (1, 2, 5, 6):
                return (245, 245, 245) if x in (1, 5) else eyes
            if t.get("beard") and y >= 5:
                return rgb(t["beard"]) if not (y == 6 and x in (3, 4)) else shade(rgb(t["beard"]), 0.7)
            if y == 6 and x in (3, 4):
                return shade(skin, 0.7)
            if glow and s.r.random() < 0.07:
                return glow
        if glow and face_name != "front" and s.r.random() < 0.05:
            return glow
        return c
    s.box(0, 0, 8, 8, 8, head)

    # ---- hat overlay: hood or nothing
    if t.get("hood"):
        hood = rgb(t["hood"])
        def hat(face_name, x, y, w, h):
            if face_name == "front":
                return hood if (y <= 1 or x == 0 or x == 7) else (0, 0, 0, 0)
            if face_name == "bottom":
                return (0, 0, 0, 0)
            return hood
        s.box(32, 0, 8, 8, 8, hat)

    # ---- body
    def body(face_name, x, y, w, h):
        if face_name in ("top", "bottom"):
            return shirt
        c = band(y, h, [(0, shirt), (0.67, belt), (0.75, pants if t.get("robe") is None else shirt)])
        if t.get("robe"):
            c = band(y, h, [(0, shirt), (0.5, belt), (0.59, rgb(t["robe"]))])
        if face_name == "front" and trim != shirt and x in (3, 4) and y < 8:
            c = trim
        if t.get("sash") and face_name in ("front", "back") and (x + y) % 8 in (0, 1):
            c = rgb(t["sash"])
        if t.get("stars") and s.r.random() < 0.05:
            c = (235, 225, 255)
        if glow and t.get("cracks") and s.r.random() < 0.12:
            c = glow
        return c
    s.box(16, 16, 8, 12, 4, body)

    # ---- arms
    aw = 3 if s.slim else 4
    def arm(face_name, x, y, w, h):
        if face_name == "top":
            return sleeve
        if face_name == "bottom":
            return glove
        c = band(y, h, [(0, sleeve), (0.67, trim if trim != shirt else sleeve), (0.75, glove)])
        if glow and t.get("cracks") and s.r.random() < 0.12:
            c = glow
        return c
    s.box(40, 16, aw, 12, 4, arm)
    s.box(32, 48, aw, 12, 4, arm)

    # ---- legs
    def leg(face_name, x, y, w, h):
        if face_name == "top":
            return pants
        if face_name == "bottom":
            return boots
        if t.get("robe"):
            c = band(y, h, [(0, rgb(t["robe"])), (0.75, boots)])
        else:
            c = band(y, h, [(0, pants), (0.75, boots)])
        if glow and t.get("cracks") and s.r.random() < 0.1:
            c = glow
        return c
    s.box(0, 16, 4, 12, 4, leg)
    s.box(16, 48, 4, 12, 4, leg)

    # ---- cloak on the jacket overlay (back and sides)
    if t.get("cloak"):
        cloak = rgb(t["cloak"])
        def jacket(face_name, x, y, w, h):
            if face_name == "back" or (face_name in ("right", "left") and y < 4):
                return cloak
            return (0, 0, 0, 0)
        s.box(16, 32, 8, 12, 4, jacket)
    return s.img


# One theme per humanoid mob (keys are FemMobs profile keys). Colours are hex.
THEMES = {
    "grunt":          dict(skin="#b9b3a6", eyes="#7a1f1f", hair="#3b3028", shirt="#4a3d2f", trim="#6b5a44", belt="#2a221b", gloves="#2e2620", pants="#3a342c", boots="#1f1a16"),
    "archer":         dict(slim=True, skin="#c9b8a0", eyes="#2f5d3a", hair="#2a2620", hood="#2e4a2c", shirt="#3a5a36", belt="#5a3e24", gloves="#4a3424", pants="#2c3a28", boots="#3a2a1c", cloak="#24391f"),
    "ravager":        dict(skin="#c7a083", eyes="#3b2a1a", hair="#5a3a1e", beard="#6b4423", shirt="#5c4630", trim="#8a6a48", belt="#2f2216", gloves="#4b3a2a", pants="#3e3022", boots="#241a12"),
    "dreadbound":     dict(skin="#9c9a96", eyes="#b31d1d", hair="#1c1c1f", shirt="#2b2b31", trim="#5a1717", belt="#141417", gloves="#1e1e22", pants="#25252b", boots="#111114", cloak="#3a1010"),
    "champion":       dict(skin="#d6a77a", eyes="#2a6bd1", hair="#e7c56a", shirt="#e9e4d8", trim="#d4a62a", belt="#8a5c12", gloves="#cfa037", pants="#cfc8b6", boots="#6b4a18", cloak="#9b1c1c"),
    "forsaken_guard": dict(skin="#b3ab9c", eyes="#3a4f7a", hair="#30302f", shirt="#36506e", trim="#9aa3ad", belt="#252a31", gloves="#4b5561", pants="#2b3d54", boots="#1b222c"),
    "molten_warden":  dict(skin="#2b211d", eyes="#ffb02e", glow="#ff6a1a", cracks=True, hair="#1a1311", shirt="#3a2a22", belt="#1a1210", gloves="#2b1f1a", pants="#2d221c", boots="#160f0c"),
    "cinder_thrall":  dict(skin="#5b4f49", eyes="#ff8a1a", glow="#e8541a", cracks=True, shirt="#3b302a", belt="#241c18", gloves="#3b302a", pants="#332a24", boots="#1c1512"),
    "cosmic_wraith":  dict(skin="#120c22", eyes="#d58cff", face="void", stars=True, shirt="#1d1238", trim="#8a5cf0", belt="#0b0718", sleeve="#1d1238", gloves="#2e1d58", robe="#170e2e", pants="#170e2e", boots="#0b0718", hood="#24164a"),
    "cosmic_shade":   dict(skin="#1a1230", eyes="#b07cff", face="void", stars=True, shirt="#22163f", belt="#120b24", gloves="#22163f", robe="#1a1131", pants="#1a1131", boots="#0d0820"),
    "astral_archer":  dict(slim=True, skin="#d7d0e8", eyes="#7f6ae0", hair="#e8e4f6", hood="#28305e", shirt="#252d5a", trim="#c9b56a", belt="#151a38", gloves="#1c2248", pants="#1e244a", boots="#121530", stars=True, cloak="#1c2350"),
    "hollow_reaper":  dict(skin="#e3dfd2", eyes="#101012", face="skull", glow="#5cf2ff", hood="#151317", shirt="#1d1a20", belt="#0f0d11", sleeve="#1d1a20", gloves="#e3dfd2", robe="#18151b", pants="#18151b", boots="#0f0d11", cloak="#121014"),
    "restless_dead":  dict(skin="#a8a99a", eyes="#d9e7c6", hair="#4a463e", shirt="#6d6a5e", trim="#8b877a", belt="#45433b", gloves="#a8a99a", pants="#57544a", boots="#2f2d28"),
    "grave_archer":   dict(slim=True, skin="#bdb4a2", eyes="#4b5f3c", hair="#2c2520", hood="#3d3428", shirt="#4b4034", belt="#2a221b", gloves="#3a2f24", pants="#3a3229", boots="#211b16", cloak="#2f281f"),
    "frost_jarl":     dict(skin="#a9c7d6", eyes="#d8f4ff", hair="#eef6fa", beard="#e3eff5", shirt="#5a6f7e", trim="#c7d7e0", belt="#3a2a1e", gloves="#6b5440", pants="#45505a", boots="#3d2e22", cloak="#e9eef0"),
    "frost_wisp":     dict(slim=True, skin="#cfe8f4", eyes="#4fb7e8", hair="#f2fbff", shirt="#9fcfe6", trim="#e7f6fc", belt="#6aa8c6", gloves="#cfe8f4", robe="#a8d6ea", pants="#a8d6ea", boots="#7fb8d2"),
    "frozen_thrall":  dict(skin="#8fa6b3", eyes="#c9f0ff", hair="#d7e5ec", shirt="#4f6370", trim="#a9bdc9", belt="#2f3b44", gloves="#7e95a3", pants="#3f505b", boots="#263139"),
    "storm_ronin":    dict(skin="#cfa98a", eyes="#1c1c22", hair="#16161c", shirt="#1f2a44", trim="#c7c9d1", belt="#a31f2a", sash="#a31f2a", gloves="#20232c", pants="#1a2236", boots="#121318"),
    "storm_disciple": dict(skin="#c9a283", eyes="#2a2e3a", hair="#1d1d22", shirt="#2f7f74", trim="#f0d35a", belt="#1d4c46", gloves="#2c3a3a", robe="#286b62", pants="#286b62", boots="#1b2a2a"),
    "venom_stalker":  dict(skin="#3f5a33", eyes="#c8ff4a", hair="#1a2116", hood="#1d2a18", shirt="#22301c", trim="#8fcf2e", belt="#111a0e", gloves="#2a3a22", pants="#1d2918", boots="#0f160c", cloak="#18230f"),
    "venom_bogged":   dict(skin="#6f7a4a", eyes="#d7ff6a", hair="#3c4a26", shirt="#4e5a32", trim="#7d8a4a", belt="#2e351d", gloves="#5a6638", pants="#3e4628", boots="#262b18"),
    "blighted_husk":  dict(skin="#b3a56a", eyes="#e0f05a", glow="#a7c43a", cracks=True, hair="#5a4a2a", shirt="#6a5a3a", belt="#3a3020", gloves="#8a7a4a", pants="#54482e", boots="#2e2618"),
    "lost_soul":      dict(slim=True, skin="#bfeef0", eyes="#1f6f78", face="void", shirt="#a6e3e8", trim="#e8fbfc", belt="#7fcdd5", gloves="#bfeef0", robe="#9adbe1", pants="#9adbe1", boots="#7fcdd5"),
}


def main():
    os.makedirs(OUT, exist_ok=True)
    images = []
    for i, (mob, theme) in enumerate(THEMES.items()):
        img = paint_skin(theme, seed=i * 7919 + 17)
        img.save(os.path.join(OUT, f"{mob}.png"))
        images.append((mob, img))
    if len(sys.argv) > 1:
        cols = 6
        rows = (len(images) + cols - 1) // cols
        sheet = Image.new("RGBA", (cols * 70, rows * 70), (40, 40, 46, 255))
        for i, (mob, img) in enumerate(images):
            sheet.alpha_composite(img, ((i % cols) * 70 + 3, (i // cols) * 70 + 3))
        sheet.resize((sheet.width * 4, sheet.height * 4), Image.NEAREST).save(sys.argv[1])
    print(f"{len(images)} skins written to {OUT}")


if __name__ == "__main__":
    main()
