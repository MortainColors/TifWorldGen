
package com.example.tifworldgen;

import com.example.tifworldgen.TifChunkGenerator;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.biome.Biome;
import net.minecraftforge.registries.ForgeRegistries;

public class DhPregenChunk {

    public static LevelChunk buildSimulatedChunk(
            ServerLevel level, int chunkX, int chunkZ, int minY,
            boolean[][] isWaterCache,
            int minBlockX, int minBlockZ, int freezeLineY
    ) {
        LevelChunk memoryChunk = new LevelChunk(level, new ChunkPos(chunkX, chunkZ));

        if (!(level.getChunkSource().getGenerator() instanceof TifChunkGenerator tiffGen)) {
            return memoryChunk;
        }

        var randomState = level.getChunkSource().randomState();
        var structureManager = level.structureManager();

        try {
            tiffGen.createBiomes(Runnable::run, randomState, Blender.empty(), structureManager, memoryChunk);
        } catch (Exception e) {
            System.err.println("[TifWorldGen-DHPREGEN] createBiomes failed at [" + chunkX + "," + chunkZ + "]: " + e);
        }
        try {
            // surface-only fill: the LOD never reads deep blocks, filling the
            // whole stone body down to the world floor would be wasted work
            TifChunkGenerator.SURFACE_ONLY_SIMULATION.set(Boolean.TRUE);
            tiffGen.fillFromNoise(Runnable::run, Blender.empty(), randomState, structureManager, memoryChunk);
        } catch (Exception e) {
            System.err.println("[TifWorldGen-DHPREGEN] fillFromNoise failed at [" + chunkX + "," + chunkZ + "]: " + e);
        } finally {
            TifChunkGenerator.SURFACE_ONLY_SIMULATION.set(Boolean.FALSE);
        }
        try {
            // directWrite=true: writes directly into LevelChunkSection (bypasses
            // setBlockState and thus the Serene Seasons / snowundertrees mixins) -
            // safe during parallel generation. freezeLineY = snapshot of the
            // current seasonal line taken at pregeneration start.
            tiffGen.applySurfaceToChunk(memoryChunk, true, freezeLineY);
        } catch (Exception e) {
            System.err.println("[TifWorldGen-DHPREGEN] applySurface failed at [" + chunkX + "," + chunkZ + "]: " + e);
        }

        placeTrees(tiffGen, memoryChunk, chunkX, chunkZ, isWaterCache, minBlockX, minBlockZ);

        return memoryChunk;
    }

