package com.example.tifworldgen.generators;

import com.example.tifworldgen.config.ConfigManager;
import net.minecraft.world.level.block.Blocks;

public class SeaLevelLayerGenerator implements LayerGenerator {

    private int getSeaLevel() {
        if (ConfigManager.configData != null && ConfigManager.configData.waterBuilder != null) {
            return ConfigManager.configData.waterBuilder.seaLevel;
        }
        return 63;
    }

    @Override
    public void processColumn(int worldX, int worldZ, ColumnData columnData) {
        int seaLevel = getSeaLevel();

        if (columnData.finalHeight < seaLevel) {
            // basin below the sea line fills up to the sea level (ocean);
            // mask-water beds carved slightly below the sea line also fill here
            columnData.isWater = true;
            columnData.waterDepth = seaLevel - columnData.finalHeight;
            columnData.waterLevel = seaLevel;

            // natural ocean floor: sand in the shallows, gravel deeper down
            int depth = columnData.waterDepth;
            if (depth <= 3) {
                columnData.surfaceBlock = Blocks.SAND.defaultBlockState();
                columnData.underBlock = Blocks.SAND.defaultBlockState();
            } else {
                columnData.surfaceBlock = Blocks.GRAVEL.defaultBlockState();
                columnData.underBlock = Blocks.DIRT.defaultBlockState();
            }
            return;
        }
        // water from the mask above the sea line keeps the surface level
        // carved by the water layer - nothing to adjust here
    }
}
