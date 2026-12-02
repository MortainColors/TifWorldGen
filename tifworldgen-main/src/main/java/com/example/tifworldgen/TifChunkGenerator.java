package com.example.tifworldgen;

import com.example.tifworldgen.config.ConfigManager;
import com.example.tifworldgen.generators.*;
import com.example.tifworldgen.layers.ForestLayer;
import com.example.tifworldgen.layers.StructureLayer;
import com.example.tifworldgen.layers.WaterLayer;
import com.example.tifworldgen.layers.utils.HeightMapReader;
import com.example.tifworldgen.seasons.TifSeasonManager;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.registries.ForgeRegistries;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

public class TifChunkGenerator extends ChunkGenerator {
    private final GeneratorSettings settings;
    private final UndergroundLayerGenerator undergroundGenerator;
    private final UndergroundBiomeLayerGenerator undergroundBiomeGenerator;
    private final BiomeSource rawBiomeSource;

    private volatile HeightMapReader heightMapReader;
    private volatile WaterLayer waterLayer;
    private volatile ForestLayer forestLayer;
    private volatile StructureLayer structureLayer;

    private StructureLayerGenerator structureGenerator;
    private UndergroundStructureLayerGenerator undergroundStructureGenerator;


    private volatile long worldSeed = 0L;

    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();

    private final BiomeLayerGenerator biomeLayerGenerator;
    private final List<LayerGenerator> pipeline;

    public TifChunkGenerator(BiomeSource biomeSource, GeneratorSettings settings) {
        this(biomeSource, settings, new UndergroundLayerGenerator(), new UndergroundBiomeLayerGenerator());
    }

    private TifChunkGenerator(BiomeSource biomeSource, GeneratorSettings settings, UndergroundLayerGenerator undergroundGen, UndergroundBiomeLayerGenerator undergroundBiomeGen) {
        this(biomeSource, settings, undergroundGen, undergroundBiomeGen, new UndergroundBiomeSourceWrapper(biomeSource, undergroundBiomeGen));
    }

    private TifChunkGenerator(BiomeSource biomeSource, GeneratorSettings settings, UndergroundLayerGenerator undergroundGen, UndergroundBiomeLayerGenerator undergroundBiomeGen, UndergroundBiomeSourceWrapper wrapper) {
        super(wrapper);
        wrapper.setGenerator(this);

        this.rawBiomeSource = biomeSource;
        this.settings = settings;
        this.undergroundGenerator = undergroundGen;
        this.undergroundBiomeGenerator = undergroundBiomeGen;

        ConfigManager.load();

        String terrainMapName = ConfigManager.configData.terrainBuilder.buildFromMap;
        File fallbackHeightFile = FMLPaths.GAMEDIR.get().resolve(settings.tiffPath()).toFile();
        String finalHeightPath = resolveMapPath(terrainMapName, fallbackHeightFile.getAbsolutePath());

        String waterMapName = ConfigManager.configData.waterBuilder.buildFromMap;
        File fallbackWaterFile = FMLPaths.GAMEDIR.get().resolve(settings.waterTiffPath()).toFile();
        String finalWaterPath = resolveMapPath(waterMapName, fallbackWaterFile.getAbsolutePath());

        String biomeMapName = ConfigManager.configData.biomeBuilder.buildFromMap;
        File fallbackForestFile = FMLPaths.GAMEDIR.get().resolve(settings.forestTiffPath()).toFile();
        String finalForestPath = resolveMapPath(biomeMapName, fallbackForestFile.getAbsolutePath());

        this.heightMapReader = new HeightMapReader(
                terrainMapName,
                finalHeightPath
        );
        this.waterLayer = new WaterLayer(
                waterMapName.isEmpty() || "Nothing".equals(waterMapName) ? "Nothing" : waterMapName,
                finalWaterPath
        );
        this.forestLayer = new ForestLayer(
                biomeMapName,
                finalForestPath
        );
        syncForestScale();

        String structureMapName = ConfigManager.configData.structureBuilder.buildFromMap;
        File fallbackStructureFile = FMLPaths.GAMEDIR.get().resolve(settings.forestTiffPath()).toFile();
        String finalStructurePath = resolveMapPath(structureMapName, fallbackStructureFile.getAbsolutePath());

        this.structureLayer = new StructureLayer(
                structureMapName.isEmpty() || "Nothing".equals(structureMapName) ? "White Map" : structureMapName,
                finalStructurePath
        );

        this.structureGenerator = new StructureLayerGenerator(structureLayer, ConfigManager.configData.structureBuilder.rules);
        this.undergroundStructureGenerator = new UndergroundStructureLayerGenerator(this.structureLayer);

        this.biomeLayerGenerator = new BiomeLayerGenerator(this.heightMapReader, this.waterLayer, this.forestLayer, this.biomeSource);

        this.pipeline = List.of(
                new TerrainLayerGenerator(this.heightMapReader),
                new WaterLayerGenerator(this.waterLayer, this.heightMapReader),
                new SeaLevelLayerGenerator()
        );
    }






    private void syncForestScale() {
        if (this.heightMapReader == null) return;
        int heightW = this.heightMapReader.getTiffWidth();
        int heightH = this.heightMapReader.getTiffHeight();
        if (heightW <= 0) return;

        if (this.forestLayer != null) {
            int forestW = this.forestLayer.getTiffWidth();
            int forestH = this.forestLayer.getTiffHeight();
            if (forestW > 0 && forestH > 0) {
                this.forestLayer.setScale((double) heightW / forestW, (double) heightH / forestH);
            }
        }
        if (this.waterLayer != null) {
            int waterW = this.waterLayer.getTiffWidth();
            int waterH = this.waterLayer.getTiffHeight();
            if (waterW > 0 && waterH > 0) {
                this.waterLayer.setScale((double) heightW / waterW, (double) heightH / waterH);
            }
        }
    }

    private String resolveMapPath(String mapName, String defaultPath) {
        if (mapName == null || mapName.isEmpty() || "Nothing".equals(mapName)) return "";
        if (ConfigManager.configData != null && ConfigManager.configData.maps != null) {
            for (ConfigManager.CustomMap cm : ConfigManager.configData.maps) {
                if (mapName.equals(cm.name)) {
                    return cm.path == null || cm.path.isEmpty() ? defaultPath : cm.path;
                }
            }
        }
        return defaultPath;
    }