    /**
     * Trees are deterministic based on world coordinates (the same tree in every chunk
     * that sees it) and are drawn from roots in neighbouring chunks too (3-block margin),
     * so canopies are never cut off by the chunk border.
     */
    private static void placeTrees(TifChunkGenerator tiffGen, LevelChunk memoryChunk,
                                   int chunkX, int chunkZ,
                                   boolean[][] isWaterCache,
                                   int minBlockX, int minBlockZ) {
        int sizeX = isWaterCache.length;
        int sizeZ = isWaterCache[0].length;
        int startBlockX = chunkX * 16;
        int startBlockZ = chunkZ * 16;

        LevelChunkSection[] sections = memoryChunk.getSections();
        int minSectionIndex = memoryChunk.getMinSection();

        Holder<Biome> fallback = ForgeRegistries.BIOMES.getDelegate(new ResourceLocation("minecraft", "plains")).orElse(null);

        for (int wx = startBlockX - 3; wx <= startBlockX + 18; wx++) {
            for (int wz = startBlockZ - 3; wz <= startBlockZ + 18; wz++) {
                int cx = wx - minBlockX;
                int cz = wz - minBlockZ;
                if (cx < 0 || cx >= sizeX || cz < 0 || cz >= sizeZ) continue;
                if (isWaterCache[cx][cz]) continue;

                Holder<Biome> biomeHolder = tiffGen.getSurfaceBiomeAt(wx, wz, fallback);
                if (biomeHolder == null) continue;
                String biomePath = biomeHolder.unwrapKey().map(k -> k.location().getPath()).orElse("");

                // forestType in a rule is tri-state:
                //   -1 = trees forbidden (nothing grows even with a forest biome)
                //    0 = auto: the biome decides the tree species (default)
                //    1 = broadleaf (birch in a birch biome, otherwise oak)
                //    2 = spruce (grows mega tall in old_growth biomes)
                int ruleForestType = tiffGen.getRuleForestType(wx, wz);
                if (ruleForestType < 0) continue;

                int species;
                if (ruleForestType == 2) species = 2;
                else if (ruleForestType == 1) species = biomePath.contains("birch") ? 3 : 1;
                else species = treeSpeciesForBiome(biomePath);
                if (species <= 0) continue;

                float density = treeDensityForBiome(biomePath);
                if (ruleForestType > 0 && density <= 0f) density = 0.10f; // the rule wants a forest, the biome alone does not guarantee one

                long seed = ((long) wx * 341873128712L + (long) wz * 132897987541L) ^ 54918291823912L;
                seed = (seed * 0x5DEECE66DL + 0xBL) & ((1L << 48) - 1);
                float randFloat = (float) (seed >>> 24) / 16777216.0f;
                if (randFloat >= density) continue;

                // ground height through the real pipeline so trunks sit on the
                // carved terrain (soft banks, water beds), not on the raw map;
                // only reached for the few columns that pass the density roll
                int terrainH = tiffGen.getColumnData(wx, wz).finalHeight;
                if (terrainH < tiffGen.getMinY()) continue; // out-of-bounds sentinel

                boolean rootInChunk = wx >= startBlockX && wx < startBlockX + 16 && wz >= startBlockZ && wz < startBlockZ + 16;

                seed = (seed * 0x5DEECE66DL + 0xBL) & ((1L << 48) - 1);
                int trunkMod = (int) ((seed >>> 24) % 3);

                if (species == 2) {
                    // old_growth (mega taiga): mix of ~2/3 giant + 1/3 regular
                    // spruces - vanilla has no single tree type there
                    boolean megaBiome = biomePath.equals("old_growth_pine_taiga")
                            || biomePath.equals("old_growth_spruce_taiga");
                    boolean mega = megaBiome && trunkMod != 0;
                    int trunkHeight = mega ? 13 + Math.abs(trunkMod) * 2 : 7 + Math.abs(trunkMod);
                    if (rootInChunk) {
                        for (int h = 1; h <= trunkHeight; h++) {
                            setBlockFast(sections, minSectionIndex, wx, terrainH + h, wz, Blocks.SPRUCE_LOG.defaultBlockState());
                        }
                        setBlockFast(sections, minSectionIndex, wx, terrainH + trunkHeight, wz, Blocks.SPRUCE_LEAVES.defaultBlockState());
                        setBlockFast(sections, minSectionIndex, wx, terrainH + trunkHeight + 1, wz, Blocks.SPRUCE_LEAVES.defaultBlockState());
                    }
                    if (mega) {
                        drawLeafCircleFast(sections, minSectionIndex, wx, wz, terrainH + trunkHeight - 7, 3, Blocks.SPRUCE_LEAVES.defaultBlockState(), startBlockX, startBlockZ);
                        drawLeafCircleFast(sections, minSectionIndex, wx, wz, terrainH + trunkHeight - 5, 3, Blocks.SPRUCE_LEAVES.defaultBlockState(), startBlockX, startBlockZ);
                    }
                    drawLeafCircleFast(sections, minSectionIndex, wx, wz, terrainH + trunkHeight - 3, 2, Blocks.SPRUCE_LEAVES.defaultBlockState(), startBlockX, startBlockZ);
                    drawLeafCircleFast(sections, minSectionIndex, wx, wz, terrainH + trunkHeight - 1, 1, Blocks.SPRUCE_LEAVES.defaultBlockState(), startBlockX, startBlockZ);
                } else if (species == 3) {
                    // old_growth_birch has tall birches like vanilla
                    boolean tallBirch = biomePath.contains("old_growth");
                    int trunkHeight = (tallBirch ? 7 : 5) + Math.abs(trunkMod % 2);
                    if (rootInChunk) {
                        for (int h = 1; h <= trunkHeight; h++) {
                            setBlockFast(sections, minSectionIndex, wx, terrainH + h, wz, Blocks.BIRCH_LOG.defaultBlockState());
                        }
                        setBlockFast(sections, minSectionIndex, wx, terrainH + trunkHeight + 1, wz, Blocks.BIRCH_LEAVES.defaultBlockState());
                    }
                    for (int ly = -1; ly <= 0; ly++) {
                        int radius = (ly == 0) ? 2 : 1;
                        drawLeafCircleFast(sections, minSectionIndex, wx, wz, terrainH + trunkHeight + ly, radius, Blocks.BIRCH_LEAVES.defaultBlockState(), startBlockX, startBlockZ);
                    }
                } else if (species == 4) {
                    // acacia: shorter trunk + flat wide canopy (savanna)
                    int trunkHeight = 4 + Math.abs(trunkMod % 2);
                    if (rootInChunk) {
                        for (int h = 1; h <= trunkHeight; h++) {
                            setBlockFast(sections, minSectionIndex, wx, terrainH + h, wz, Blocks.ACACIA_LOG.defaultBlockState());
                        }
                        setBlockFast(sections, minSectionIndex, wx, terrainH + trunkHeight + 1, wz, Blocks.ACACIA_LEAVES.defaultBlockState());
                    }
                    drawLeafCircleFast(sections, minSectionIndex, wx, wz, terrainH + trunkHeight, 3, Blocks.ACACIA_LEAVES.defaultBlockState(), startBlockX, startBlockZ);
                    drawLeafCircleFast(sections, minSectionIndex, wx, wz, terrainH + trunkHeight - 1, 3, Blocks.ACACIA_LEAVES.defaultBlockState(), startBlockX, startBlockZ);
                } else {
                    int trunkHeight = 4 + Math.abs(trunkMod % 2);
                    if (rootInChunk) {
                        for (int h = 1; h <= trunkHeight; h++) {
                            setBlockFast(sections, minSectionIndex, wx, terrainH + h, wz, Blocks.OAK_LOG.defaultBlockState());
                        }
                        setBlockFast(sections, minSectionIndex, wx, terrainH + trunkHeight + 2, wz, Blocks.OAK_LEAVES.defaultBlockState());
                    }
                    for (int ly = -1; ly <= 1; ly++) {
                        int radius = (ly == 0) ? 2 : 1;
                        drawLeafCircleFast(sections, minSectionIndex, wx, wz, terrainH + trunkHeight + ly, radius, Blocks.OAK_LEAVES.defaultBlockState(), startBlockX, startBlockZ);
                    }
                }
            }
        }
    }

