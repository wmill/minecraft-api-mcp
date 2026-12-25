package ca.waltermiller.mcpapi.preview;

import java.util.List;
import java.util.Map;
import net.minecraft.core.Direction;

/**
 * A torch or lantern, drawn by {@link IsoRenderer} as small glowing boxes instead of a full cube.
 * Boxes are thicker than in the game so they can be spotted, but in the right place: wall torches
 * against the wall behind them, hanging lanterns at the top of their cell. Geometry and colours are
 * kept in step with the Starlark service's {@code render.light_fixtures}.
 *
 * @param facing  horizontal facing of a wall torch, otherwise {@code null}
 * @param hanging whether a lantern hangs from the block above
 */
record LightFixture(Shape shape, int[] glow, boolean lit, Direction facing, boolean hanging) {
    enum Shape { TORCH, WALL_TORCH, LANTERN }

    /** Corners in sixteenths of a block, colour, and whether the box gives off light. */
    record Box(int x0, int y0, int z0, int x1, int y1, int z1, int[] rgb, boolean lit) {}

    private static final Map<String, int[]> GLOW = Map.of(
        "", new int[] {255, 196, 60},
        "soul", new int[] {80, 220, 235},
        "redstone", new int[] {255, 50, 30},
        "copper", new int[] {110, 235, 120});
    private static final int[] UNLIT = {110, 30, 20};
    private static final int[] STICK = {110, 80, 45};
    private static final int[] FRAME = {60, 66, 80};

    /**
     * The fixture for a block id and its state properties, or null for any other block. Sea lanterns
     * and jack o'lanterns are full blocks, so they are not fixtures.
     */
    static LightFixture of(String id, Map<String, String> properties) {
        String base = id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
        for (Shape shape : new Shape[] {Shape.WALL_TORCH, Shape.TORCH, Shape.LANTERN}) {
            String suffix = shape.name().toLowerCase(java.util.Locale.ROOT);
            String kind;
            if (base.equals(suffix)) {
                kind = "";
            } else if (base.endsWith("_" + suffix)) {
                kind = base.substring(0, base.length() - suffix.length() - 1);
                if (shape == Shape.LANTERN && kind.endsWith("copper")) {
                    kind = "copper"; // exposed_copper, waxed_copper, ...
                }
            } else {
                continue;
            }
            int[] glow = GLOW.get(kind);
            if (glow == null) {
                return null;
            }
            boolean lit = !"false".equals(properties.get("lit"));
            return new LightFixture(shape, lit ? glow : UNLIT, lit,
                shape == Shape.WALL_TORCH ? facing(properties.get("facing")) : null,
                "true".equals(properties.get("hanging")));
        }
        return null;
    }

    private static Direction facing(String name) {
        Direction direction = name == null ? null : Direction.byName(name);
        return direction == null || direction.getAxis().isVertical() ? Direction.NORTH : direction;
    }

    /** This fixture in a grid turned by {@link BlockGrid#rotated} for the given view. */
    LightFixture rotated(PreviewViewDirection view) {
        if (facing == null) {
            return this;
        }
        Direction turned = switch (view) {
            case SOUTH -> facing;
            case WEST -> facing.getCounterClockWise();
            case NORTH -> facing.getOpposite();
            case EAST -> facing.getClockWise();
        };
        return new LightFixture(shape, glow, lit, turned, hanging);
    }

    /** The boxes to draw, bottom to top. */
    List<Box> boxes() {
        return switch (shape) {
            case TORCH -> List.of(
                new Box(6, 0, 6, 10, 9, 10, STICK, false),
                new Box(5, 9, 5, 11, 15, 11, glow, lit));
            case WALL_TORCH -> List.of(
                facingBox(6, 2, 12, 10, 9, 16, STICK, false),
                facingBox(5, 9, 9, 11, 15, 15, glow, lit));
            case LANTERN -> {
                int y = hanging ? 4 : 0;
                yield List.of(
                    new Box(3, y, 3, 13, y + 9, 13, glow, lit),
                    new Box(6, y + 9, 6, 10, y + 12, 10, FRAME, false));
            }
        };
    }

    /** Turns a box given for {@code facing=north} to this fixture's facing. */
    private Box facingBox(int x0, int y0, int z0, int x1, int y1, int z1, int[] rgb, boolean glows) {
        return switch (facing) {
            case SOUTH -> new Box(16 - x1, y0, 16 - z1, 16 - x0, y1, 16 - z0, rgb, glows);
            case EAST -> new Box(16 - z1, y0, x0, 16 - z0, y1, x1, rgb, glows);
            case WEST -> new Box(z0, y0, 16 - x1, z1, y1, 16 - x0, rgb, glows);
            default -> new Box(x0, y0, z0, x1, y1, z1, rgb, glows);
        };
    }
}