    private volatile long lastConfigCheckMs = 0L;

    private void maybeUpdateReaders() {
        long now = System.currentTimeMillis();
        if (now - lastConfigCheckMs < 1000L) return;
        synchronized (this) {
            now = System.currentTimeMillis();
            if (now - lastConfigCheckMs < 1000L) return;
            lastConfigCheckMs = now;
            updateReadersIfNeeded();
        }
    }

    public ColumnData getColumnData(int x, int z) {
        maybeUpdateReaders();

        if (this.heightMapReader != null && this.heightMapReader.isOutOfBounds(x, z)) {
            return new ColumnData(getMinY() - 10);
        }

        ColumnData data = new ColumnData(0);
        for (LayerGenerator layerGenerator : pipeline) {
            layerGenerator.processColumn(x, z, data);
        }
        return data;
    }

    private boolean isHeightDataReady() {
        return this.heightMapReader != null && this.heightMapReader.isReady();
    }

    /** Underground layout is RELATIVE to the map's minimum surface height:
     *  the underground spans UNDERGROUND_DEPTH blocks below terrain minY
     *  (top DEEPSLATE_DEPTH-of-it stone, bottom part deepslate) with a
     *  BEDROCK_LAYERS-layer bedrock floor at the very bottom. Below the
     *  floor is plain void. Example: minY 64 -> floor at Y -64 (64 stone +
     *  64 deepslate); minY 0 -> floor at Y -128. */
    public static final int UNDERGROUND_DEPTH = 128;
    public static final int DEEPSLATE_DEPTH = 64;
    public static final int BEDROCK_LAYERS = 4;
    /** Vertical size of the noisy stone/deepslate transition band (+/- half of it). */
    public static final int DEEPSLATE_BLEND = 12;

    public static int getUndergroundFloorY(int worldMinY) {
        int terrainMinY = (ConfigManager.configData != null && ConfigManager.configData.terrainBuilder != null)
                ? ConfigManager.configData.terrainBuilder.minY
                : worldMinY + UNDERGROUND_DEPTH;
        return Math.max(worldMinY, terrainMinY - UNDERGROUND_DEPTH);
    }

    /** Deterministic hash noise in [0, 1) for a block position. */
    private static double blockNoise(int x, int y, int z) {
        long hash = Mth.getSeed(x, y, z);
        return ((hash >>> 16) & 0xFFFFL) / 65536.0;
    }

    /** Bedrock height of a column (1..BEDROCK_LAYERS): the bottom layer is
     *  always solid bedrock, the layers above fade out per column with
     *  deterministic noise - the classic jagged vanilla bedrock floor. */
    public static int bedrockHeightAt(int blockX, int blockZ) {
        return 1 + (int) (blockNoise(blockX, 0, blockZ) * BEDROCK_LAYERS);
    }

    /** Stone vs deepslate with a natural noisy transition instead of a flat
     *  line: always deepslate below the band, always stone above it, and a
     *  coarse blob noise + fine dither blend across DEEPSLATE_BLEND blocks
     *  around deepslateTopY. */
    public static boolean isDeepslateAt(int blockX, int y, int blockZ, int deepslateTopY) {
        int half = DEEPSLATE_BLEND / 2;
        if (y <= deepslateTopY - half) return true;
        if (y >= deepslateTopY + half) return false;
        double factor = (deepslateTopY + half - y) / (double) DEEPSLATE_BLEND;
        double blob = blockNoise(blockX >> 3, y >> 3, blockZ >> 3) * 0.20; // coarse blobs
        double dither = blockNoise(blockX, y, blockZ) * 0.10;              // fine grain
        return (factor * 0.70 + blob + dither) > 0.5;
    }

    /** DH pregen simulation mode (per thread): fill only the near-surface part
     *  of the chunk instead of the full stone body - the LOD never looks at
     *  deep blocks, so this massively speeds up simulated chunk building. */
    public static final ThreadLocal<Boolean> SURFACE_ONLY_SIMULATION = ThreadLocal.withInitial(() -> Boolean.FALSE);

    @Override
    public CompletableFuture<ChunkAccess> fillFromNoise(Executor executor, Blender blender, RandomState randomState, StructureManager structureManager, ChunkAccess chunk) {
        return CompletableFuture.supplyAsync(() -> {
            if (!isHeightDataReady()) {
                maybeUpdateReaders();
                if (!isHeightDataReady()) {
                    throw new IllegalStateException("[TIFWORLDGEN] Heightmap reader not ready - chunk " + chunk.getPos() + " left ungenerated for retry");
                }
            }
            try {
            int minX = chunk.getPos().getMinBlockX();
            int minZ = chunk.getPos().getMinBlockZ();

            ColumnData[][] chunkData = new ColumnData[16][16];
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    chunkData[x][z] = getColumnData(minX + x, minZ + z);
                }
            }

            int minY = getMinY();
            int fillFloorY = getUndergroundFloorY(minY);
            // material boundaries are anchored to the real underground floor
            // even when the DH simulation raises the fill floor
            final int realFloorY = fillFloorY;
            // DH pregen simulation: the LOD only needs the top blocks, so the
            // stone body is not filled all the way down to the world floor -
            // only ~8 blocks below the lowest surface of the chunk.
            if (SURFACE_ONLY_SIMULATION.get()) {
                int minTop = Integer.MAX_VALUE;
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        ColumnData col = chunkData[x][z];
                        if (col.finalHeight < minY) continue;
                        // water beds are already carved into finalHeight
                        int top = col.finalHeight;
                        if (top < minTop) minTop = top;
                    }
                }
                if (minTop != Integer.MAX_VALUE) fillFloorY = Math.max(fillFloorY, minTop - 8);
            }
            int maxHeight = minY + getGenDepth() - 1;
            int seaLevel = ConfigManager.configData.waterBuilder.seaLevel;
            LevelChunkSection[] sections = chunk.getSections();

            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState water = Blocks.WATER.defaultBlockState();
            // Underground column (relative to the floor): jagged bedrock at the
            // very bottom (fading per column), then deepslate with a noisy
            // transition band, then stone up to the surface. Placed here so it
            // exists even with caves disabled.
            BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
            BlockState deepslate = Blocks.DEEPSLATE.defaultBlockState();
            int deepslateTopY = realFloorY + DEEPSLATE_DEPTH - 1;