    private static int treeSpeciesForBiome(String biomePath) {
        if (biomePath.contains("birch")) return 3;
        if (biomePath.contains("taiga") || biomePath.equals("grove")) return 2;
        if (biomePath.equals("forest") || biomePath.equals("dark_forest") || biomePath.equals("flower_forest")) return 1;
        if (biomePath.equals("savanna") || biomePath.equals("savanna_plateau")) return 4; // acacia
        if (biomePath.startsWith("windswept")) return 2; // sparse spruces (the rate is controlled by density)
        return 0;
    }

    private static float treeDensityForBiome(String biomePath) {
        if (biomePath.equals("plains") || biomePath.equals("meadow") || biomePath.equals("snowy_plains")) return 0.0f;
        // windswept hills are bare slopes - no trees (by request)
        if (biomePath.equals("windswept_hills") || biomePath.equals("windswept_gravelly_hills")) return 0.0f;
        // roughly half the original density: canopies must not merge into a solid band
        if (biomePath.equals("old_growth_pine_taiga") || biomePath.equals("old_growth_spruce_taiga")) return 0.10f;
        if (biomePath.contains("old_growth")) return 0.08f; // tall birches
        if (biomePath.equals("dark_forest")) return 0.12f;
        if (biomePath.contains("birch")) return 0.06f;
        if (biomePath.equals("flower_forest")) return 0.02f;
        if (biomePath.equals("windswept_forest")) return 0.04f;
        if (biomePath.startsWith("savanna")) return 0.012f;
        return 0.08f;
    }

    private static void setBlockFast(LevelChunkSection[] sections, int minSectionIndex, int worldX, int y, int worldZ, BlockState state) {
        int secIndex = (y >> 4) - minSectionIndex;
        if (secIndex < 0 || secIndex >= sections.length) return;

        LevelChunkSection section = sections[secIndex];
        if (section != null) {
            section.setBlockState(worldX & 15, y & 15, worldZ & 15, state);
        }
    }

    private static void drawLeafCircleFast(LevelChunkSection[] sections, int minSection, int centerX, int centerZ, int y, int radius, BlockState leafState, int startX, int startZ) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (Math.abs(dx) == radius && Math.abs(dz) == radius && radius > 1) continue;

                int targetWorldX = centerX + dx;
                int targetWorldZ = centerZ + dz;

                int localX = targetWorldX - startX;
                int localZ = targetWorldZ - startZ;
                if (localX >= 0 && localX < 16 && localZ >= 0 && localZ < 16) {
                    setBlockFast(sections, minSection, targetWorldX, y, targetWorldZ, leafState);
                }
            }
        }
    }
}
