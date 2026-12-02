package com.example.tifworldgen.generators;

import com.example.tifworldgen.TifChunkGenerator;
import com.example.tifworldgen.generators.underground.UndergroundAquifer;
import com.example.tifworldgen.generators.underground.UndergroundCheese;
import com.example.tifworldgen.generators.underground.UndergroundNoodle;
import com.example.tifworldgen.generators.underground.UndergroundSpaghetti;
import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import org.slf4j.Logger;


public class UndergroundLayerGenerator {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int SURFACE_BUFFER = 6;

    private static final int CW = 4, CH = 8;

    private UndergroundCheese cheeseGen;
    private UndergroundSpaghetti spaghettiGen;
    private UndergroundNoodle noodleGen;
    private UndergroundAquifer aquiferGen;

    private volatile boolean initialized = false;

    public synchronized void ensureInitialized(long seed) {
        if (initialized) return;
        PositionalRandomFactory fork = new XoroshiroRandomSource(seed).forkPositional();

        this.cheeseGen = new UndergroundCheese(fork);
        this.spaghettiGen = new UndergroundSpaghetti(fork);
        this.noodleGen = new UndergroundNoodle(fork);
        this.aquiferGen = new UndergroundAquifer(fork);

        this.initialized = true;
    }

    /** The underground floor is relative to the map's minimum surface height:
     *  terrain minY minus TifChunkGenerator.UNDERGROUND_DEPTH. The cave
     *  generator only carves caves inside that span - bedrock, deepslate
     *  and the stone body are owned by the terrain fill (fillFromNoise),
     *  so they exist even with cave generation disabled. */
    private static int computeCaveFloorY(int worldMinY) {
        return TifChunkGenerator.getUndergroundFloorY(worldMinY);
    }

