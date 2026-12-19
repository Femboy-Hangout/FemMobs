"""
Makes the FemItems instance keys: one key per instance type and difficulty, each with its own 16x16 texture.

    python make_keys.py [preview.png]

Writes tools/looks/femmobs/keys.yml and tools/looks/femmobs/textures/item/keys/<type>_<difficulty>.png into the
femmobs content pack (next to the mob looks), and optionally a preview sheet. FemMobs finds the keys through
key.femitems-id in instances.yml ("femmobs:<type>_key_<difficulty>").

Each type's key has its own bow (a shield, a skull, a crown, a flame, a star, a scythe, a snowflake, a lightning
bolt, a drop of venom, a little maze) in its own colours; the gem and the number of teeth show the difficulty
(easy 1, normal 2, hard 3, nightmare 4).
"""
import os
import sys
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
PACK = os.path.join(HERE, "..", "looks", "femmobs")

# Each type's key has its own bow (the part you hold), drawn as a 9x9 mask: '#' metal, 'a' accent, 'g' gem,
# 'G' gem highlight, '.' empty. The shaft starts at (6, 6) and runs to the bottom right; the teeth are on its end.
BOWS = {
    # The Pit: a shield.
    "arena": """
.#######.
#aaaaaaa#
#a##g##a#
#a#gGg#a#
#a##g##a#
#aa###aa#
.#aaaaa#.
..##a##..
....#....""",
    # Dreadbound's Crypt: a skull with gem eyes.
    "dreadbound_crypt": """
..#####..
.#######.
#########
#gg###gg#
#Gg###Gg#
####a####
.#######.
..#a#a#..
..#####..""",
    # Champion's Hall: a crown.
    "champion_hall": """
a...a...a
##.###.##
#########
#g##G##g#
#########
.#aaaaa#.
..#####..
...###...
....#....""",
    # Molten Forge: a flame.
    "molten_forge": """
....a....
...aa....
..a##a...
..###aa..
.a#gg#a..
.##gG##a.
.#######.
..#####..
...###...""",
    # Cosmic Rift: a four-pointed star.
    "cosmic_rift": """
....a....
....a....
...a#a...
aa##g##aa
...gGg...
...a#a...
....a.#..
....a....
.........""",
    # Reaper's Tomb: a scythe blade.
    "reaper_tomb": """
..######.
.#aaaaaa#
#aa#####.
#a#......
#a#...#g#
.#....#G#
......###
.......##
.........""",
    # Frost Vault: a snowflake.
    "frost_vault": """
....a....
.a..#..a.
..#.#.#..
...###...
a###G###a
...#g#...
..#.#.#..
.a..#..a.
....a....""",
    # Storm Temple: a lightning bolt.
    "storm_temple": """
.....aaa.
....aaa..
...aaa...
..aaaaaa.
.aagGaa..
....aaa..
...aa##..
..aa.....
.........""",
    # Venom Nest: a drop of venom.
    "venom_nest": """
....#....
...#a#...
...#a#...
..#aaa#..
.#aagaa#.
.#agGga#.
.#aaaaa#.
..#aaa#..
...###...""",
    # Lost Labyrinth: a little maze.
    "maze": """
#########
#.....#.#
#.###.#.#
#.#g#...#
#.#G###.#
#.#...#.#
#.###.#.#
#.....#..
#######..""",
}

# type key -> (name, metal colour, accent colour, name gradient)
TYPES = {
    "arena": ("The Pit", (112, 106, 100), (205, 150, 52), ("#f59e0b", "#78350f")),
    "dreadbound_crypt": ("Dreadbound's Crypt", (214, 208, 188), (96, 112, 80), ("#a3b18a", "#4b5d3a")),
    "champion_hall": ("Champion's Hall", (226, 182, 62), (226, 230, 240), ("#fde68a", "#d97706")),
    "molten_forge": ("Molten Forge", (255, 196, 70), (226, 74, 30), ("#fb923c", "#b91c1c")),
    "cosmic_rift": ("Cosmic Rift", (150, 92, 214), (250, 238, 196), ("#c084fc", "#4c1d95")),
    "reaper_tomb": ("Reaper's Tomb", (70, 66, 78), (196, 202, 214), ("#e7e5e4", "#57534e")),
    "frost_vault": ("Frost Vault", (140, 204, 238), (236, 248, 255), ("#bae6fd", "#0284c7")),
    "storm_temple": ("Storm Temple", (72, 160, 140), (250, 222, 84), ("#5eead4", "#0f766e")),
    "venom_nest": ("Venom Nest", (60, 96, 34), (150, 214, 60), ("#bef264", "#3f6212")),
    "maze": ("Lost Labyrinth", (146, 104, 64), (80, 150, 60), ("#86efac", "#166534")),
    "grand_maze": ("Grand Labyrinth", (222, 196, 132), (196, 120, 48), ("#fde68a", "#b45309")),
    "endless_maze": ("Endless Labyrinth", (64, 66, 76), (40, 170, 190), ("#67e8f9", "#164e63")),
}
# The bigger maze tiers share the Lost Labyrinth's little maze, in their own colours.
BOWS["grand_maze"] = BOWS["endless_maze"] = BOWS["maze"]
# The boss arenas: (arena key, name, the dungeon whose bow and colours it shares). Their keys get a crossguard across
# the shaft, so an arena key reads as a sword-key next to the same boss's dungeon key.
ARENAS = [
    ("dreadbound_arena", "Dreadbound's Pit", "dreadbound_crypt"),
    ("champion_arena", "Champion's Colosseum", "champion_hall"),
    ("molten_arena", "Molten Crucible", "molten_forge"),
    ("cosmic_arena", "Starfall Ring", "cosmic_rift"),
    ("reaper_arena", "Reaper's Circle", "reaper_tomb"),
    ("frost_arena", "Frozen Coliseum", "frost_vault"),
    ("storm_arena", "Thunder Dojo", "storm_temple"),
    ("venom_arena", "Venom Pit", "venom_nest"),
]
for _key, _name, _dungeon in ARENAS:
    BOWS[_key] = BOWS[_dungeon]
    _n, _metal, _accent, _grad = TYPES[_dungeon]
    TYPES[_key] = (_name, _metal, _accent, _grad)
