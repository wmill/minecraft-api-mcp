package ca.waltermiller.mcpapi.preview;

import java.awt.image.BufferedImage;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class LightFixtureTest {
    private static final int SCALE = 16;

    @ParameterizedTest
    @CsvSource({"torch,TORCH", "soul_torch,TORCH", "copper_wall_torch,WALL_TORCH", "redstone_wall_torch,WALL_TORCH",
        "lantern,LANTERN", "soul_lantern,LANTERN", "waxed_oxidized_copper_lantern,LANTERN"})
    void recognisesTorchesAndLanterns(String id, LightFixture.Shape shape) {
        assertThat(LightFixture.of("minecraft:" + id, Map.of()).shape()).isEqualTo(shape);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sea_lantern", "jack_o_lantern", "stone", "torchflower"})
    void leavesOtherBlocksAlone(String id) {
        assertThat(LightFixture.of("minecraft:" + id, Map.of())).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = Direction.class, names = {"NORTH", "SOUTH", "EAST", "WEST"})
    void wallTorchTouchesTheWallBehindIt(Direction facing) {
        var stick = LightFixture.of("minecraft:wall_torch", Map.of("facing", facing.getSerializedName())).boxes().getFirst();
        boolean touches = switch (facing) {
            case NORTH -> stick.z1() == 16;
            case SOUTH -> stick.z0() == 0;
            case EAST -> stick.x0() == 0;
            default -> stick.x1() == 16;
        };
        assertThat(touches).isTrue();
    }

    @ParameterizedTest
    @EnumSource(PreviewViewDirection.class)
    void rotatedTorchStaysOnItsWall(PreviewViewDirection view) {
        // Wall block with a torch on its east side; after any rotation the torch faces away from the wall.
        BlockPos wall = new BlockPos(0, 0, 0);
        BlockPos torch = new BlockPos(1, 0, 0);
        BlockGrid grid = BlockGrid.fromIds(Map.of(wall, "minecraft:stone", torch, "minecraft:wall_torch"), null, 0)
            .withFixtures(Map.of(torch, LightFixture.of("minecraft:wall_torch", Map.of("facing", "east"))))
            .rotated(view);
        int found = 0;
        for (int x = 0; x < grid.width(); x++) {
            for (int z = 0; z < grid.depth(); z++) {
                LightFixture fixture = grid.fixtureAt(x, 0, z);
                if (fixture == null) continue;
                found++;
                Direction back = fixture.facing().getOpposite();
                assertThat(grid.blockAt(x + back.getStepX(), 0, z + back.getStepZ())).isEqualTo("minecraft:stone");
            }
        }
        assertThat(found).isEqualTo(1);
    }

    @Test
    void torchIsSmallAndDoesNotHideTheFloor() {
        BlockPos floor = new BlockPos(0, 0, 0);
        BlockPos torch = new BlockPos(0, 1, 0);
        BlockGrid cubes = BlockGrid.fromIds(Map.of(floor, "minecraft:stone", torch, "minecraft:torch"), null, 0);
        BufferedImage img = IsoRenderer.render(
            cubes.withFixtures(Map.of(torch, LightFixture.of("minecraft:torch", Map.of()))), SCALE);

        // Flame top centre, at (0.5, 1 + 15/16, 0.5).
        assertThat(rgb(img, 2.0, 1 + 4 - 2 * (1 + 15 / 16.0))).containsExactly(255, 196, 60);
        // The floor's top face beside the torch, at (0.9, 1, 0.5): covered when the torch was a cube.
        assertThat(rgb(img, 2.8, 1.4 + 4 - 2)).containsExactly(Palette.colorFor("minecraft:stone"));
        assertThat(rgb(IsoRenderer.render(cubes, SCALE), 2.8, 3.4)).isNotEqualTo(Palette.colorFor("minecraft:stone"));
    }

    private static int[] rgb(BufferedImage img, double sx, double sy) {
        int argb = img.getRGB((int) (sx * SCALE), (int) (sy * SCALE));
        return new int[] {argb >> 16 & 255, argb >> 8 & 255, argb & 255};
    }
}