            for (int secIdx = 0; secIdx < sections.length; secIdx++) {
                LevelChunkSection section = sections[secIdx];
                if (section == null) continue;

                int secMinY = chunk.getSectionYFromSectionIndex(secIdx) << 4;
                int secMaxY = secMinY + 15;

                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        ColumnData col = chunkData[x][z];

                        if (col.finalHeight < minY) continue;

                        // water beds are already carved into finalHeight by the
                        // water layer; the water surface is col.waterLevel
                        int height = Math.min(maxHeight, col.finalHeight);
                        int stoneTop = Math.max(minY - 1, height);
                        int waterTop = col.isWater
                                ? Math.min(maxHeight, Math.max(col.waterLevel, seaLevel))
                                : Math.min(maxHeight, seaLevel);

                        if (waterTop < stoneTop) waterTop = stoneTop;

                        if (secMinY > Math.max(stoneTop, waterTop)) continue;

                        // below the underground floor is void - stone is filled only from it upward
                        int startY = Math.max(secMinY, fillFloorY);
                        int endY = Math.min(secMaxY, Math.max(stoneTop, waterTop));

                        for (int y = startY; y <= endY; y++) {
                            if (y <= stoneTop) {
                                BlockState solid;
                                int relFloor = y - realFloorY;
                                if (relFloor < bedrockHeightAt(minX + x, minZ + z)) {
                                    // jagged bedrock floor: 1..BEDROCK_LAYERS per column
                                    solid = bedrock;
                                } else if (y <= deepslateTopY + DEEPSLATE_BLEND
                                        && isDeepslateAt(minX + x, y, minZ + z, deepslateTopY)) {
                                    solid = deepslate;
                                } else {
                                    solid = stone;
                                }
                                section.setBlockState(x, y & 15, z & 15, solid, false);
                            } else {
                                section.setBlockState(x, y & 15, z & 15, water, false);
                            }
                        }
                    }
                }
            }

            // LEAK PATCH: a water block at level Y must never look at AIR in
            // an adjacent LAND column at the same level (it would pour out).
            // For every water column, the 4 in-chunk land neighbors whose top
            // solid block sits below the water level get dirt filled up to
            // level-1 and a grass block at the level itself. (Neighbors in
            // other chunks are handled by the shore seal in the water layer.)
            BlockState patchGrass = Blocks.GRASS_BLOCK.defaultBlockState();
            BlockState patchDirt = Blocks.DIRT.defaultBlockState();
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    ColumnData col = chunkData[x][z];
                    if (!col.isWater) continue;
                    int level = Math.min(maxHeight, Math.max(col.waterLevel, seaLevel));
                    if (level <= col.finalHeight) continue;

                    int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                    for (int[] d : dirs) {
                        int nx = x + d[0];
                        int nz = z + d[1];
                        if (nx < 0 || nx > 15 || nz < 0 || nz > 15) continue;
                        ColumnData nb = chunkData[nx][nz];
                        if (nb.isWater) continue;
                        if (nb.finalHeight >= level || nb.finalHeight < minY) continue;

                        int secIdx = (level >> 4) - chunk.getMinSection();
                        LevelChunkSection sec = sections[secIdx];
                        if (sec == null) continue;
                        // dirt pillar up to just below the level, grass on top
                        for (int y = nb.finalHeight + 1; y < level; y++) {
                            int sIdx = (y >> 4) - chunk.getMinSection();
                            if (sIdx < 0 || sIdx >= sections.length || sections[sIdx] == null) continue;
                            if (sections[sIdx].getBlockState(nx, y & 15, nz & 15).isAir()) {
                                sections[sIdx].setBlockState(nx, y & 15, nz & 15, patchDirt, false);
                            }
                        }
                        if (sec.getBlockState(nx, level & 15, nz & 15).isAir()) {
                            sec.setBlockState(nx, level & 15, nz & 15, patchGrass, false);
                        }
                    }
                }
            }

            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    ColumnData col = chunkData[x][z];
                    if (col.finalHeight < minY) continue;

                    int stoneTopY = Math.max(minY - 1, Math.min(maxHeight, col.finalHeight));
                    int waterSurface = col.isWater
                            ? Math.max(stoneTopY, Math.min(maxHeight, Math.max(col.waterLevel, seaLevel)))
                            : Math.max(stoneTopY, Math.min(maxHeight, seaLevel));

                    chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG).update(x, waterSurface, z, stone);
                    chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG).update(x, stoneTopY, z, stone);
                }
            }

            return chunk;
            } catch (Throwable e) {
                System.err.println("[TIFWORLDGEN] Failed to generate chunk " + chunk.getPos() + " - using flat fallback terrain: " + e);
                e.printStackTrace();
                fillFlatFallback(chunk);
                return chunk;
            }
        }, executor);
    }

    private void fillFlatFallback(ChunkAccess chunk) {
        int minY = getUndergroundFloorY(getMinY());
        int top = Math.min(getMinY() + getGenDepth() - 1, minY + 40);
        BlockState stone = Blocks.STONE.defaultBlockState();
        LevelChunkSection[] sections = chunk.getSections();
        for (int secIdx = 0; secIdx < sections.length; secIdx++) {
            LevelChunkSection section = sections[secIdx];
            if (section == null) continue;
            int secMinY = chunk.getSectionYFromSectionIndex(secIdx) << 4;
            if (secMinY > top) break;
            for (int y = Math.max(secMinY, minY); y <= Math.min(top, secMinY + 15); y++) {
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        section.setBlockState(x, y & 15, z & 15, stone, false);
                    }
                }
            }
        }
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG).update(x, top, z, stone);
                chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG).update(x, top, z, stone);
            }
        }
    }

    @Override
    public CompletableFuture<ChunkAccess> createBiomes(Executor executor, RandomState randomState, Blender blender, StructureManager structureManager, ChunkAccess chunk) {
        return CompletableFuture.supplyAsync(() -> {
            if (!isHeightDataReady()) {
                throw new IllegalStateException("[TIFWORLDGEN] Heightmap reader not ready - biomes for chunk " + chunk.getPos() + " left for retry");
            }
            try {
            int minX = chunk.getPos().getMinBlockX();
            int minZ = chunk.getPos().getMinBlockZ();

            int[][] surfaceHeights = new int[16][16];
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    surfaceHeights[x][z] = getColumnData(minX + x, minZ + z).finalHeight;
                }
            }

            @SuppressWarnings("unchecked")
            Holder<Biome>[] surfaceBiomeCache = new Holder[16];

            // The wrapper is called only for underground cells and the fallback -
            // surface cells skip it (they use surfaceBiomeCache). The fallback holder
            // is computed once per chunk, not 16k times.
            final UndergroundBiomeSourceWrapper undergroundSource = (UndergroundBiomeSourceWrapper) this.biomeSource;
            final net.minecraft.world.level.biome.Climate.Sampler climateSampler = randomState.sampler();
            final Holder<Biome> fallbackBiome = undergroundSource.getNoiseBiomeWithSurface(
                    minX >> 2, (surfaceHeights[0][0] + 2) >> 2, minZ >> 2, climateSampler, surfaceHeights[0][0]);
            final int undergroundFloor = getUndergroundFloorY(getMinY());

            chunk.fillBiomesFromNoise((biomeX, biomeY, biomeZ, sampler) -> {
                int blockY = biomeY << 2;
                int localX = (biomeX << 2) & 15;
                int localZ = (biomeZ << 2) & 15;

                int surfaceY = surfaceHeights[localX][localZ];

                if (blockY < surfaceY - 12) {
                    if (blockY < undergroundFloor) {
                        return this.biomeLayerGenerator.getVoidBiome(fallbackBiome);
                    }
                    return undergroundSource.getNoiseBiomeWithSurface(biomeX, biomeY, biomeZ, sampler, surfaceY);
                }

                int cacheIdx = ((localX >> 2) << 2) + (localZ >> 2);
                if (surfaceBiomeCache[cacheIdx] == null) {
                    int blockX = minX + localX + 2;
                    int blockZ = minZ + localZ + 2;
                    surfaceBiomeCache[cacheIdx] = this.biomeLayerGenerator.getBiome(blockX, blockZ, fallbackBiome);
                }

                return surfaceBiomeCache[cacheIdx];
            }, randomState.sampler());

            return chunk;
            } catch (Throwable e) {
                System.err.println("[TIFWORLDGEN] Failed to assign biomes for chunk " + chunk.getPos() + " - using vanilla biomes: " + e);
                e.printStackTrace();
                chunk.fillBiomesFromNoise((bx, by, bz, sampler) -> this.biomeSource.getNoiseBiome(bx, by, bz, sampler), randomState.sampler());
                return chunk;
            }
        }, executor);
    }

    private void setSurfaceBlock(ChunkAccess chunk, BlockPos pos, BlockState state, boolean directWrite) {
        if (!directWrite) {
            chunk.setBlockState(pos, state, false);
            return;
        }
        int secIndex = chunk.getSectionIndex(pos.getY());
        net.minecraft.world.level.chunk.LevelChunkSection[] secs = chunk.getSections();
        if (secIndex < 0 || secIndex >= secs.length) return;
        net.minecraft.world.level.chunk.LevelChunkSection sec = secs[secIndex];
        if (sec != null) sec.setBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, state);
    }

    public static double computeRockFactor(int surfaceY) {
        int rockLine = ConfigManager.configData.terrainBuilder.slopeRockLineY;
        if (rockLine <= -999998) return 0.0;
        int blend = Math.max(1, ConfigManager.configData.terrainBuilder.slopeRockBlendY);
        return Math.max(0.0, Math.min(1.0, (surfaceY - (double) rockLine) / blend));
    }

    public static double computeSlopeThreshold(int surfaceY) {
        int angleDeg = Math.max(1, Math.min(89, ConfigManager.configData.terrainBuilder.slopeAngleDeg));
        return Math.tan(Math.toRadians(angleDeg)) * (1.0 - computeRockFactor(surfaceY));
    }

    @Override
    public void buildSurface(WorldGenRegion region, StructureManager structureManager, RandomState randomState, ChunkAccess chunk) {
        try {
            applySurfaceToChunk(chunk, false);
        } catch (Exception e) {
            System.err.println("[TIFWORLDGEN] Failed to build surface for chunk " + chunk.getPos() + " (chunk left as stone): " + e);
            e.printStackTrace();
        }
    }

    public void applySurfaceToChunk(ChunkAccess chunk) {
        applySurfaceToChunk(chunk, false);
    }

    /** Visible surface height of a column: the water level for water
     *  columns (the carved bed is hidden underwater), the terrain height
     *  for land. Used for slope comparisons at shorelines. */
    private static int surfaceHeightOf(ColumnData c) {
        return c.isWater ? c.waterLevel : c.finalHeight;
    }

    public void applySurfaceToChunk(ChunkAccess chunk, boolean directWrite) {
        applySurfaceToChunk(chunk, directWrite, TifSeasonManager.getPermanentSnowLineY());
    }

    /**
     * @param freezeLineY freeze line for snow placement; real generation
     *                    uses the permanent line (stable snow base), the DH pregen
     *                    overrides it with the current seasonal line so the LOD
     *                    visually matches what the player sees (Serene Seasons + SRM).
     */
    public void applySurfaceToChunk(ChunkAccess chunk, boolean directWrite, int freezeLineY) {
    int minX = chunk.getPos().getMinBlockX();
    int minZ = chunk.getPos().getMinBlockZ();
    int minY = getMinY();
    int maxHeight = minY + getGenDepth() - 1;
    int seaLevel = ConfigManager.configData.waterBuilder.seaLevel;


    BlockState slopeState = Blocks.STONE.defaultBlockState();
    Block slopeBlock = ForgeRegistries.BLOCKS.getValue(ResourceLocation.tryParse(ConfigManager.configData.terrainBuilder.slopeBlock));
    if (slopeBlock != null) slopeState = slopeBlock.defaultBlockState();

    BlockState slopeUnderState = Blocks.STONE.defaultBlockState();
    Block slopeUnderBlock = ForgeRegistries.BLOCKS.getValue(ResourceLocation.tryParse(ConfigManager.configData.terrainBuilder.slopeUnderBlock));
    if (slopeUnderBlock != null) slopeUnderState = slopeUnderBlock.defaultBlockState();

    BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

    boolean[][] steepMask = new boolean[16][16];
    for (int x = 0; x < 16; x++) {
        for (int z = 0; z < 16; z++) {
            ColumnData c = getColumnData(minX + x, minZ + z);
            if (c.finalHeight < minY || c.isWater) continue;
            int h = c.finalHeight;
            long eh = (long)(minX + x) * 341873128712L + (long)(minZ + z) * 132897987541L;
            eh ^= eh >>> 13; eh *= 0x5BD1E995L; eh ^= eh >>> 15;
            double jit = (eh & 0xFFFFL) / 65535.0 * 1.5;
            double thr = computeSlopeThreshold(h) + jit * (1.0 - computeRockFactor(h));
            // compare against the water SURFACE for water neighbors, not the
            // carved bed - otherwise gentle lake shores would turn to rock
            steepMask[x][z] = Math.abs(surfaceHeightOf(getColumnData(minX + x + 1, minZ + z)) - h) > thr
                    || Math.abs(surfaceHeightOf(getColumnData(minX + x - 1, minZ + z)) - h) > thr
                    || Math.abs(surfaceHeightOf(getColumnData(minX + x, minZ + z + 1)) - h) > thr
                    || Math.abs(surfaceHeightOf(getColumnData(minX + x, minZ + z - 1)) - h) > thr;
        }
    }

    for (int x = 0; x < 16; x++) {
        for (int z = 0; z < 16; z++) {
            int worldX = minX + x;
            int worldZ = minZ + z;
            ColumnData col = getColumnData(worldX, worldZ);

            if (col.finalHeight < minY) continue;
            int clampedFinal = Math.min(maxHeight, Math.max(minY, col.finalHeight));
            if (clampedFinal < minY) continue;

            // water beds are already carved into finalHeight by the water layer
            int topSolidY = Math.max(minY, clampedFinal);

            int quartY = Mth.clamp((topSolidY + 2) >> 2, chunk.getMinSection() << 2, ((chunk.getMinSection() + chunk.getSections().length) << 2) - 1);
            String biomePath = chunk.getNoiseBiome(x >> 2, quartY, z >> 2)
                    .unwrapKey().map(key -> key.location().getPath()).orElse("");

            BlockState biomeSurface = null;
            BlockState biomeUnder = null;
            boolean snowLayer = false;
            if (biomePath.equals("old_growth_pine_taiga") || biomePath.equals("old_growth_spruce_taiga")) {
                // mega taiga: podzol + coarse dirt - the reddish-brown floor is
                // its typical trait (distinguishes it from regular taiga in LOD too)
                biomeSurface = Blocks.PODZOL.defaultBlockState();
                biomeUnder = Blocks.COARSE_DIRT.defaultBlockState();
            } else if (biomePath.contains("desert")) {
                biomeSurface = Blocks.SAND.defaultBlockState();
                biomeUnder = Blocks.SANDSTONE.defaultBlockState();
            } else if (biomePath.equals("beach") || biomePath.equals("snowy_beach")) {
                biomeSurface = Blocks.SAND.defaultBlockState();
                biomeUnder = Blocks.SAND.defaultBlockState();
            } else if (biomePath.startsWith("badlands")) {
                biomeSurface = Blocks.TERRACOTTA.defaultBlockState();
                biomeUnder = Blocks.TERRACOTTA.defaultBlockState();
            } else if (biomePath.equals("stony_shore") || biomePath.equals("stony_peaks")
                    || biomePath.equals("jagged_peaks")) {
                biomeSurface = Blocks.STONE.defaultBlockState();
                biomeUnder = Blocks.STONE.defaultBlockState();
            } else if (biomePath.equals("frozen_peaks")) {
                biomeSurface = Blocks.PACKED_ICE.defaultBlockState();
                biomeUnder = Blocks.STONE.defaultBlockState();
            } else if (biomePath.equals("snowy_slopes")) {
                biomeSurface = Blocks.SNOW_BLOCK.defaultBlockState();
                biomeUnder = Blocks.STONE.defaultBlockState();
            } else if (biomePath.equals("windswept_gravelly_hills")) {
                biomeSurface = Blocks.GRAVEL.defaultBlockState();
                biomeUnder = Blocks.DIRT.defaultBlockState();
            } else if (biomePath.equals("mangrove_swamp")) {
                biomeSurface = Blocks.MUD.defaultBlockState();
                biomeUnder = Blocks.MUDDY_MANGROVE_ROOTS.defaultBlockState();
            } else if (biomePath.equals("mushroom_fields")) {
                biomeSurface = Blocks.MYCELIUM.defaultBlockState();
                biomeUnder = Blocks.DIRT.defaultBlockState();
            } else if (biomePath.startsWith("snowy") || biomePath.equals("grove")
                    || biomePath.equals("frozen_peaks") || biomePath.equals("jagged_peaks")
                    || biomePath.equals("snowy_slopes")) {
                snowLayer = true;
            }

            pos.set(x, topSolidY, z);
            BlockState currentState = chunk.getBlockState(pos);
            if (currentState.is(Blocks.STONE) || currentState.is(Blocks.DEEPSLATE)) {

                boolean isSteep = steepMask[x][z];
                if (isSteep) {
                    int stoneNeighbors = 0;
                    for (int dx = -1; dx <= 1; dx++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            int nx = x + dx, nz = z + dz;
                            if (nx >= 0 && nx < 16 && nz >= 0 && nz < 16 && steepMask[nx][nz]) stoneNeighbors++;
                        }
                    }
                    if (stoneNeighbors < 3) isSteep = false;
                }

                boolean rockColumn;
                if (col.isWater || clampedFinal < seaLevel) {
                    setSurfaceBlock(chunk, pos, col.surfaceBlock, directWrite);
                    rockColumn = false;
                } else if (isSteep) {
                    setSurfaceBlock(chunk, pos, slopeState, directWrite);
                    rockColumn = true;
                } else {
                    setSurfaceBlock(chunk, pos, biomeSurface != null ? biomeSurface : col.surfaceBlock, directWrite);
                    rockColumn = false;
                }

                // Snow via two paths: (1) a snowy-family biome from the rules,
                // (2) above the freeze line. Real generation passes the
                // permanent line (highest of the season config), the DH pregen
                // the current seasonal one, so the LOD matches the visible world.
                boolean freezeLineSnow = topSolidY >= freezeLineY;
                if ((snowLayer || freezeLineSnow) && topSolidY < maxHeight && !col.isWater) {
                    pos.set(x, topSolidY + 1, z);
                    if (chunk.getBlockState(pos).isAir()) {
                        setSurfaceBlock(chunk, pos, Blocks.SNOW.defaultBlockState(), directWrite);
                    }
                    pos.set(x, topSolidY, z);
                }

                int underDepth = rockColumn ? 6 : 4;
                BlockState underReplacement = rockColumn ? slopeUnderState : (biomeUnder != null ? biomeUnder : col.underBlock);
                for (int i = 1; i <= underDepth; i++) {
                    int y = topSolidY - i;
                    if (y >= minY) {
                        pos.set(x, y, z);
                        BlockState subState = chunk.getBlockState(pos);
                        if (subState.is(Blocks.STONE) || subState.is(Blocks.DEEPSLATE)) {
                            setSurfaceBlock(chunk, pos, underReplacement, directWrite);
                        } else {
                            break;
                        }
                    }
                }
            }
        }
    }
}

    @Override
    public void applyCarvers(WorldGenRegion region, long seed, RandomState randomState, BiomeManager biomeManager, StructureManager structureManager, ChunkAccess chunk, GenerationStep.Carving carvingStep) {
        if (carvingStep == GenerationStep.Carving.AIR) {
            if (ConfigManager.configData.undergroundBuilder == null || !ConfigManager.configData.undergroundBuilder.generateCaves) {
                return;
            }
            try {
                this.undergroundGenerator.generate(chunk, randomState.router(), this, seed, structureManager);
            } catch (Exception e) {
                System.err.println("[TIFWORLDGEN] Failed to carve caves for chunk " + chunk.getPos() + " (caves skipped): " + e);
                e.printStackTrace();
            }
        }
    }

    @Override
    public void applyBiomeDecoration(WorldGenLevel level, ChunkAccess chunk, StructureManager structureManager) {
        this.worldSeed = level.getSeed();
        try {
            super.applyBiomeDecoration(level, chunk, structureManager);
        } catch (Exception e) {
            System.err.println("[TIFWORLDGEN] Failed to decorate chunk " + chunk.getPos() + " (decorations skipped, chunk kept): " + e);
            e.printStackTrace();
        }
        try {
            this.undergroundBiomeGenerator.decorateUndergroundBiomes(chunk, this, getUndergroundFloorY(getMinY()), level.getSeed());
        } catch (Exception e) {
            System.err.println("[TIFWORLDGEN] Failed underground biome decoration for chunk " + chunk.getPos() + ": " + e);
            e.printStackTrace();
        }
    }

    @Override
    public NoiseColumn getBaseColumn(int x, int z, LevelHeightAccessor heightAccessor, RandomState randomState) {
        ColumnData col = getColumnData(x, z);
        int minY = getMinY();
        int maxHeight = minY + getGenDepth() - 1;
        int seaLevel = getSeaLevel();

        int clampedFinal = Mth.clamp(col.finalHeight, minY, maxHeight);
        // beds are carved into finalHeight; the water surface is waterLevel
        int stoneTop = Math.max(minY - 1, clampedFinal);
        int clampedWater = col.isWater
                ? Math.max(stoneTop, Mth.clamp(Math.max(col.waterLevel, seaLevel), minY, maxHeight))
                : Mth.clamp(seaLevel, minY, maxHeight);

        int topY = Math.max(stoneTop, clampedWater);
        int generationHeight = Math.max(0, topY - minY + 1);
        BlockState[] states = new BlockState[generationHeight];

        for (int y = 0; y < generationHeight; y++) {
            int worldY = minY + y;
            if (worldY < getUndergroundFloorY(minY)) {
                states[y] = Blocks.AIR.defaultBlockState();
            } else if (worldY <= stoneTop) {
                states[y] = Blocks.STONE.defaultBlockState();
            } else if (col.isWater && worldY <= clampedWater) {
                states[y] = Blocks.WATER.defaultBlockState();
            } else {
                states[y] = Blocks.AIR.defaultBlockState();
            }
        }
        return new NoiseColumn(minY, states);
    }

    @Override
    public int getBaseHeight(int x, int z, Heightmap.Types types, LevelHeightAccessor heightAccessor, RandomState randomState) {
        ColumnData col = getColumnData(x, z);
        int minY = getMinY();
        int maxHeight = minY + getGenDepth() - 1;

        int targetHeight;
        if (types == Heightmap.Types.OCEAN_FLOOR || types == Heightmap.Types.OCEAN_FLOOR_WG) {
            // the carved bed
            targetHeight = col.finalHeight;
        } else {
            int seaLevel = getSeaLevel();
            targetHeight = col.isWater ? Math.max(col.waterLevel, seaLevel) : col.finalHeight;
        }

        return Mth.clamp(targetHeight, minY, maxHeight);
    }

    @Override protected Codec<? extends ChunkGenerator> codec() { return CODEC; }

    public record GeneratorSettings(String tiffPath, String waterTiffPath, String forestTiffPath, int minY, int height) {
        public static final Codec<GeneratorSettings> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.STRING.fieldOf("tiff_path").forGetter(GeneratorSettings::tiffPath),
                Codec.STRING.fieldOf("water_tiff_path").forGetter(GeneratorSettings::waterTiffPath),
                Codec.STRING.fieldOf("forest_tiff_path").forGetter(GeneratorSettings::forestTiffPath),
                Codec.INT.fieldOf("min_y").forGetter(GeneratorSettings::minY),
                Codec.INT.fieldOf("height").forGetter(GeneratorSettings::height)
        ).apply(instance, GeneratorSettings::new));
    }

    public static final Codec<TifChunkGenerator> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            BiomeSource.CODEC.fieldOf("biome_source").forGetter(gen -> gen.rawBiomeSource),
            GeneratorSettings.CODEC.fieldOf("settings").forGetter(gen -> gen.settings)
    ).apply(instance, TifChunkGenerator::new));

    @Override public int getMinY() {
        // We report the underground floor (terrain minY - UNDERGROUND_DEPTH) as
        // the generator bottom. Vanilla piece code (StructurePiecesBuilder.moveBelowSeaLevel)
        // picks the depth from [minY + height, seaLevel] - in a 4064-block tall
        // world strongholds/mineshafts would otherwise fall up to 2000 blocks
        // below the floor. Terrain is generated only down to the floor anyway
        // (getUndergroundFloorY), so this breaks nothing.
        return getUndergroundFloorY(settings.minY());
    }
    @Override public int getGenDepth() { return settings.height(); }
    @Override public int getSeaLevel() {
        int cfg = (ConfigManager.configData != null && ConfigManager.configData.waterBuilder != null)
                ? ConfigManager.configData.waterBuilder.seaLevel : 63;
        // Vanilla structures (mineshafts etc.) are anchored relative to sea
        // level (moveBelowSeaLevel). A low seaLevel from config (e.g. 0 for a
        // map without oceans) would push them below the underground floor,
        // where the clamp removes them. With a vanilla underground layout we
        // report the safe vanilla level; water generation reads the config directly.
        if (cfg < 63 && getUndergroundFloorY(getMinY()) > getMinY()) {
            return 63;
        }
        return cfg;
    }

    @Override
    public void createStructures(RegistryAccess registryAccess, ChunkGeneratorStructureState structureState, StructureManager structureManager, ChunkAccess chunk, StructureTemplateManager templateManager) {
        this.worldSeed = structureState.getLevelSeed();

        // Vanilla structures (strongholds, villages, outposts...) only within
        // the height map - outside it is void, nothing belongs there.
        if (this.heightMapReader != null && this.heightMapReader.isOutOfBounds(
                chunk.getPos().getMiddleBlockX(), chunk.getPos().getMiddleBlockZ())) {
            return;
        }

        try {
            super.createStructures(registryAccess, structureState, structureManager, chunk, templateManager);

            // Underground floor: a structure must not reach below it (void).
            // Mineshafts/strongholds anchor deep in the plugins - starts
            // entirely below the floor are removed.
            int undergroundFloor = getUndergroundFloorY(getMinY());
            for (var entry : chunk.getAllStarts().entrySet()) {
                var start = entry.getValue();
                if (start != null && start.isValid() && start.getBoundingBox().minY() < undergroundFloor) {
                    chunk.setStartForStructure(entry.getKey(), net.minecraft.world.level.levelgen.structure.StructureStart.INVALID_START);
                }
            }

            this.structureGenerator.filterStructures(chunk);
            this.undergroundStructureGenerator.filterUndergroundStructures(chunk);
        } catch (Exception e) {
            System.err.println("[TIFWORLDGEN] Failed to process structures for chunk " + chunk.getPos() + ": " + e);
            e.printStackTrace();
        }
    }

    @Override
    public void spawnOriginalMobs(WorldGenRegion region) {
        try {
            ChunkPos center = region.getCenter();
            Holder<Biome> biome = region.getBiome(center.getWorldPosition().atY(region.getMaxBuildHeight() - 1));
            WorldgenRandom random = new WorldgenRandom(new LegacyRandomSource(RandomSupport.generateUniqueSeed()));
            random.setDecorationSeed(region.getSeed(), center.getMinBlockX(), center.getMinBlockZ());
            NaturalSpawner.spawnMobsForChunkGeneration(region, biome, center, random);
        } catch (Exception e) {
            System.err.println("[TIFWORLDGEN] Failed to spawn mobs for chunk " + region.getCenter() + ": " + e);
            e.printStackTrace();
        }
    }
    @Override public void addDebugScreenInfo(List<String> list, RandomState randomState, BlockPos pos) {}

    public List<LayerGenerator> getPipeline() { return this.pipeline; }
    public ForestLayer getForestLayer() { return this.forestLayer; }
    public HeightMapReader getHeightMapReader() { return this.heightMapReader; }
    public WaterLayer getWaterLayer() { return this.waterLayer; }
    public StructureLayer getStructureLayer() { return this.structureLayer; }
    public UndergroundLayerGenerator getUndergroundGenerator() { return this.undergroundGenerator; }
    public UndergroundBiomeLayerGenerator getUndergroundBiomeGenerator() { return this.undergroundBiomeGenerator; }

    public void close() {
        try {
            if (this.heightMapReader != null) this.heightMapReader.close();
            if (this.waterLayer != null) this.waterLayer.close();
            if (this.forestLayer != null) this.forestLayer.close();
            if (this.structureLayer != null) this.structureLayer.close();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public Holder<Biome> getSurfaceBiomeAt(int blockX, int blockZ, Holder<Biome> fallback) {
        if (this.biomeLayerGenerator != null) {
            return this.biomeLayerGenerator.getBiome(blockX, blockZ, fallback);
        }
        return fallback;
    }

    public Holder<Biome> getVoidBiome(Holder<Biome> fallback) {
        return this.biomeLayerGenerator != null ? this.biomeLayerGenerator.getVoidBiome(fallback) : fallback;
    }

    public int getRuleForestType(int blockX, int blockZ) {
        return this.biomeLayerGenerator != null ? this.biomeLayerGenerator.getRuleForestType(blockX, blockZ) : 0;
    }

    public static class UndergroundBiomeSourceWrapper extends BiomeSource {
        private final BiomeSource delegate;
        private final UndergroundBiomeLayerGenerator undergroundBiomeGen;
        private TifChunkGenerator generator;
        private final Map<ResourceKey<Biome>, Holder<Biome>> biomeHoldersCache = new ConcurrentHashMap<>();

        public UndergroundBiomeSourceWrapper(BiomeSource delegate, UndergroundBiomeLayerGenerator undergroundBiomeGen) {
            this.delegate = delegate;
            this.undergroundBiomeGen = undergroundBiomeGen;
        }

        public void setGenerator(TifChunkGenerator generator) {
            this.generator = generator;
        }

        @Override
        protected Codec<? extends BiomeSource> codec() {
            return Codec.unit(this.delegate);
        }

        @Override
        protected java.util.stream.Stream<Holder<Biome>> collectPossibleBiomes() {
            return delegate.possibleBiomes().stream();
        }

        @Override
        public Holder<Biome> getNoiseBiome(int quartX, int quartY, int quartZ, net.minecraft.world.level.biome.Climate.Sampler sampler) {
            int blockX = quartX << 2;
            int blockZ = quartZ << 2;
            int surfaceY = 64;
            if (this.generator != null) {
                surfaceY = this.generator.getColumnData(blockX, blockZ).finalHeight;
            }
            return getNoiseBiomeWithSurface(quartX, quartY, quartZ, sampler, surfaceY);
        }

        /**
         * Same logic as getNoiseBiome, but surfaceY is precomputed
         * (from the per-chunk cache in createBiomes). In tall worlds (~254
         * sections) every quart cell would otherwise hit the region cache
         * needlessly - ~16k lookups per chunk.
         */
        public Holder<Biome> getNoiseBiomeWithSurface(int quartX, int quartY, int quartZ, net.minecraft.world.level.biome.Climate.Sampler sampler, int surfaceY) {
            int blockX = quartX << 2;
            int blockY = quartY << 2;
            int blockZ = quartZ << 2;

            long worldSeed = 0L;
            if (this.generator != null) {
                worldSeed = this.generator.getSettingsSeed();
            }
            this.undergroundBiomeGen.ensureInitialized(worldSeed);

            if (this.generator != null && blockY < TifChunkGenerator.getUndergroundFloorY(this.generator.getMinY())) {
                return this.generator.getVoidBiome(delegate.getNoiseBiome(quartX, quartY, quartZ, sampler));
            }

            ResourceKey<Biome> undergroundKey = this.undergroundBiomeGen.getUndergroundBiomeKey(blockX, blockY, blockZ, surfaceY, worldSeed);

            if (undergroundKey != null) {
                Holder<Biome> holder = biomeHoldersCache.computeIfAbsent(undergroundKey, key ->
                        delegate.possibleBiomes().stream()
                                .filter(h -> h.is(key))
                                .findFirst()
                                .orElse(null)
                );

                if (holder != null) {
                    return holder;
                }
            }

            if (this.generator != null) {
                Holder<Biome> vanillaFallback = delegate.getNoiseBiome(quartX, quartY, quartZ, sampler);
                return this.generator.getSurfaceBiomeAt(blockX, blockZ, vanillaFallback);
            }

            return delegate.getNoiseBiome(quartX, quartY, quartZ, sampler);
        }
    }

    public long getSettingsSeed() {
        return this.worldSeed;
    }

    private volatile long lastConfigFileMs = -1L;

    public synchronized void updateReadersIfNeeded() {
        File cfg = ConfigManager.getConfigFile();
        if (cfg != null && cfg.exists()) {
            long ms = cfg.lastModified();
            if (ms != lastConfigFileMs) {
                boolean changedOnDisk = lastConfigFileMs != -1L;
                lastConfigFileMs = ms;
                ConfigManager.load();
                if (changedOnDisk) {
                    System.out.println("[TIFWORLDGEN] Config file change detected - reloaded automatically (no /tifworldgen reload needed).");
                }
            }
        }
        if (ConfigManager.configData == null) return;

        String newHeightPath = resolveMapPath(ConfigManager.configData.terrainBuilder.buildFromMap, "");
        if (!newHeightPath.isEmpty() && !newHeightPath.equals(this.heightMapReader.getPath())) {
            try {
                this.heightMapReader.close();
                this.heightMapReader = new HeightMapReader(ConfigManager.configData.terrainBuilder.buildFromMap, newHeightPath);
            } catch (Exception e) { e.printStackTrace(); }
        }

        String waterMapName = ConfigManager.configData.waterBuilder.buildFromMap;
        String newWaterPath = resolveMapPath(waterMapName, "");
        if (!waterMapName.equals(this.waterLayer.getMapName()) || !newWaterPath.equals(this.waterLayer.getPath())) {
            try {
                this.waterLayer.close();
                this.waterLayer = new WaterLayer(
                        waterMapName.isEmpty() || "Nothing".equals(waterMapName) ? "Nothing" : waterMapName,
                        newWaterPath
                );
            } catch (Exception e) { e.printStackTrace(); }
        }

        String forestMapName = ConfigManager.configData.biomeBuilder.buildFromMap;
        String newForestPath = resolveMapPath(forestMapName, "");
        if (!forestMapName.equals(this.forestLayer.getMapName()) || !newForestPath.equals(this.forestLayer.getPath())) {
            try {
                this.forestLayer.close();
                this.forestLayer = new ForestLayer(
                        forestMapName,
                        newForestPath
                );
                syncForestScale();
            } catch (Exception e) { e.printStackTrace(); }
        }

        String structureMapName = ConfigManager.configData.structureBuilder.buildFromMap;
        String newStructurePath = resolveMapPath(structureMapName, "");
        if (!structureMapName.equals(this.structureLayer.getMapName()) || !newStructurePath.equals(this.structureLayer.getPath())) {
            try {
                this.structureLayer.close();
                this.structureLayer = new StructureLayer(
                        structureMapName.isEmpty() || "Nothing".equals(structureMapName) ? "White Map" : structureMapName,
                        newStructurePath
                );
                this.structureGenerator = new StructureLayerGenerator(this.structureLayer, ConfigManager.configData.structureBuilder.rules);
                this.undergroundStructureGenerator = new UndergroundStructureLayerGenerator(this.structureLayer);
            } catch (Exception e) { e.printStackTrace(); }
        }
    }
}