CROSSGUARD = {"dreadbound_arena", "champion_arena", "molten_arena", "cosmic_arena", "reaper_arena", "frost_arena", "storm_arena", "venom_arena"}

# difficulty -> (label for the name, gem colour, teeth)
DIFFICULTIES = {
    "easy": ("<green>Easy</green>", (74, 222, 128), 1),
    "normal": ("<yellow>Normal</yellow>", (250, 204, 21), 2),
    "hard": ("<red>Hard</red>", (239, 68, 68), 3),
    "nightmare": ("<dark_red><bold>Nightmare</bold></dark_red>", (192, 38, 211), 4),
}


def shade(c, f):
    return tuple(max(0, min(255, int(v * f))) for v in c) + (255,)


def key_texture(bow, metal, accent, gem, teeth, crossguard=False):
    """The type's bow at the top left, a two-pixel shaft to the bottom right, and one tooth per difficulty."""
    img = Image.new("RGBA", (16, 16), (0, 0, 0, 0))
    px = img.load()
    kind = {}
    for y, row in enumerate(bow.strip().split()):
        for x, c in enumerate(row):
            if c != ".":
                kind[(x, y)] = c
    for i in range(6, 14):
        for p in ((i, i), (i + 1, i)):
            if p[0] < 16 and p not in kind:
                kind[p] = "#"
    if crossguard:
        # A bar across the shaft just below the bow, like a sword's guard.
        for p in ((10, 6), (11, 5), (6, 10), (5, 11), (9, 7), (7, 9)):
            kind[p] = "a"
    for t in range(teeth):
        i = 13 - t * 2
        for k in (1, 2):
            p = (i - k + 1, i + k)
            if 0 <= p[0] < 16 and p[1] < 16:
                kind.setdefault(p, "#")
    body = set(kind)
    outline = shade(metal, 0.3)
    for (x, y) in body:
        for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            n = (x + dx, y + dy)
            if n not in body and 0 <= n[0] < 16 and 0 <= n[1] < 16:
                px[n] = outline
    for (x, y), c in kind.items():
        if c in "gG":
            px[x, y] = shade(gem, 1.45) if c == "G" else shade(gem, 0.95)
            continue
        base = metal if c == "#" else accent
        edge_tl = (x - 1, y) not in body or (x, y - 1) not in body
        edge_br = (x + 1, y) not in body or (x, y + 1) not in body
        px[x, y] = shade(base, 1.3) if edge_tl and not edge_br else shade(base, 0.7) if edge_br and not edge_tl else shade(base, 1.0)
    return img


def main():
    out_dir = os.path.join(PACK, "textures", "item", "keys")
    os.makedirs(out_dir, exist_ok=True)
    lines = [
        "# FemMobs instance keys: one per instance type and difficulty. Generated by FemMobs tools/keys/make_keys.py;",
        "# FemMobs gives and recognises them through key.femitems-id in instances.yml (femmobs:<type>_key_<difficulty>).",
        "categories:",
        "  Instance Keys:",
        '    color: "#c084fc"',
        "    pane: purple",
        '    description: ["Open arenas, dungeons and mazes", "Right-click to start"]',
        "",
        "items:",
    ]
    sheet = Image.new("RGBA", (len(DIFFICULTIES) * 18 + 2, len(TYPES) * 18 + 2), (30, 30, 34, 255))
    for row, (type_key, (name, metal, accent, (c1, c2))) in enumerate(TYPES.items()):
        for col, (level, (label, gem, teeth)) in enumerate(DIFFICULTIES.items()):
            img = key_texture(BOWS[type_key], metal, accent, gem, teeth, type_key in CROSSGUARD)
            img.save(os.path.join(out_dir, f"{type_key}_{level}.png"))
            sheet.alpha_composite(img, (2 + col * 18, 2 + row * 18))
            item = f"{type_key}_key_{level}"
            lines += [
                f"  {item}:",
                f'    name: "<!italic><gradient:{c1}:{c2}>{name} Key</gradient> <dark_gray>(</dark_gray>{label}<dark_gray>)</dark_gray>"',
                "    lore:",
                f'      - "<!italic><gray>Right-click to open <white>{name}</white> at {label}<gray>.</gray>"',
                '      - "<!italic><dark_gray>Nearby players can join you. Used up when the run starts.</dark_gray>"',
                "    material: PAPER",
                f"    texture: item/keys/{type_key}_{level}",
                "    max-stack-size: 16",
                "    glow: true",
                "    category: Instance Keys",
                "    player-menu: false",  # staff only (/femitems gui) for now; drop this line to show keys in /items
            ]
    with open(os.path.join(PACK, "keys.yml"), "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines) + "\n")
    if len(sys.argv) > 1:
        sheet.resize((sheet.width * 8, sheet.height * 8), Image.NEAREST).save(sys.argv[1])
    print(f"{len(TYPES) * len(DIFFICULTIES)} keys written to {PACK}")


if __name__ == "__main__":
    main()