    public void generate(ChunkAccess chunk, NoiseRouter noiseRouter, TifChunkGenerator generator, long seed, StructureManager structureManager) {
        ensureInitialized(seed);

        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();
        int minBuildHeight = chunk.getMinBuildHeight();
        int caveFloorY = computeCaveFloorY(minBuildHeight);

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        var caveAir = Blocks.CAVE_AIR.defaultBlockState();
        var lava = Blocks.LAVA.defaultBlockState();
        var water = Blocks.WATER.defaultBlockState();

        int carvedBlocks = 0;

        int[][] surfaceMap = new int[16][16];
        int maxTop = minBuildHeight;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                surfaceMap[x][z] = generator.getColumnData(minX + x, minZ + z).finalHeight;
                if (surfaceMap[x][z] > maxTop) maxTop = surfaceMap[x][z];
            }
        }
        if (maxTop <= minBuildHeight) return;

        Beardifier beardifier = (structureManager != null) ? Beardifier.forStructuresInChunk(structureManager, chunk.getPos()) : null;

        int cellsY = (maxTop - caveFloorY) / CH + 1;
        double[][][] grid = new double[5][5][cellsY + 1];

        for (int i = 0; i <= 4; i++) {
            for (int k = 0; k <= 4; k++) {
                int wx = minX + i * CW;
                int wz = minZ + k * CW;
                int surfY = surfaceMap[Math.min(i * CW, 15)][Math.min(k * CW, 15)];

                for (int cy = 0; cy <= cellsY; cy++) {
                    int y = caveFloorY + cy * CH;
                    if (y > surfY) {
                        grid[i][k][cy] = 1.0;
                        continue;
                    }

                    int depth = surfY - y;
                    double simY = Mth.clamp(y, -64.0, 320.0);

                    double cheeseD = cheeseGen.computeDensity(wx, y, wz, depth, simY, 0.0);
                    double spagD = spaghettiGen.computeDensity(wx, y, wz, depth, simY, 0.0);

                    double beardDensity = 0.0;
                    if (beardifier != null) {
                        beardDensity = beardifier.compute(new DensityFunction.SinglePointContext(wx, y, wz));
                    }

                    grid[i][k][cy] = Math.min(cheeseD, spagD) + beardDensity;
                }
            }
        }

        for (int cellX = 0; cellX < 4; cellX++) {
            for (int cellZ = 0; cellZ < 4; cellZ++) {
                for (int cy = 0; cy < cellsY; cy++) {
                    double c000 = grid[cellX][cellZ][cy],         c100 = grid[cellX + 1][cellZ][cy];
                    double c010 = grid[cellX][cellZ][cy + 1],     c110 = grid[cellX + 1][cellZ][cy + 1];
                    double c001 = grid[cellX][cellZ + 1][cy],     c101 = grid[cellX + 1][cellZ + 1][cy];
                    double c011 = grid[cellX][cellZ + 1][cy + 1], c111 = grid[cellX + 1][cellZ + 1][cy + 1];

                    for (int lx = 0; lx < CW; lx++) {
                        int x = cellX * CW + lx;
                        int wx = minX + x;
                        double tx = lx / (double) CW;

                        for (int lz = 0; lz < CW; lz++) {
                            int z = cellZ * CW + lz;
                            int wz = minZ + z;
                            double tz = lz / (double) CW;

                            int surfaceY = surfaceMap[x][z];
                            int maxCaveY = surfaceY - SURFACE_BUFFER;

                            for (int ly = 0; ly < CH; ly++) {
                                int y = caveFloorY + cy * CH + ly;
                                if (y > surfaceY) continue;

                                pos.set(wx, y, wz);

                                // bedrock zone at the bottom of the underground:
                                // owned by fillFromNoise - never carve into it
                                if (y <= caveFloorY + TifChunkGenerator.BEDROCK_LAYERS - 1) {
                                    continue;
                                }

                                if (y < maxCaveY) {
                                    double ty = ly / (double) CH;
                                    double d = Mth.lerp3(tx, ty, tz, c000, c100, c010, c110, c001, c101, c011, c111);

                                    double simY = Mth.clamp(y, -64.0, 320.0);
                                    boolean isNoodle = noodleGen.hasNoodleCave(wx, y, wz, simY);

                                    boolean isCaveSpace = (d < 0.0) || isNoodle;

                                    if (isCaveSpace) {
                                        boolean isWater = aquiferGen.isWaterSource(wx, y, wz);
                                        BlockState finalState = isWater ? water : (y < caveFloorY + 12 ? lava : caveAir);

                                        if (!isWater && (finalState == caveAir || finalState == lava)) {
                                            boolean touchesWater = false;
                                            if (aquiferGen.isWaterSource(wx - 1, y, wz)) touchesWater = true;
                                            else if (aquiferGen.isWaterSource(wx + 1, y, wz)) touchesWater = true;
                                            else if (aquiferGen.isWaterSource(wx, y, wz - 1)) touchesWater = true;
                                            else if (aquiferGen.isWaterSource(wx, y, wz + 1)) touchesWater = true;
                                            else if (aquiferGen.isWaterSource(wx, y + 1, wz)) touchesWater = true;

                                            if (touchesWater) {
                                                if (finalState == lava) {
                                                    finalState = Blocks.OBSIDIAN.defaultBlockState();
                                                } else {
                                                    // fill back with the column material
                                                    // (same noisy deepslate blend as the terrain fill)
                                                    finalState = TifChunkGenerator.isDeepslateAt(wx, y, wz,
                                                            caveFloorY + TifChunkGenerator.DEEPSLATE_DEPTH - 1)
                                                            ? Blocks.DEEPSLATE.defaultBlockState()
                                                            : Blocks.STONE.defaultBlockState();
                                                }
                                            }
                                        }
                                        chunk.setBlockState(pos, finalState, false);
                                        carvedBlocks++;
                                    }
                                    // solid ground: keep whatever fillFromNoise
                                    // already placed (stone / deepslate / bedrock)
                                }
                            }
                        }
                    }
                }
            }
        }

        LOGGER.debug("[TIF Underground] Chunk [{}, {}] | Carved blocks: {}", chunk.getPos().x, chunk.getPos().z, carvedBlocks);
    }
}