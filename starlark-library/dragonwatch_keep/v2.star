# Dragonwatch Keep v2: a terrain-following cliff fortress and its reusable parts.
#
# Exports (none set ground_level; `depth` is the local y of the part's walking plane):
#   DragonwatchKeep  whole fortress            DragonPlatform  landing disc, causeway, claws (extends +X)
#   GreatKeep        furnished keep, door +Z   RoundTower      ladder tower, door +Z
#   CurtainWall      walkable wall along +X, merlons +Z        BarracksHall  bunkhouse, door -Z
#
# Parts taking `ground` expect the grid under their own footprint (see ground_window),
# relative to their walking plane. Without it, foundations fill the full `depth`.
# paint_* helpers draw on one shared canvas, where later writes win.

X0, Y0, Z0 = 3778, 50, 728
H, L = 102, 72
LO, UP = 96, 102
TRIM = "polished_deepslate"
ROOF = "minecraft:dark_prismarine"

def disc(r):
    return [(x, z) for x in range(-r, r + 1) for z in range(-r, r + 1) if x * x + z * z <= r * r + r]

def ring(r):
    q = (r - 1) * (r - 1) + r - 1
    return [c for c in disc(r) if c[0] * c[0] + c[1] * c[1] > q]

def noise(x, y, z):
    a = x * 374761 + y * 668265 + z * 224737 + x * z * 31 + y * z * 17
    return ((a % 10007) * (a % 7919 + 13) // 7) % 100

def brick(x, y, z):
    n = noise(x, y, z)
    if y < 84 + n // 12 and y > 49:
        return "stone" if n < 35 else "cobblestone" if n < 60 else "andesite" if n < 80 else "mossy_cobblestone"
    if y < 95 and y > 49:
        return "stone_bricks" if n < 45 else "cobblestone" if n < 62 else "mossy_stone_bricks" if n < 80 else "andesite"
    return "stone_bricks" if n < 74 else "cracked_stone_bricks" if n < 84 else "andesite" if n < 93 else "mossy_stone_bricks"

def dark(x, y, z):
    n = noise(x, y, z)
    return "deepslate_bricks" if n < 60 else "deepslate_tiles" if n < 85 else "cracked_deepslate_bricks"

def pave(x, y, z):
    n = noise(x, y, z)
    return "stone_bricks" if n < 45 else "cobblestone" if n < 65 else "andesite" if n < 85 else "gravel" if n < 92 else "mossy_cobblestone"

# --- canvas ---
def ground_fn(ground, x0, z0, plane, default):
    def g(x, z):
        i, k = x - x0, z - z0
        if ground == None or i < 0 or k < 0 or i >= len(ground) or k >= len(ground[0]) or ground[i][k] == None:
            return default
        return plane + ground[i][k]
    return g

def canvas(g, y0):
    return {"C": {}, "base": {}, "g": g, "y0": y0}

def put(k, x, y, z, b):
    C = k["C"]
    if (x, z) not in C:
        C[(x, z)] = {}
    C[(x, z)][y] = b

def get(k, x, y, z):
    return k["C"].get((x, z), {}).get(y, None)

def box(k, x1, y1, z1, x2, y2, z2, b):
    for x in range(x1, x2 + 1):
        for z in range(z1, z2 + 1):
            for y in range(y1, y2 + 1):
                put(k, x, y, z, b(x, y, z) if type(b) == "function" else b)

def found(k, x, z, fl, top):
    for y in range(max(k["y0"], min(k["g"](x, z) - 1, fl - 2)), top + 1):
        put(k, x, y, z, brick(x, y, z))
    k["base"][(x, z)] = fl

def parse(spec):
    parts = spec.split("|")
    st = {}
    if len(parts) > 1:
        for kv in parts[1].split(","):
            a = kv.split("=")
            st[a[0]] = a[1]
    return block("minecraft:" + parts[0], st)

def emit(k, x0, y0, z0, w, h, l):
    ops = []
    cache = {}
    C = k["C"]
    for p in C:
        x, z = p[0] - x0, p[1] - z0
        if x < 0 or z < 0 or x >= w or z >= l:
            continue
        col = C[p]
        prev, start, last = None, 0, 0
        for y in sorted([v for v in col.keys() if v >= y0 and v < y0 + h]) + [9999]:
            b = col.get(y, None)
            if prev != None and (b != prev or y != last + 1):
                lo, hi = [x, start - y0, z], [x + 1, last + 1 - y0, z + 1]
                if prev == "air":
                    ops.append(carve_region(lo, hi))
                else:
                    if prev not in cache:
                        cache[prev] = parse(prev)
                    ops.append(fill_region(lo, hi, cache[prev]))
                prev = None
            if b != None and prev == None:
                prev, start = b, y
            last = y
    return group(ops)

def short(b):
    return b.replace("minecraft:", "")

# --- painters ---
def paint_cone(k, x, z, r, y, roof):
    for j in range(0, r + 1):
        for c in disc(r - j) if r - j > 0 else [(0, 0)]:
            for e in (0, 1):
                put(k, x + c[0], y + 2 * j + e, z + c[1], "deepslate_tiles" if j == 0 and e == 0 else roof)
    put(k, x, y + 2 * r + 2, z, TRIM)
    put(k, x, y + 2 * r + 3, z, "lantern")

def paint_platform(k, sx, cz, fl, R, neck, drop, claws):
    cx = sx + R + neck
    end = cx + R - 4
    low = k["g"]
    for x in range(sx, end + 1):
        t = (end - x) / float(end - sx)
        bot = round(fl - 3 - drop * t * t)
        for z in range(cz - 2, cz + 3):
            edge = 1 if abs(z - cz) == 2 else 0
            for y in range(max(bot + edge, low(x, z) - 2, k["y0"]), fl - 2):
                put(k, x, y, z, brick(x, y, z) if y > bot + 2 else dark(x, y, z))
        bend = cx - R + 4
        for s in (-1, 1):
            for d in (R - 7, R - 6, R - 5):
                z = cz + s * d
                top = fl - 3 if x >= bend else fl - 3 - round((bend - x) * 1.3)
                bb = bot if x < bend else bot + (x - bend)
                if x < bend or (x < cx + R - 6 and (x - cx) * (x - cx) + d * d <= R * R):
                    for y in range(max(bb, low(x, z) - 2, k["y0"]), top + 1):
                        put(k, x, y, z, brick(x, y, z) if y > bb + 1 else dark(x, y, z))
    for rr, dy in ((R, 1), (R, 2), (R - 1, 3), (R - 3, 4), (R - 6, 5), (R - 10, 6)):
        for c in disc(rr):
            put(k, cx + c[0], fl - dy, cz + c[1], dark(c[0] + 50, fl - dy, c[1] + 50))
    for x in range(sx + 1, cx - R + 2):
        for z in range(cz - 4, cz + 5):
            put(k, x, fl - 2, z, dark(x, fl - 2, z))
            put(k, x, fl - 1, z, pave(x, fl - 1, z) if abs(z - cz) > 1 else "polished_blackstone_bricks")
            if abs(z - cz) in (2, 3):
                put(k, x, fl - 3, z, dark(x, fl - 3, z))
        for z in (cz - 4, cz + 4):
            put(k, x, fl, z, dark(x, fl, z))
            if x % 4 == 0:
                put(k, x, fl + 1, z, TRIM)
                put(k, x, fl + 2, z, "soul_lantern")
    for c in disc(R):
        dx, dz = c
        q = dx * dx + dz * dz
        s = q * 256 // (R * R)
        ax, az = abs(dx), abs(dz)
        if q <= 2:
            m = "crying_obsidian"
        elif q <= 12:
            m = "polished_blackstone"
        elif q <= 20:
            m = "gilded_blackstone"
        elif s > 132 and s <= 156:
            m = "polished_blackstone" if (dx + dz) % 4 else "sea_lantern"
        elif s > 182:
            m = TRIM
        elif s < 132 and (ax == az or dx == 0 or dz == 0):
            m = "polished_blackstone_bricks"
        elif s < 60 and (abs(ax - az) == 1 or ax == 1 or az == 1):
            m = "polished_blackstone_bricks"
        else:
            m = "deepslate_tiles" if noise(dx + 40, 1, dz + 40) < 70 else "polished_andesite"
        put(k, cx + dx, fl - 1, cz + dz, m)
    for c in ring(R):
        dx, dz = c
        if (dx > R - 6 and abs(dz) <= R - 5) or (dx < 0 and abs(dz) <= 4):
            continue
        put(k, cx + dx, fl, cz + dz, dark(dx + 50, fl, dz + 50))
        if (dx + dz) % 3 == 0:
            put(k, cx + dx, fl + 1, cz + dz, TRIM)
    angles = (50, 93, 136, -50, -93, -136) if claws else ()
    for deg in angles:
        ca, sa = cos(deg * PI / 180), sin(deg * PI / 180)
        for h in range(-7, 14):
            r = R - 3 + 5 * cos(h * PI / 26)
            px, pz = cx + round(r * ca), cz + round(r * sa)
            cells = [(0, 0)]
            if h < 9:
                cells = cells + [(1, 0), (-1, 0), (0, 1), (0, -1)]
            elif h < 12:
                cells = cells + [(1, 0), (0, 1)]
            for c in cells:
                put(k, px + c[0], fl - 1 + h, pz + c[1], "polished_blackstone" if h > 8 else ("blackstone" if noise(px + c[0], h + 20, pz + c[1]) < 60 else "polished_blackstone_bricks"))
        tx, tz = cx + round((R - 4.4) * ca), cz + round((R - 4.4) * sa)
        ux, uz = cx + round((R - 3.6) * ca), cz + round((R - 3.6) * sa)
        for p in ((ux, uz), (tx, uz), (tx, tz)):
            put(k, p[0], fl + 12, p[1], "polished_blackstone")
        put(k, tx, fl + 11, tz, "chain|axis=y")
        put(k, tx, fl + 10, tz, "soul_lantern|hanging=true")
    for z in (cz - 3, cz + 3):
        put(k, sx + 2, fl, z, "polished_blackstone")
        put(k, sx + 2, fl + 1, z, "chiseled_polished_blackstone")
        put(k, sx + 2, fl + 2, z, "dragon_head|rotation=4")

# (ox, oz) points to the outer side, where the merlons stand.
def paint_wall(k, x1, z1, x2, z2, fl, walk, ox, oz):
    for x in range(x1, x2 + 1):
        for z in range(z1, z2 + 1):
            i = x + z
            for d in (-1, 0, 1):
                wx, wz = (x + d, z) if ox else (x, z + d)
                found(k, wx, wz, fl, walk - 1)
                if d == ox + oz:
                    put(k, wx, walk - 1, wz, TRIM)
                    put(k, wx, walk, wz, brick(wx, walk, wz))
                    if i % 4 < 2:
                        put(k, wx, walk + 1, wz, brick(wx, walk + 1, wz))
                    elif i % 12 == 2:
                        put(k, wx, walk + 1, wz, "lantern")

def paint_tower(k, x, z, r, fl, walk, top, coned, lad, door, roof):
    for c in disc(r):
        found(k, x + c[0], z + c[1], fl, fl - 1)
        for y in range(fl, top):
            put(k, x + c[0], y, z + c[1], "air")
        for y in (walk - 1, top - 1):
            put(k, x + c[0], y, z + c[1], "spruce_planks")
    for c in ring(r):
        for y in range(fl, top):
            put(k, x + c[0], y, z + c[1], brick(x + c[0], y, z + c[1]))
    for c in ring(r + 1):
        put(k, x + c[0], top - 1, z + c[1], TRIM)
        if not coned:
            put(k, x + c[0], top, z + c[1], brick(x + c[0], top, z + c[1]))
            if (c[0] + c[1]) % 3 != 0:
                put(k, x + c[0], top + 1, z + c[1], brick(x + c[0], top + 1, z + c[1]))
    for v in ((1, 0), (-1, 0), (0, 1), (0, -1)):
        if v != lad:
            for y in (walk + 3, walk + 4):
                if y < top - 1:
                    put(k, x + v[0] * r, y, z + v[1] * r, "air")
    put(k, x, walk - 2, z, "lantern|hanging=true")
    put(k, x, top - 2, z, "lantern|hanging=true")
    if coned:
        paint_cone(k, x, z, r + 1, top, roof)
    if lad:
        f = {(1, 0): "west", (-1, 0): "east"}[lad]
        for y in range(fl, walk if coned else top):
            put(k, x + lad[0] * (r - 1), y, z, "ladder|facing=" + f)
    for d in door:
        for y in (fl, fl + 1):
            put(k, x + d[0], y, z + d[1], "air")

def glass(k, x, z, y, dx, dz):
    for yy in range(y, y + 3):
        put(k, x, yy, z, "air")
        put(k, x + dx, yy, z + dz, "light_blue_stained_glass")

def flight(k, x0, d, y, zs):
    for i in range(0, 6):
        for z in zs:
            for h in range(1, 4):
                if get(k, x0 + d * i, y + i + h, z) != "air":
                    put(k, x0 + d * i, y + i + h, z, "air")
            put(k, x0 + d * i, y + i, z, "stone_brick_stairs|half=bottom,shape=straight,facing=" + ("east" if d > 0 else "west"))

def paint_keep(k, roof):
    for x in range(3816, 3835):
        for z in range(742, 756):
            found(k, x, z, UP, UP - 2)
            shell = x < 3818 or x > 3832 or z < 744 or z > 753
            outer = x in (3816, 3834) or z in (742, 755)
            for y in range(UP, 119):
                put(k, x, y, z, brick(x, y, z) if shell else "air")
            for y in (101, 107, 113, 119):
                put(k, x, y, z, TRIM if outer else "dark_oak_planks" if y < 119 else "stone_bricks")
            if outer:
                put(k, x, 120, z, brick(x, 120, z))
                if (x + z) % 4 < 2:
                    put(k, x, 121, z, brick(x, 121, z))
    for x in range(3819, 3832):
        for z in range(743, 753):
            e = x in (3819, 3831) or z in (743, 752)
            for y in range(120, 131):
                put(k, x, y, z, brick(x, y, z) if e else "air")
            for y in (125, 131):
                put(k, x, y, z, TRIM if e else "dark_oak_planks")
    for j in range(0, 6):
        for y in (132 + 2 * j, 133 + 2 * j):
            for x in range(3818 + j, 3833 - j):
                for z in range(742 + j, 754 - j):
                    put(k, x, y, z, "deepslate_tiles" if y == 132 else roof)
    for x in (3823, 3827):
        box(k, x, 144, 747, x, 145, 748, TRIM)
        put(k, x, 146, 747, "soul_lantern")
    for x in (3816, 3834):
        for z in (742, 755):
            for c in disc(3):
                found(k, x + c[0], z + c[1], UP, 126)
            for y in (107, 119, 126):
                for c in ring(3):
                    put(k, x + c[0], y, z + c[1], TRIM)
            paint_cone(k, x, z, 4, 127, roof)
    for f in (102, 108, 114):
        for x in (3821, 3829):
            glass(k, x, 755, f + 2, 0, -1)
            glass(k, x, 742, f + 2, 0, 1)
        if f > 102:
            glass(k, 3825, 755, f + 2, 0, -1)
        for z in (747, 750):
            glass(k, 3816, z, f + 2, 1, 0)
            glass(k, 3834, z, f + 2, -1, 0)
    for f in (121, 127):
        for y in (f + 1, f + 2):
            for x in (3822, 3825, 3828):
                if not (f == 121 and x == 3825):
                    put(k, x, y, 752, "light_blue_stained_glass")
                put(k, x, y, 743, "light_blue_stained_glass")
            for x in (3819, 3831):
                put(k, x, y, 748, "light_blue_stained_glass")
    flight(k, 3820, 1, 102, (744, 745))
    flight(k, 3830, -1, 108, (744, 745))
    flight(k, 3820, 1, 114, (744, 745))
    flight(k, 3829, -1, 120, (744, 745))
    box(k, 3825, 120, 752, 3825, 121, 752, "air")
    box(k, 3824, 102, 754, 3826, 105, 755, "air")
    for x in (3823, 3827):
        box(k, x, 102, 755, x, 106, 755, TRIM)
        put(k, x, 109, 756, "red_wall_banner|facing=south")
    box(k, 3824, 106, 755, 3826, 106, 755, TRIM)
    # furniture
    for cy in (106, 112, 118, 124, 130):
        for x in (3822, 3828):
            put(k, x, cy, 748, "lantern|hanging=true")
    box(k, 3819, 102, 748, 3831, 102, 749, "red_carpet")
    box(k, 3824, 102, 750, 3826, 102, 753, "red_carpet")
    box(k, 3832, 102, 747, 3832, 102, 750, "polished_blackstone")
    box(k, 3832, 103, 748, 3832, 103, 749, "polished_blackstone_stairs|half=bottom,shape=straight,facing=east")
    for x in (3822, 3823, 3827, 3828):
        box(k, x, 108, 753, x, 110, 753, "bookshelf")
    put(k, 3825, 108, 750, "enchanting_table")
    for x in range(3822, 3829, 2):
        put(k, x, 114, 753, "chest|facing=north,type=single")
    put(k, 3823, 126, 750, "red_bed|part=head,facing=south")
    put(k, 3823, 126, 749, "red_bed|part=foot,facing=south")
    put(k, 3826, 126, 751, "cartography_table")
    put(k, 3827, 126, 751, "lectern|facing=north")

def paint_barracks(k):
    for x in range(3808, 3825):
        for z in range(782, 789):
            e = x in (3808, 3824) or z in (782, 788)
            put(k, x, 95, z, "spruce_planks")
            for y in range(96, 100):
                corner = e and (x - 3808) % 4 == 0
                put(k, x, y, z, "spruce_log|axis=y" if corner else ("cobblestone" if y == 96 else "white_terracotta") if e else "air")
            top = 100 + min(z - 781, 789 - z)
            for y in range(100, top):
                put(k, x, y, z, "white_terracotta" if x in (3808, 3824) else "air")
            put(k, x, top, z, "deepslate_tiles")
        put(k, x, 100, 781, "deepslate_tiles")
    for x in (3810, 3814, 3818, 3822):
        put(k, x, 98, 782, "glass")
    put(k, 3817, 96, 782, "spruce_door|half=lower,facing=south,hinge=left,open=false")
    put(k, 3817, 97, 782, "spruce_door|half=upper,facing=south,hinge=left,open=false")
    for x in (3810, 3813, 3816, 3819, 3822):
        put(k, x, 96, 787, "red_bed|part=head,facing=south")
        put(k, x, 96, 786, "red_bed|part=foot,facing=south")
        put(k, x + 1, 96, 787, "barrel|facing=up")
    for x in (3812, 3820):
        put(k, x, 103, 785, "lantern|hanging=true")

# --- exported parts ---
def DragonPlatform(radius=16, neck=10, drop=41, claws=True, ground=None):
    """Landing disc on a causeway. x=0 is the cliff face; it extends +X. Walking plane: y = drop + 4."""
    if radius < 12 or radius > 24 or neck < 4 or drop < 10:
        fail("DragonPlatform needs radius 12-24, neck >= 4, drop >= 10")
    fl, cz = drop + 4, radius + 3
    size = [2 * radius + neck + 4, fl + 14, 2 * cz + 1]
    k = canvas(ground_fn(ground, 0, 0, fl, 0), 0)
    paint_platform(k, 0, cz, fl, radius, neck, drop, claws)
    return component(name="DragonPlatform", props={"radius": radius}, min_size=size, body=emit(k, 0, 0, 0, size[0], size[1], size[2]))

def RoundTower(radius=4, height=14, deck=7, depth=2, coned=True, roof=ROOF, walk_openings=(), ground=None):
    """Ladder tower. `deck` is the wall-walk floor above the entrance; walk_openings: "east", "north", "south"."""
    if radius < 3 or deck < 5 or height < deck + 5 or depth < 1:
        fail("RoundTower needs radius >= 3, deck >= 5, height >= deck + 5, depth >= 1")
    c, walk, top = radius + 1, depth + deck, depth + height
    n = 2 * radius + 3
    h = top + 2 * radius + 6 if coned else top + 2
    k = canvas(ground_fn(ground, 0, 0, depth, 1), 0)
    paint_tower(k, c, c, radius, depth, walk, top, coned, (-1, 0), [(0, radius)], short(roof))
    for side in walk_openings:
        v = {"east": (1, 0), "north": (0, -1), "south": (0, 1)}[side]
        for y in (walk, walk + 1):
            put(k, c + v[0] * radius, y, c + v[1] * radius, "air")
    return component(name="RoundTower", props={"radius": radius, "height": height}, min_size=[n, h, n], body=emit(k, 0, 0, 0, n, h, n))

def CurtainWall(length=16, height=7, depth=2, ground=None):
    """Three-thick wall with a two-wide walk at y = depth + height; merlons on +Z."""
    if length < 3 or height < 3 or depth < 1:
        fail("CurtainWall needs length >= 3, height >= 3, depth >= 1")
    h = depth + height + 2
    k = canvas(ground_fn(ground, 0, 0, depth, 1), 0)
    paint_wall(k, 0, 1, length - 1, 1, depth, depth + height, 0, 1)
    return component(name="CurtainWall", props={"length": length}, min_size=[length, h, 3], body=emit(k, 0, 0, 0, length, h, 3))

def GreatKeep(depth=2, roof=ROOF, ground=None):
    """Five-storey furnished keep with corner turrets; entrance on +Z. Fixed plan, 27 x 22."""
    if depth < 2:
        fail("GreatKeep needs depth >= 2")
    y0 = UP - depth
    k = canvas(ground_fn(ground, 3812, 738, UP, y0 + 1), y0)
    paint_keep(k, short(roof))
    return component(name="GreatKeep", props={"depth": depth}, min_size=[27, 45 + depth, 22], body=emit(k, 3812, y0, 738, 27, 45 + depth, 22))

def BarracksHall():
    """Bunkhouse for five; door on -Z, floor at y=0, walking plane y=1."""
    k = canvas(ground_fn(None, 0, 0, LO, LO), 95)
    paint_barracks(k)
    return component(name="BarracksHall", props={}, min_size=[17, 10, 8], body=emit(k, 3808, 95, 781, 17, 10, 8))

def fortress_size(platform_radius):
    return [78 + 2 * platform_radius, H, L]

def DragonwatchKeep(ground=None, roof=ROOF, platform_radius=16, claws=True):
    """The whole fortress. Lower-ward walking plane: y = 46."""
    if platform_radius < 12 or platform_radius > 24:
        fail("platform_radius must be 12-24")
    roof = short(roof)
    k = canvas(ground_fn(ground, X0, Z0, LO, LO), Y0)
    g = k["g"]

    def terrace(x1, z1, x2, z2, fl, street):
        for x in range(x1, x2 + 1):
            for z in range(z1, z2 + 1):
                for y in range(max(Y0, min(g(x, z) - 1, fl - 2)), fl - 1):
                    put(k, x, y, z, "stone" if y < fl - 3 else "dirt")
                put(k, x, fl - 1, z, pave(x, fl, z) if street(x, z) else ("grass_block" if noise(x, 3, z) < 82 else "coarse_dirt"))
                for y in range(fl, 119):
                    put(k, x, y, z, "air")
                k["base"][(x, z)] = fl

    terrace(3795, 762, 3835, 791, LO, lambda x, z: 774 <= z and z <= 778 and x < 3829 or 3820 <= x and x <= 3830 and z < 779 or 3814 <= x and x <= 3818 and z > 776 and z < 782)
    terrace(3807, 737, 3842, 768, UP, lambda x, z: z > 755 or x > 3836)
    paint_platform(k, 3842, 758, UP, platform_radius, 10, 41, claws)

    for w in (
        (3796, 763, 3806, 763, LO, 103, 0, -1),
        (3796, 763, 3796, 790, LO, 103, -1, 0),
        (3796, 790, 3834, 790, LO, 103, 0, 1),
        (3834, 769, 3834, 790, LO, 103, 1, 0),
        (3808, 738, 3841, 738, UP, 108, 0, -1),
        (3808, 738, 3808, 767, UP, 108, -1, 0),
        (3808, 767, 3841, 767, UP, 108, 0, 1),
        (3841, 738, 3841, 767, UP, 108, 1, 0),
    ):
        paint_wall(k, w[0], w[1], w[2], w[3], w[4], w[5], w[6], w[7])
    for t in (
        (3796, 763, 4, LO, 103, 110, True, (-1, 0), [(2, 3), (2, 4)]),
        (3796, 790, 4, LO, 103, 110, True, (-1, 0), [(2, -3), (2, -4)]),
        (3834, 790, 5, LO, 103, 115, True, (1, 0), [(-2, -4), (-2, -5)]),
        (3796, 770, 3, LO, 103, 109, False, None, []),
        (3796, 782, 3, LO, 103, 109, False, None, []),
        (3808, 767, 4, UP, 108, 116, True, (-1, 0), [(2, -3), (2, -4)]),
        (3808, 738, 4, UP, 108, 115, True, (-1, 0), [(2, 3), (2, 4)]),
        (3841, 738, 4, UP, 108, 115, True, (1, 0), [(-2, 3), (-2, 4)]),
        (3841, 749, 4, UP, 108, 115, False, (1, 0), [(-4, 0)]),
        (3841, 767, 4, UP, 108, 115, False, (1, 0), [(-2, -3), (-2, -4)]),
    ):
        paint_tower(k, t[0], t[1], t[2], t[3], t[4], t[5], t[6], t[7], t[8], roof)
    paint_keep(k, roof)

    # gates and grand stair
    for x in range(3795, 3798):
        box(k, x, 96, 774, x, 100, 778, "air")
        put(k, x, 100, 774, TRIM)
        put(k, x, 100, 778, TRIM)
        box(k, x, 95, 774, x, 95, 778, pave)
    for z in (773, 779):
        box(k, 3794, 96, z, 3798, 104, z, dark)
        put(k, 3794, 105, z, "lantern")
    for z in range(774, 779):
        put(k, 3796, 101, z, dark(3796, 101, z))
        put(k, 3794, 102, z, TRIM)
    for x in range(3840, 3843):
        box(k, x, 102, 755, x, 106, 761, "air")
        for z in (755, 761):
            put(k, x, 106, z, TRIM)
    for z in range(766, 769):
        box(k, 3822, 102, z, 3828, 106, z, "air")
        for x in (3822, 3828):
            put(k, x, 106, z, TRIM)
        box(k, 3822, 101, z, 3828, 101, z, pave)
    for i in range(0, 6):
        z = 769 + i
        for x in range(3822, 3829):
            box(k, x, 95, z, x, 100 - i, z, brick)
            put(k, x, 101 - i, z, "stone_brick_stairs|half=bottom,shape=straight,facing=north")
        for x in (3821, 3829):
            box(k, x, 95, z, x, 102 - i, z, dark)
    for x in (3821, 3829):
        box(k, x, 96, 775, x, 98, 775, TRIM)
        put(k, x, 99, 775, "lantern")

    # wall-walk doorways through towers
    for w in (
        (3796, 763, 3803, 763, 103),
        (3796, 763, 3796, 790, 103),
        (3796, 790, 3834, 790, 103),
        (3834, 769, 3834, 790, 103),
        (3808, 738, 3841, 738, 108),
        (3808, 738, 3808, 767, 108),
        (3808, 767, 3841, 767, 108),
        (3841, 738, 3841, 767, 108),
    ):
        for x in range(w[0], w[2] + 1):
            for z in range(w[1], w[3] + 1):
                if "ladder" not in (get(k, x, w[4] - 1, z) or ""):
                    put(k, x, w[4], z, "air")
                    put(k, x, w[4] + 1, z, "air")

    paint_barracks(k)

    # smithy, well, yard
    for z in (766, 770):
        box(k, 3800, 96, z, 3800, 98, z, "spruce_log|axis=y")
    for x in range(3800, 3804):
        for z in range(766, 771):
            put(k, x, 99, z, "deepslate_tiles")
            put(k, x, 95, z, "cobblestone")
    put(k, 3803, 96, 766, "blast_furnace|facing=south")
    put(k, 3802, 96, 766, "smithing_table")
    put(k, 3801, 96, 768, "anvil|facing=north")
    put(k, 3802, 98, 768, "lantern|hanging=true")
    for x in range(3814, 3817):
        for z in range(770, 773):
            put(k, x, 95, z, "cobblestone")
            put(k, x, 96, z, "water" if (x, z) == (3815, 771) else "mossy_stone_bricks")
            put(k, x, 99, z, "deepslate_tiles")
    for x in (3814, 3816):
        for z in (770, 772):
            box(k, x, 97, z, x, 98, z, "spruce_log|axis=y")
    for p in ((3831, 96, 772), (3832, 96, 772), (3832, 96, 773), (3832, 97, 772), (3831, 96, 780), (3832, 96, 781)):
        put(k, p[0], p[1], p[2], "hay_block|axis=y")
    for p in ((3806, 775), (3812, 779), (3820, 779), (3829, 779)):
        box(k, p[0], 96, p[1], p[0], 97, p[1], TRIM)
        put(k, p[0], 98, p[1], "lantern")
    for p in ((3814, 760), (3820, 763), (3830, 763), (3837, 763), (3820, 758), (3830, 759)):
        box(k, p[0], 102, p[1], p[0], 103, p[1], TRIM)
        put(k, p[0], 104, p[1], "lantern")

    # battered rock skirt blending walls into the slope
    front = k["base"]
    seen = dict(front)
    for d in range(1, 5):
        nxt = {}
        for p in front:
            for v in ((1, 0), (-1, 0), (0, 1), (0, -1)):
                q = (p[0] + v[0], p[1] + v[1])
                if q not in seen and q not in nxt:
                    nxt[q] = front[p]
        for q in nxt:
            seen[q] = nxt[q]
            x, z = q
            if x < 3795 and 771 < z and z < 781:
                continue
            gy = g(x, z)
            top = nxt[q] - 1 - 4 * d - noise(x, 7, z) // 30
            if gy < top:
                for y in range(max(Y0, gy - 1), top + 1):
                    if get(k, x, y, z) == None:
                        n = noise(x, y, z)
                        put(k, x, y, z, "stone" if n < 45 else "andesite" if n < 65 else "cobblestone" if n < 82 else "mossy_cobblestone")
        front = nxt

    # road on the natural ground to the west gate
    for x in range(3780, 3795):
        for z in range(775, 778):
            y = g(x, z) - 1
            put(k, x, y, z, pave(x, 5, z))
            for h in (1, 2, 3):
                if get(k, x, y + h, z) == None:
                    put(k, x, y + h, z, "air")

    size = fortress_size(platform_radius)
    return component(name="DragonwatchKeep", props={"platform_radius": platform_radius}, min_size=size, body=emit(k, X0, Y0, Z0, size[0], size[1], size[2]))

# --- entries ---
def build(ground=None, roof=ROOF, platform_radius=16, claws=True):
    return component(
        name="DragonwatchKeepSite",
        props={},
        min_size=fortress_size(platform_radius),
        metadata={"ground_level": LO - Y0},
        body=DragonwatchKeep(ground, roof, platform_radius, claws),
    )

# One of each part on a shared walking plane at y=45.
def parts_demo(roof=ROOF):
    return component(name="DragonwatchParts", props={}, min_size=[110, 92, 42], metadata={"ground_level": 45}, body=group([
        at([0, 0, 0], DragonPlatform()),
        at([50, 43, 0], GreatKeep(roof=roof)),
        at([80, 43, 0], RoundTower(roof=roof, walk_openings=("east", "north"))),
        at([95, 43, 0], RoundTower(radius=5, height=18, coned=False)),
        at([50, 43, 28], CurtainWall(length=20)),
        at([74, 43, 22], CurtainWall(length=12, height=9), rotation=90),
        at([84, 44, 28], BarracksHall(), rotation=180),
    ]))
