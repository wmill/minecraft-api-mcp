X0, Y0, Z0 = 3778, 50, 728
W, H, L = 110, 102, 72
LO, UP = 96, 102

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
    if y < 84 + n // 12:
        return "stone" if n < 35 else "cobblestone" if n < 60 else "andesite" if n < 80 else "mossy_cobblestone"
    if y < 95:
        return "stone_bricks" if n < 45 else "cobblestone" if n < 62 else "mossy_stone_bricks" if n < 80 else "andesite"
    return "stone_bricks" if n < 74 else "cracked_stone_bricks" if n < 84 else "andesite" if n < 93 else "mossy_stone_bricks"

def dark(x, y, z):
    n = noise(x, y, z)
    return "deepslate_bricks" if n < 60 else "deepslate_tiles" if n < 85 else "cracked_deepslate_bricks"

def pave(x, y, z):
    n = noise(x, y, z)
    return "stone_bricks" if n < 45 else "cobblestone" if n < 65 else "andesite" if n < 85 else "gravel" if n < 92 else "mossy_cobblestone"

def build(ground=None):
    C = {}
    base = {}
    TRIM = "polished_deepslate"
    ROOF = "dark_prismarine"

    def g(x, z):
        i, k = x - X0, z - Z0
        if ground == None or i < 0 or k < 0 or i >= len(ground) or k >= len(ground[0]) or ground[i][k] == None:
            return LO
        return LO + ground[i][k]

    def put(x, y, z, b):
        if (x, z) not in C:
            C[(x, z)] = {}
        C[(x, z)][y] = b

    def get(x, y, z):
        return C.get((x, z), {}).get(y, None)

    def box(x1, y1, z1, x2, y2, z2, b):
        for x in range(x1, x2 + 1):
            for z in range(z1, z2 + 1):
                for y in range(y1, y2 + 1):
                    put(x, y, z, b(x, y, z) if type(b) == "function" else b)

    def found(x, z, fl, top, m=brick):
        for y in range(max(Y0, min(g(x, z) - 1, fl - 2)), top + 1):
            put(x, y, z, m(x, y, z))
        base[(x, z)] = fl

    # 1. terraces
    def terrace(x1, z1, x2, z2, fl, street):
        for x in range(x1, x2 + 1):
            for z in range(z1, z2 + 1):
                for y in range(max(Y0, min(g(x, z) - 1, fl - 2)), fl - 1):
                    put(x, y, z, "stone" if y < fl - 3 else "dirt")
                put(x, fl - 1, z, pave(x, fl, z) if street(x, z) else ("grass_block" if noise(x, 3, z) < 82 else "coarse_dirt"))
                for y in range(fl, 119):
                    put(x, y, z, "air")
                base[(x, z)] = fl

    terrace(3795, 762, 3835, 791, LO, lambda x, z: 774 <= z and z <= 778 and x < 3829 or 3820 <= x and x <= 3830 and z < 779 or 3814 <= x and x <= 3818 and z > 776 and z < 782)
    terrace(3807, 737, 3842, 768, UP, lambda x, z: z > 755 or x > 3836)

    # 2. dragon platform
    cx, cz, R = 3868, 758, 16
    for x in range(3842, 3881):
        t = (3880 - x) / 38.0
        bot = round(99 - 41 * t * t)
        for z in range(756, 761):
            edge = 1 if z in (756, 760) else 0
            for y in range(max(bot + edge, g(x, z) - 2, Y0), 100):
                put(x, y, z, brick(x, y, z) if y > bot + 2 else dark(x, y, z))
        for s in (-1, 1):
            for d in (9, 10, 11):
                z = cz + s * d
                top = 99 if x >= 3856 else 99 - round((3856 - x) * 1.3)
                bb = round(99 - 41 * t * t) if x < 3856 else round(99 - 41 * t * t) + (x - 3856)
                if x < 3878 and (x - cx) * (x - cx) + d * d <= R * R or x < 3856:
                    for y in range(max(bb, g(x, z) - 2, Y0), top + 1):
                        put(x, y, z, brick(x, y, z) if y > bb + 1 else dark(x, y, z))
    for rr, y in ((16, 101), (16, 100), (15, 99), (13, 98), (10, 97), (6, 96)):
        for c in disc(rr):
            put(cx + c[0], y, cz + c[1], dark(c[0] + 50, y, c[1] + 50))
    for x in range(3843, 3854):
        for z in range(754, 763):
            put(x, 100, z, dark(x, 100, z))
            put(x, 101, z, pave(x, 101, z) if abs(z - cz) > 1 else "polished_blackstone_bricks")
            if z in (755, 756, 760, 761):
                put(x, 99, z, dark(x, 99, z))
        for z in (754, 762):
            put(x, 102, z, dark(x, 102, z))
            if x % 4 == 0:
                put(x, 103, z, TRIM)
                put(x, 104, z, "soul_lantern")
    for c in disc(R):
        dx, dz = c
        q = dx * dx + dz * dz
        m = None
        if q <= 2:
            m = "crying_obsidian"
        elif q <= 12:
            m = "polished_blackstone"
        elif q <= 20:
            m = "gilded_blackstone"
        elif q > 132 and q <= 156:
            m = "polished_blackstone" if (dx + dz) % 4 else "sea_lantern"
        elif q > 182:
            m = "polished_deepslate"
        elif q < 132 and (abs(dx) == abs(dz) or dx == 0 or dz == 0):
            m = "polished_blackstone_bricks"
        elif q < 132 and (abs(abs(dx) - abs(dz)) == 1 or abs(dx) == 1 or abs(dz) == 1) and q < 60:
            m = "polished_blackstone_bricks"
        else:
            m = "deepslate_tiles" if noise(dx + 40, 1, dz + 40) < 70 else "polished_andesite"
        put(cx + dx, 101, cz + dz, m)
    for c in ring(R):
        dx, dz = c
        if (dx > 10 and abs(dz) <= 11) or (dx < 0 and abs(dz) <= 4):
            continue
        put(cx + dx, 102, cz + dz, dark(dx + 50, 102, dz + 50))
        if (dx + dz) % 3 == 0:
            put(cx + dx, 103, cz + dz, TRIM)
    for deg in (50, 93, 136, -50, -93, -136):
        ca, sa = cos(deg * PI / 180), sin(deg * PI / 180)
        for h in range(-7, 14):
            r = 13 + 5 * cos(h * PI / 26)
            px, pz = cx + round(r * ca), cz + round(r * sa)
            cells = [(0, 0)]
            if h < 9:
                cells = cells + [(1, 0), (-1, 0), (0, 1), (0, -1)]
            elif h < 12:
                cells = cells + [(1, 0), (0, 1)]
            for c in cells:
                put(px + c[0], 101 + h, pz + c[1], "polished_blackstone" if h > 8 else ("blackstone" if noise(px + c[0], h + 20, pz + c[1]) < 60 else "polished_blackstone_bricks"))
        tx, tz = cx + round(11.6 * ca), cz + round(11.6 * sa)
        ux, uz = cx + round(12.4 * ca), cz + round(12.4 * sa)
        for p in ((ux, uz), (tx, uz), (tx, tz)):
            put(p[0], 114, p[1], "polished_blackstone")
        put(tx, 113, tz, "chain|axis=y")
        put(tx, 112, tz, "soul_lantern|hanging=true")

    # 3. curtain walls: rows across the line, outer = side of the merlons
    def wall(x1, z1, x2, z2, fl, walk, ox, oz):
        for x in range(x1, x2 + 1):
            for z in range(z1, z2 + 1):
                i = x + z
                for k in (-1, 0, 1):
                    wx, wz = (x + k, z) if ox else (x, z + k)
                    found(wx, wz, fl, walk - 1)
                    if k == ox + oz:
                        put(wx, walk - 1, wz, TRIM)
                        put(wx, walk, wz, brick(wx, walk, wz))
                        if i % 4 < 2:
                            put(wx, walk + 1, wz, brick(wx, walk + 1, wz))
                        elif i % 12 == 2:
                            put(wx, walk + 1, wz, "lantern")

    wall(3796, 763, 3806, 763, LO, 103, 0, -1)
    wall(3796, 763, 3796, 790, LO, 103, -1, 0)
    wall(3796, 790, 3834, 790, LO, 103, 0, 1)
    wall(3834, 769, 3834, 790, LO, 103, 1, 0)
    wall(3808, 738, 3841, 738, UP, 108, 0, -1)
    wall(3808, 738, 3808, 767, UP, 108, -1, 0)
    wall(3808, 767, 3841, 767, UP, 108, 0, 1)
    wall(3841, 738, 3841, 767, UP, 108, 1, 0)

    # 4. towers
    def cone(x, z, r, y):
        for k in range(0, r + 1):
            for c in disc(r - k) if r - k > 0 else [(0, 0)]:
                for e in (0, 1):
                    put(x + c[0], y + 2 * k + e, z + c[1], "deepslate_tiles" if k == 0 and e == 0 else ROOF)
        put(x, y + 2 * r + 2, z, TRIM)
        put(x, y + 2 * r + 3, z, "lantern")

    def tower(x, z, r, fl, walk, top, coned, lad, door):
        for c in disc(r):
            found(x + c[0], z + c[1], fl, fl - 1)
            for y in range(fl, top):
                put(x + c[0], y, z + c[1], "air")
            for y in (walk - 1, top - 1):
                put(x + c[0], y, z + c[1], "spruce_planks")
        for c in ring(r):
            for y in range(fl, top):
                put(x + c[0], y, z + c[1], brick(x + c[0], y, z + c[1]))
        for c in ring(r + 1):
            put(x + c[0], top - 1, z + c[1], TRIM)
            if not coned:
                put(x + c[0], top, z + c[1], brick(x + c[0], top, z + c[1]))
                if (c[0] + c[1]) % 3 != 0:
                    put(x + c[0], top + 1, z + c[1], brick(x + c[0], top + 1, z + c[1]))
        for v in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            if v != lad:
                for y in (walk + 3, walk + 4):
                    if y < top - 1:
                        put(x + v[0] * r, y, z + v[1] * r, "air")
        put(x, walk - 2, z, "lantern|hanging=true")
        put(x, top - 2, z, "lantern|hanging=true")
        if coned:
            cone(x, z, r + 1, top)
        if lad:
            f = {(1, 0): "west", (-1, 0): "east"}[lad]
            for y in range(fl, walk if coned else top):
                put(x + lad[0] * (r - 1), y, z, "ladder|facing=" + f)
        for d in door:
            for y in (fl, fl + 1):
                put(x + d[0], y, z + d[1], "air")

    tower(3796, 763, 4, LO, 103, 110, True, (-1, 0), [(2, 3), (2, 4)])
    tower(3796, 790, 4, LO, 103, 110, True, (-1, 0), [(2, -3), (2, -4)])
    tower(3834, 790, 5, LO, 103, 115, True, (1, 0), [(-2, -4), (-2, -5)])
    tower(3796, 770, 3, LO, 103, 109, False, None, [])
    tower(3796, 782, 3, LO, 103, 109, False, None, [])
    tower(3808, 767, 4, UP, 108, 116, True, (-1, 0), [(2, -3), (2, -4)])
    tower(3808, 738, 4, UP, 108, 115, True, (-1, 0), [(2, 3), (2, 4)])
    tower(3841, 738, 4, UP, 108, 115, True, (1, 0), [(-2, 3), (-2, 4)])
    tower(3841, 749, 4, UP, 108, 115, False, (1, 0), [(-4, 0)])
    tower(3841, 767, 4, UP, 108, 115, False, (1, 0), [(-2, -3), (-2, -4)])

    # 5. keep
    for x in range(3816, 3835):
        for z in range(742, 756):
            found(x, z, UP, UP - 2)
            shell = x < 3818 or x > 3832 or z < 744 or z > 753
            outer = x in (3816, 3834) or z in (742, 755)
            for y in range(UP, 119):
                put(x, y, z, brick(x, y, z) if shell else "air")
            for y in (101, 107, 113, 119):
                put(x, y, z, TRIM if outer else "dark_oak_planks" if y < 119 else "stone_bricks")
            if outer:
                put(x, 120, z, brick(x, 120, z))
                if (x + z) % 4 < 2:
                    put(x, 121, z, brick(x, 121, z))
    for x1, x2, z1, z2, lo, hi in ((3819, 3831, 743, 752, 120, 130),):
        for x in range(x1, x2 + 1):
            for z in range(z1, z2 + 1):
                e = x in (x1, x2) or z in (z1, z2)
                for y in range(lo, hi + 1):
                    put(x, y, z, brick(x, y, z) if e else "air")
                for y in (125, 131):
                    put(x, y, z, TRIM if e else "dark_oak_planks")
    for j in range(0, 6):
        for y in (132 + 2 * j, 133 + 2 * j):
            for x in range(3818 + j, 3833 - j):
                for z in range(742 + j, 754 - j):
                    put(x, y, z, "deepslate_tiles" if y == 132 else ROOF)
    for x in (3823, 3827):
        box(x, 144, 747, x, 145, 748, TRIM)
        put(x, 146, 747, "soul_lantern")
    for x in (3816, 3834):
        for z in (742, 755):
            for c in disc(3):
                found(x + c[0], z + c[1], UP, 126)
            for y in (107, 119, 126):
                for c in ring(3):
                    put(x + c[0], y, z + c[1], TRIM)
            cone(x, z, 4, 127)
    def glass(x, z, y, dx, dz):
        for yy in range(y, y + 3):
            put(x, yy, z, "air")
            put(x + dx, yy, z + dz, "light_blue_stained_glass")
    for f in (102, 108, 114):
        for x in (3821, 3829):
            glass(x, 755, f + 2, 0, -1)
            glass(x, 742, f + 2, 0, 1)
        if f > 102:
            glass(3825, 755, f + 2, 0, -1)
        for z in (747, 750):
            glass(3816, z, f + 2, 1, 0)
            glass(3834, z, f + 2, -1, 0)
    for f in (121, 127):
        for x in (3822, 3825, 3828):
            for y in (f + 1, f + 2):
                if not (f == 121 and x == 3825):
                    put(x, y, 752, "light_blue_stained_glass")
                put(x, y, 743, "light_blue_stained_glass")
        for x in (3819, 3831):
            for y in (f + 1, f + 2):
                put(x, y, 748, "light_blue_stained_glass")
    def flight(x0, d, y, zs):
        for i in range(0, 6):
            for z in zs:
                for h in range(1, 4):
                    if get(x0 + d * i, y + i + h, z) != "air":
                        put(x0 + d * i, y + i + h, z, "air")
                put(x0 + d * i, y + i, z, "stone_brick_stairs|half=bottom,shape=straight,facing=" + ("east" if d > 0 else "west"))
    flight(3820, 1, 102, (744, 745))
    flight(3830, -1, 108, (744, 745))
    flight(3820, 1, 114, (744, 745))
    flight(3829, -1, 120, (744, 745))
    box(3825, 120, 752, 3825, 121, 752, "air")
    box(3824, 102, 754, 3826, 105, 755, "air")
    for x in (3823, 3827):
        box(x, 102, 755, x, 106, 755, TRIM)
        put(x, 109, 756, "red_wall_banner|facing=south")
    box(3824, 106, 755, 3826, 106, 755, TRIM)

    # 6. gates and grand stair
    for x in range(3795, 3798):
        box(x, 96, 774, x, 100, 778, "air")
        put(x, 100, 774, TRIM)
        put(x, 100, 778, TRIM)
        box(x, 95, 774, x, 95, 778, pave)
    for z in (773, 779):
        box(3794, 96, z, 3798, 104, z, dark)
        put(3794, 105, z, "lantern")
    for z in range(774, 779):
        put(3796, 101, z, dark(3796, 101, z))
        put(3794, 102, z, TRIM)
    for x in range(3840, 3843):
        box(x, 102, 755, x, 106, 761, "air")
        for z in (755, 761):
            put(x, 106, z, TRIM)
    for z in range(766, 769):
        box(3822, 102, z, 3828, 106, z, "air")
        for x in (3822, 3828):
            put(x, 106, z, TRIM)
        box(3822, 101, z, 3828, 101, z, pave)
    for i in range(0, 6):
        z = 769 + i
        for x in range(3822, 3829):
            box(x, 95, z, x, 100 - i, z, brick)
            put(x, 101 - i, z, "stone_brick_stairs|half=bottom,shape=straight,facing=north")
        for x in (3821, 3829):
            box(x, 95, z, x, 102 - i, z, dark)
    for x in (3821, 3829):
        box(x, 96, 775, x, 98, 775, TRIM)
        put(x, 99, 775, "lantern")

    # 7. wall-walk doorways through towers
    def passage(x1, z1, x2, z2, walk):
        for x in range(x1, x2 + 1):
            for z in range(z1, z2 + 1):
                if "ladder" in (get(x, walk - 1, z) or ""):
                    continue
                for y in (walk, walk + 1):
                    put(x, y, z, "air")
    passage(3796, 763, 3803, 763, 103)
    passage(3796, 763, 3796, 790, 103)
    passage(3796, 790, 3834, 790, 103)
    passage(3834, 769, 3834, 790, 103)
    passage(3808, 738, 3841, 738, 108)
    passage(3808, 738, 3808, 767, 108)
    passage(3808, 767, 3841, 767, 108)
    passage(3841, 738, 3841, 767, 108)

    # 8. barracks against the south wall
    for x in range(3808, 3825):
        for z in range(782, 789):
            e = x in (3808, 3824) or z in (782, 788)
            put(x, 95, z, "spruce_planks")
            for y in range(96, 100):
                corner = e and (x - 3808) % 4 == 0
                put(x, y, z, "spruce_log|axis=y" if corner else ("cobblestone" if y == 96 else "white_terracotta") if e else "air")
            top = 100 + min(z - 781, 789 - z)
            for y in range(100, top):
                put(x, y, z, "white_terracotta" if x in (3808, 3824) else "air")
            put(x, top, z, "deepslate_tiles")
        put(x, 100, 781, "deepslate_tiles")
    for x in (3810, 3814, 3818, 3822):
        put(x, 98, 782, "glass")
    put(3817, 96, 782, "spruce_door|half=lower,facing=south,hinge=left,open=false")
    put(3817, 97, 782, "spruce_door|half=upper,facing=south,hinge=left,open=false")
    for x in (3810, 3813, 3816, 3819, 3822):
        put(x, 96, 787, "red_bed|part=head,facing=south")
        put(x, 96, 786, "red_bed|part=foot,facing=south")
        put(x + 1, 96, 787, "barrel|facing=up")
    for x in (3812, 3820):
        put(x, 103, 785, "lantern|hanging=true")

    # smithy, well, yard clutter
    for x in (3800, 3804):
        for z in (766, 770):
            if x == 3800 or z == 766 or True:
                box(x, 96, z, x, 98, z, "spruce_log|axis=y") if (x, z) != (3804, 766) and (x, z) != (3804, 770) else None
    for x in range(3800, 3804):
        for z in range(766, 771):
            put(x, 99, z, "deepslate_tiles")
            put(x, 95, z, "cobblestone")
    put(3803, 96, 766, "blast_furnace|facing=south")
    put(3802, 96, 766, "smithing_table")
    put(3801, 96, 768, "anvil|facing=north")
    put(3802, 98, 768, "lantern|hanging=true")
    for x in range(3814, 3817):
        for z in range(770, 773):
            put(x, 95, z, "cobblestone")
            put(x, 96, z, "water" if (x, z) == (3815, 771) else "mossy_stone_bricks")
            put(x, 99, z, "deepslate_tiles")
    for x in (3814, 3816):
        for z in (770, 772):
            box(x, 97, z, x, 98, z, "spruce_log|axis=y")
    for p in ((3831, 96, 772), (3832, 96, 772), (3832, 96, 773), (3832, 97, 772), (3831, 96, 780), (3832, 96, 781)):
        put(p[0], p[1], p[2], "hay_block|axis=y")
    for p in ((3806, 775), (3812, 779), (3820, 779), (3829, 779)):
        box(p[0], 96, p[1], p[0], 97, p[1], TRIM)
        put(p[0], 98, p[1], "lantern")

    # keep interior
    for f, cy in ((102, 106), (108, 112), (114, 118), (120, 124), (126, 130)):
        for x in (3822, 3828):
            put(x, cy, 748, "lantern|hanging=true")
    for x in range(3819, 3832):
        for z in (748, 749):
            put(x, 102, z, "red_carpet")
    for z in range(750, 754):
        for x in (3824, 3825, 3826):
            put(x, 102, z, "red_carpet")
    for z in (747, 748, 749, 750):
        put(3832, 102, z, "polished_blackstone")
    for z in (748, 749):
        put(3832, 103, z, "polished_blackstone_stairs|half=bottom,shape=straight,facing=east")
    for x in (3822, 3823, 3827, 3828):
        box(x, 108, 753, x, 110, 753, "bookshelf")
    put(3825, 108, 750, "enchanting_table")
    for x in range(3822, 3829, 2):
        put(x, 114, 753, "chest|facing=north,type=single")
    put(3823, 126, 750, "red_bed|part=head,facing=south")
    put(3823, 126, 749, "red_bed|part=foot,facing=south")
    put(3826, 126, 751, "cartography_table")
    put(3827, 126, 751, "lectern|facing=north")

    # court: dragon heads watch the causeway, lanterns light the yard
    for z in (755, 761):
        put(3844, 102, z, "polished_blackstone")
        put(3844, 103, z, "chiseled_polished_blackstone")
        put(3844, 104, z, "dragon_head|rotation=4")
    for p in ((3814, 760), (3820, 763), (3830, 763), (3837, 763), (3820, 758), (3830, 759)):
        box(p[0], 102, p[1], p[0], 103, p[1], TRIM)
        put(p[0], 104, p[1], "lantern")

    # 9. battered rock skirt blending walls into the slope
    front = base
    seen = dict(base)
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
                    if get(x, y, z) == None:
                        n = noise(x, y, z)
                        put(x, y, z, "stone" if n < 45 else "andesite" if n < 65 else "cobblestone" if n < 82 else "mossy_cobblestone")
        front = nxt

    # 10. road along the natural ground to the west gate
    for x in range(3780, 3795):
        for z in range(775, 778):
            y = g(x, z) - 1
            put(x, y, z, pave(x, 5, z))
            for h in (1, 2, 3):
                if get(x, y + h, z) == None:
                    put(x, y + h, z, "air")

    ops = []
    cache = {}
    for p in C:
        x, z = p[0] - X0, p[1] - Z0
        if x < 0 or z < 0 or x >= W or z >= L:
            continue
        col = C[p]
        prev, start, last = None, 0, 0
        for y in sorted(col.keys()) + [9999]:
            b = col.get(y, None)
            if prev != None and (b != prev or y != last + 1):
                lo, hi = [x, start - Y0, z], [x + 1, last + 1 - Y0, z + 1]
                if prev == "air":
                    ops.append(carve_region(lo, hi))
                else:
                    if prev not in cache:
                        parts = prev.split("|")
                        st = {}
                        if len(parts) > 1:
                            for kv in parts[1].split(","):
                                a = kv.split("=")
                                st[a[0]] = a[1]
                        cache[prev] = block("minecraft:" + parts[0], st)
                    ops.append(fill_region(lo, hi, cache[prev]))
                prev = None
            if b != None and prev == None:
                prev, start = b, y
            last = y
    return component(name="DragonFortress", props={}, min_size=[W, H, L], metadata={"ground_level": LO - Y0}, body=group(ops))
