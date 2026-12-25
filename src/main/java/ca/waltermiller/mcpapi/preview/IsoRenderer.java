package ca.waltermiller.mcpapi.preview;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * 2:1 isometric voxel renderer ported from nbt-image-gen's render_isometric.
 * +X goes right-and-down on screen; +Z goes left-and-down; +Y goes up. Visible
 * faces per cube: top (+Y), left (+Z), right (+X). Painter's order iterates y
 * ascending, then z ascending, then x ascending to paint back to front on all
 * three axes, including overlapping faces within a horizontal layer.
 *
 * Non-south views are handled by rotating the BlockGrid around Y before rendering,
 * so the projection always treats the grid as if viewed from the south.
 *
 * Torches and lanterns are drawn as small boxes within their cell ({@link LightFixture}).
 */
public final class IsoRenderer {

    public static final int DEFAULT_SCALE = 6;
    public static final int MIN_SCALE = 1;
    public static final int MAX_SCALE = 32;

    private IsoRenderer() {}

    public static byte[] renderPng(BlockGrid grid, int scale) throws IOException {
        return renderPng(grid, scale, PreviewViewDirection.SOUTH);
    }

    public static byte[] renderPng(BlockGrid grid, int scale, PreviewViewDirection viewDirection) throws IOException {
        BufferedImage img = render(grid.rotated(viewDirection), scale);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", baos);
        return baos.toByteArray();
    }

    static BufferedImage render(BlockGrid grid, int scale) {
        int w = Math.max(grid.width(), 1);
        int h = Math.max(grid.height(), 1);
        int d = Math.max(grid.depth(), 1);

        int imgWUnits = 2 * (w + d);
        int imgHUnits = w + d + 2 * h;
        int offX = 2 * d;
        int offY = 2 * h;

        int imgW = imgWUnits * scale;
        int imgH = imgHUnits * scale;
        BufferedImage img = new BufferedImage(imgW, imgH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);

            if (grid.isEmpty()) {
                return img;
            }

            for (int y = 0; y < h; y++) {
                for (int z = 0; z < d; z++) {
                    for (int x = 0; x < w; x++) {
                        String id = grid.blockAt(grid.minX() + x, grid.minY() + y, grid.minZ() + z);
                        if (id == null) continue;

                        LightFixture fixture = grid.fixtureAt(grid.minX() + x, grid.minY() + y, grid.minZ() + z);
                        if (fixture != null) {
                            drawFixture(g, fixture, x, y, z, offX, offY, scale);
                            continue;
                        }

                        int[] rgb = Palette.colorFor(id);
                        Color topC = new Color(rgb[0], rgb[1], rgb[2]);
                        Color leftC = scaleColor(rgb, 0.85);
                        Color rightC = scaleColor(rgb, 0.65);

                        int[] bbl = project(x, y, z, offX, offY, scale);
                        int[] bbr = project(x + 1, y, z, offX, offY, scale);
                        int[] bfl = project(x, y, z + 1, offX, offY, scale);
                        int[] bfr = project(x + 1, y, z + 1, offX, offY, scale);
                        int[] tbl = project(x, y + 1, z, offX, offY, scale);
                        int[] tbr = project(x + 1, y + 1, z, offX, offY, scale);
                        int[] tfl = project(x, y + 1, z + 1, offX, offY, scale);
                        int[] tfr = project(x + 1, y + 1, z + 1, offX, offY, scale);

                        if (grid.isSeeThrough(grid.minX() + x, grid.minY() + y + 1, grid.minZ() + z)) {
                            g.setColor(topC);
                            fillPoly(g, tbl, tbr, tfr, tfl);
                        }
                        if (grid.isSeeThrough(grid.minX() + x, grid.minY() + y, grid.minZ() + z + 1)) {
                            g.setColor(leftC);
                            fillPoly(g, bfl, bfr, tfr, tfl);
                        }
                        if (grid.isSeeThrough(grid.minX() + x + 1, grid.minY() + y, grid.minZ() + z)) {
                            g.setColor(rightC);
                            fillPoly(g, bbr, bfr, tfr, tbr);
                        }
                    }
                }
            }
        } finally {
            g.dispose();
        }
        return img;
    }

    private static void drawFixture(Graphics2D g, LightFixture fixture, int x, int y, int z,
                                    int offX, int offY, int scale) {
        for (LightFixture.Box box : fixture.boxes()) {
            double x0 = x + box.x0() / 16.0, y0 = y + box.y0() / 16.0, z0 = z + box.z0() / 16.0;
            double x1 = x + box.x1() / 16.0, y1 = y + box.y1() / 16.0, z1 = z + box.z1() / 16.0;
            int[] bfl = project(x0, y0, z1, offX, offY, scale);
            int[] bfr = project(x1, y0, z1, offX, offY, scale);
            int[] bbr = project(x1, y0, z0, offX, offY, scale);
            int[] tbl = project(x0, y1, z0, offX, offY, scale);
            int[] tbr = project(x1, y1, z0, offX, offY, scale);
            int[] tfl = project(x0, y1, z1, offX, offY, scale);
            int[] tfr = project(x1, y1, z1, offX, offY, scale);
            // Lights are barely shaded by direction.
            g.setColor(scaleColor(box.rgb(), 1.0));
            fillPoly(g, tbl, tbr, tfr, tfl);
            g.setColor(scaleColor(box.rgb(), box.lit() ? 0.95 : 0.85));
            fillPoly(g, bfl, bfr, tfr, tfl);
            g.setColor(scaleColor(box.rgb(), box.lit() ? 0.85 : 0.65));
            fillPoly(g, bbr, bfr, tfr, tbr);
        }
    }

    private static int[] project(double px, double py, double pz, int offX, int offY, int scale) {
        double sx = (px - pz) * 2 + offX;
        double sy = (px + pz) - 2 * py + offY;
        return new int[] {(int) Math.round(sx * scale), (int) Math.round(sy * scale)};
    }

    private static void fillPoly(Graphics2D g, int[]... points) {
        int[] xs = new int[points.length];
        int[] ys = new int[points.length];
        for (int i = 0; i < points.length; i++) {
            xs[i] = points[i][0];
            ys[i] = points[i][1];
        }
        g.fillPolygon(xs, ys, points.length);
    }

    private static Color scaleColor(int[] rgb, double factor) {
        return new Color(
                clamp((int) (rgb[0] * factor)),
                clamp((int) (rgb[1] * factor)),
                clamp((int) (rgb[2] * factor)));
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }
}
