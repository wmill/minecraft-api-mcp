package ca.waltermiller.mcpapi.endpoints;

/** Bounds checks performed before allocating, dispatching, or reading a world. */
public final class CheckedDimensions {
    private CheckedDimensions() {}

    public static long span(int first, int second) {
        return Math.abs((long) second - first) + 1;
    }

    public static int volume(long cap, long... dimensions) {
        long result = 1;
        for (long dimension : dimensions) {
            if (dimension <= 0 || dimension > cap / result) {
                throw new IllegalArgumentException("Invalid dimensions: maximum volume is " + cap);
            }
            result *= dimension;
        }
        return Math.toIntExact(result);
    }

    /** Volume of the box enclosing a (possibly jagged) x/y/z array, at most {@code cap}. */
    static int arrayVolume(long cap, Object[][][] cells) {
        if (cells == null) throw new IllegalArgumentException("Invalid blocks array");
        int sizeY = 0, sizeZ = 0;
        for (Object[][] plane : cells) {
            if (plane == null) throw new IllegalArgumentException("Invalid blocks array");
            sizeY = Math.max(sizeY, plane.length);
            for (Object[] row : plane) {
                if (row == null) throw new IllegalArgumentException("Invalid blocks array");
                sizeZ = Math.max(sizeZ, row.length);
            }
        }
        long volume = Math.multiplyExact((long) cells.length * sizeY, (long) sizeZ);
        if (volume > cap) {
            throw new IllegalArgumentException("Invalid blocks array: " + cells.length + "x" + sizeY + "x" + sizeZ + " is "
                + volume + " cells, more than the maximum of " + cap + "; build anything larger as a structure (Starlark or NBT)");
        }
        return (int) volume;
    }

    public static int end(int start, int size) {
        if (size <= 0) throw new IllegalArgumentException("Invalid dimensions: sizes must be positive");
        long end = (long) start + size - 1;
        if (end > Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid dimensions: end coordinate overflows");
        return (int) end;
    }
}
