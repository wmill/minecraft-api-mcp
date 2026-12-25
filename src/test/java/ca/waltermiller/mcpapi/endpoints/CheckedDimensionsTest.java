package ca.waltermiller.mcpapi.endpoints;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CheckedDimensionsTest {
    @Test void invalidRequestsFailBeforeAccessingEvenAMissingServer() {
        var core = new BlocksEndpointCore(null, org.slf4j.LoggerFactory.getLogger(getClass()));
        var heightmap = new HeightmapRequest(); heightmap.x2 = 65_535; heightmap.z2 = 65_535;
        assertThatIllegalArgumentException().isThrownBy(() -> core.getHeightmap(heightmap));
        var chunk = new ChunkRequest(); chunk.size_x = -1; chunk.size_y = 1; chunk.size_z = 1;
        assertThatIllegalArgumentException().isThrownBy(() -> core.getChunk(chunk));
        chunk.size_x = 2; chunk.start_x = Integer.MAX_VALUE;
        assertThatIllegalArgumentException().isThrownBy(() -> core.getChunk(chunk));
    }
    @Test void capsAreInclusive() {
        assertThat(CheckedDimensions.volume(10_000, 100, 100)).isEqualTo(10_000);
        assertThatIllegalArgumentException().isThrownBy(() -> CheckedDimensions.volume(10_000, 10_001));
    }
    @Test void extremeCoordinatesAndMultiplicationNeverWrap() {
        assertThat(CheckedDimensions.span(Integer.MIN_VALUE, Integer.MAX_VALUE)).isEqualTo(4_294_967_296L);
        assertThatIllegalArgumentException().isThrownBy(() -> CheckedDimensions.volume(10_000,
            CheckedDimensions.span(Integer.MIN_VALUE, Integer.MAX_VALUE), CheckedDimensions.span(Integer.MIN_VALUE, Integer.MAX_VALUE)));
        assertThatIllegalArgumentException().isThrownBy(() -> CheckedDimensions.volume(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE));
    }
    @Test void chunkDimensionsAndEndCoordinates() {
        assertThat(CheckedDimensions.volume(64, 64)).isEqualTo(64);
        for (int size : new int[] {0, -1, 65, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertThatIllegalArgumentException().isThrownBy(() -> CheckedDimensions.volume(64, size));
        }
        assertThat(CheckedDimensions.end(Integer.MAX_VALUE, 1)).isEqualTo(Integer.MAX_VALUE);
        assertThatIllegalArgumentException().isThrownBy(() -> CheckedDimensions.end(Integer.MAX_VALUE, 2));
    }

    @Test void blockSetsAreCappedByTheirEnclosingBox() throws Exception {
        assertThat(CheckedDimensions.arrayVolume(4096, new Object[16][16][16])).isEqualTo(4096);
        assertThat(CheckedDimensions.arrayVolume(4096, new Object[0][][])).isZero();
        // Jagged rows count at their longest, since the snapshot covers the enclosing box.
        assertThat(CheckedDimensions.arrayVolume(4096, new Object[][][] {{{null}}, {{null, null}, {null}}})).isEqualTo(8);
        assertThatIllegalArgumentException().isThrownBy(() -> CheckedDimensions.arrayVolume(4096, new Object[17][16][16]))
            .withMessageContaining("17x16x16").withMessageContaining("4096");
        assertThatIllegalArgumentException().isThrownBy(() -> CheckedDimensions.arrayVolume(4096, null));
        assertThatIllegalArgumentException().isThrownBy(() -> CheckedDimensions.arrayVolume(4096, new Object[1][][]));

        // Rejected before the world is looked up.
        var request = new BlockSetRequest();
        request.blocks = new BlockData[17][16][16];
        var result = new BlocksEndpointCore(null, org.slf4j.LoggerFactory.getLogger(getClass())).setBlocks(request).get();
        assertThat(result.success()).isFalse();
        assertThat(result.failureStatus()).isEqualTo(400);
    }
}
