package net.syncmaterial.syncmaterial.network;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NetworkValidationTest {
    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, Integer.MAX_VALUE})
    void rejectsExtremeCoordinatesEvenForSingleBlockArea(int coordinate) {
        for (int axis = 0; axis < 3; axis++) {
            int[] corners = {0, 64, 0, 0, 64, 0};
            corners[axis] = coordinate;
            corners[axis + 3] = coordinate;
            assertFalse(valid(corners), "极值不能因两个角点相同而绕过坐标上限：" + axis);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void rejectsCoordinatesJustOutsideBounds(int axis) {
        int limit = axis == 1 ? 4096 : 30_000_000;
        for (int coordinate : new int[] {-limit - 1, limit + 1}) {
            int[] corners = {0, 64, 0, 0, 64, 0};
            corners[axis] = coordinate;
            corners[axis + 3] = coordinate;
            assertFalse(valid(corners));
        }
    }

    @Test
    void acceptsInclusiveCoordinateBounds() {
        assertTrue(NetworkValidation.isAreaGeometryValid(
                -30_000_000, -4096, -30_000_000, -30_000_000, -4096, -30_000_000));
        assertTrue(NetworkValidation.isAreaGeometryValid(
                30_000_000, 4096, 30_000_000, 30_000_000, 4096, 30_000_000));
    }

    @Test
    void enforcesChunkBudgetRegardlessOfCornerOrder() {
        assertTrue(NetworkValidation.isAreaGeometryValid(0, 64, 0, 511, 70, 511));
        assertTrue(NetworkValidation.isAreaGeometryValid(511, 70, 511, 0, 64, 0));
        assertFalse(NetworkValidation.isAreaGeometryValid(0, 64, 0, 512, 70, 511));
        assertFalse(NetworkValidation.isAreaGeometryValid(512, 70, 511, 0, 64, 0));
        assertFalse(NetworkValidation.isAreaGeometryValid(-1, 64, 0, 511, 70, 511));
    }

    @Test
    void areaDataRejectsExtremeCoordinatesBeforeDimensionParsing() {
        var data = new StagingAreaConfigC2SPacket.AreaData("invalid", 0, Integer.MIN_VALUE, 0,
                0, Integer.MIN_VALUE, 0, Optional.of("minecraft:overworld"));
        assertNotNull(NetworkValidation.validateAreaData(data));
    }

    private static boolean valid(int[] corners) {
        return NetworkValidation.isAreaGeometryValid(
                corners[0], corners[1], corners[2], corners[3], corners[4], corners[5]);
    }
}
