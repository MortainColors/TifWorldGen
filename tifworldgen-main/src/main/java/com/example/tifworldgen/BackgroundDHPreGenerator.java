package com.example.tifworldgen;

import com.example.tifworldgen.layers.utils.LayerSecurity;
import com.example.tifworldgen.config.ConfigManager;
import com.example.tifworldgen.generators.ColumnData;
import com.mojang.brigadier.arguments.IntegerArgumentType;

import com.seibel.distanthorizons.api.DhApi;

import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

public class BackgroundDHPreGenerator {

    private static int currentRadiusChunks = 64;
    private static int genAboveYLevel = -64;
    private static final AtomicBoolean isLoopRunning = new AtomicBoolean(false);
    private static volatile ServerPlayer activePlayer = null;

    private static final Map<Long, Long> processedChunksRegistry = new ConcurrentHashMap<>();
    private static long currentFingerprint = 0L;

    /**
     * Snapshot of the current seasonal freeze line taken at pregeneration start.
     * DH LOD draws snow with it so it visually matches the real world, where
     * Serene Seasons + SnowRealMagic place snow along the same line.
     * If the season is not synced yet (line >= 2500), the permanent one is used.
     */
    private static volatile int pregenFreezeLine = 3000;

    /**
     * Backpressure for the DH chunk update queue. DH 2.4.5 silently discards
     * the FURTHEST queued chunk when the queue exceeds 500 items
     * (ChunkUpdateQueueManager.addItemToQueue -> popFurthest), so injecting
     * thousands of chunks back-to-back from the worker pool loses most of
     * them. Before each injection we wait until the queue drops below the
     * safe limit. Reflection is used so the mod only compiles against the
     * DH API; if the internals are unavailable we fall back to a fixed pause.
     */
    private static void waitForDhQueueSpace() {
        try {
            Class<?> cls = Class.forName("com.seibel.distanthorizons.core.api.internal.SharedApi");
            java.lang.reflect.Field f = cls.getField("CHUNK_UPDATE_QUEUE_MANAGER");
            Object mgr = f.get(null);
            if (mgr == null) { Thread.sleep(5); return; }
            java.lang.reflect.Method m = mgr.getClass().getMethod("getQueuedCount");
            long deadline = System.currentTimeMillis() + 10_000;
            while (((Integer) m.invoke(mgr)) > 300) {
                if (System.currentTimeMillis() > deadline) return;
                Thread.sleep(25);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            try { Thread.sleep(5); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
    }

    private static long configFingerprint() {
        int seasonalLine = com.example.tifworldgen.seasons.TifSeasonManager.CURRENT_FREEZE_LINE;
        int permanentLine = com.example.tifworldgen.seasons.TifSeasonManager.getPermanentSnowLineY();
        if (seasonalLine >= 2500) seasonalLine = permanentLine;
        pregenFreezeLine = seasonalLine;

        StringBuilder sb = new StringBuilder();
        // v25: lake level from the IMMEDIATE rim (direct land neighbors of
        // the body) at the 25th percentile - border marches crossed river
        // outlets and returned valley floors, sinking lakes far below their
        // real banks; rim spots below the level are sealed instead
        // v24: lake level at the exact rim minimum (was 2nd percentile -
        // still above some rim pixels), gentler depth (cap 5/noise 7, ramp
        // +1 per 5 blocks) so lakes read closer to their banks
        // v23: lake flood fill cap raised 24k -> 100k cells - the biggest
        // Canada lake (36559 cells) was cut in two, each half got a
        // different level and the water stepped down at the seam
        // v22: bed clamp actually fixed (Math.max picked config minY over the
        // floor - the bed was still clamped to terrain minY), depth contours
        // bent by wave noise (no more concentric block rings), gentler ramp
        // v21: lake level near the MINIMUM rim height (percentile was above
        // some rim spots -> lakes spilled), gentler depth ramp (flat 1 block
        // for ~4 blocks from the shore), grass leak patch in the fill
        // v20: gentler depth ramp (+1 per 3 blocks), bed clamp moved to the
        // world floor (terrain minY - 128) so low lakes carve their full ramp
        // independent of config minY, shore seal extended to 8 neighbors
        // v19: flat lake surfaces - flood fill over LAKE cells only (cannot
        // crawl through narrow rivers), level = low percentile of border
        // bank heights, depth ramp from the lake shore; shore seal sits
        // exactly on the water level (no extra +1 block step)
        // v18: watercourse algorithm - level from the shore land pixels (min
        // bank height), per-pixel march distance drives the depth ramp
        // (1 at the shore, cap 6 + bed noise up to 9), shore seal kept
        // v17: deeper lake carving (up to 16) + grass shore seal: edge land
        // pixels are raised to waterLevel + 1 so water cannot leak sideways
        // v16: DEM nodata holes over water no longer dry the ponds - the
        // level comes from valid water neighbors, min 1 block of water kept
        // v15: water reverted to the first rework (3x3 leveling + shore-distance
        // carving + soft banks) - the later leveling experiments removed
        // v14: water level anchored to shore/edge pixels (their Y +- a few
        // blocks), deep interior follows wider shore rings - one algorithm
        // for rivers and lakes, terraces average into ramps
        // v13: water fix - streams follow the terrain again (original behavior,
        // 1-3 carved), only lake interiors get a locally leveled surface
        // v12: water rework - carved beds by shore distance (lakes up to 6 deep),
        // locally leveled water surfaces, soft banks, ocean floor materials
        // v11: relative underground floor (terrain minY - 128), bedrock +
        // deepslate always placed by the terrain fill (caves on or off)
        // v10: queue backpressure fix (DH was dropping most injections),
        // surface-only chunk fill in simulation, real-chunk skip removed
        // v9: windswept hills treeless, thinned forests (~1/2 density),
        // v8: pipeline change (per-axis forest map scaling, exact min/max heights,
        // edgeSmooth=0, new tree density/species, seasonal snow line in LOD)
        sb.append("pipe=v25").append('|');
        sb.append("snow=").append(permanentLine).append('/').append(seasonalLine).append('|');
        sb.append("smooth=").append(ConfigManager.configData.biomeBuilder.edgeSmooth).append('|');
        sb.append("maps=").append(ConfigManager.configData.terrainBuilder.buildFromMap)
          .append('/').append(ConfigManager.configData.biomeBuilder.buildFromMap).append('|');
        sb.append("gen=").append(genAboveYLevel).append('|');
        sb.append("slope=").append(ConfigManager.configData.terrainBuilder.slopeRockLineY).append('/')
          .append(ConfigManager.configData.terrainBuilder.slopeRockBlendY).append('/')
          .append(ConfigManager.configData.terrainBuilder.slopeAngleDeg).append('/')
          .append(ConfigManager.configData.terrainBuilder.slopeBlock).append('/')
          .append(ConfigManager.configData.terrainBuilder.slopeUnderBlock).append('|');
        sb.append("y=").append(ConfigManager.configData.terrainBuilder.minY).append('-').append(ConfigManager.configData.terrainBuilder.maxY).append('|');
        for (ConfigManager.BiomeRule r : ConfigManager.configData.biomeBuilder.rules) {
            if (r == null) { sb.append("n;"); continue; }
            sb.append(r.ruleType).append(':').append(r.forestValue).append(':').append(r.hexColor)
              .append(':').append(r.minY).append('-').append(r.maxY).append(':').append(r.targetBiome).append(';');
        }
        return sb.toString().hashCode();
    }
    private static File activeWorldRegistryFile = null;

    private static final List<int[]> validTilesToProcess = new ArrayList<>();
    private static int totalTilesInGrid = 0;

    private static short[][] tileFinalHeight = null;
    private static short[][] tileWaterLevel = null;
    private static boolean[][] tileIsWater = null;
    private static int tileMinBlockX, tileMinBlockZ;

    private static void loadRegistryFromDisk(ServerLevel level) {
        processedChunksRegistry.clear();
        File worldFolder = level.getServer().getWorldPath(LevelResource.ROOT).toFile();
        activeWorldRegistryFile = new File(worldFolder, "dh_scanned_chunks.txt");

        if (!activeWorldRegistryFile.exists()) return;

        try (BufferedReader reader = new BufferedReader(new FileReader(activeWorldRegistryFile))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;

                if (line.contains(";")) {
                    try {
                        String[] parts = line.split(";");
                        long key = Long.parseLong(parts[0]);
                        long fp = Long.parseLong(parts[1]);
                        if (fp == currentFingerprint) processedChunksRegistry.put(key, fp);
                    } catch (NumberFormatException ignored) {}
                }
            }
            System.out.println("[TifWorldGen-DHPREGEN] Loaded " + processedChunksRegistry.size() + " smart chunk histories.");
        } catch (Exception e) {
            System.err.println("[TifWorldGen-DHPREGEN] Failed to read world chunk history: " + e.getMessage());
        }
    }

    private static synchronized void batchSaveChunksToDisk(List<Long> chunkKeys, long fp) {
        if (activeWorldRegistryFile == null || chunkKeys.isEmpty()) return;
        try (PrintWriter writer = new PrintWriter(new BufferedWriter(new FileWriter(activeWorldRegistryFile, true)))) {
            for (long key : chunkKeys) {
                writer.println(key + ";" + fp);
            }
        } catch (IOException e) {
            System.err.println("[TifWorldGen-DHPREGEN] Could not save chunk batch to world folder: " + e.getMessage());
        }
    }

    private static void prepareAndAnalyzeGrid(ServerPlayer player) {
        ServerLevel level = player.serverLevel();
        currentFingerprint = configFingerprint();
        loadRegistryFromDisk(level);

        if (!(level.getChunkSource().getGenerator() instanceof TifChunkGenerator tiffGenerator)) {
            player.sendSystemMessage(Component.literal("§c[TifWorldGen-DHPREGEN] Active world generator is not TifChunkGenerator!"), false);
            return;
        }

        validTilesToProcess.clear();
        totalTilesInGrid = 0;

        int centerChunkX = player.chunkPosition().x;
        int centerChunkZ = player.chunkPosition().z;
        int TILE_SIZE = 32;

        int startCX = centerChunkX - currentRadiusChunks;
        int endCX = centerChunkX + currentRadiusChunks - 1;
        int startCZ = centerChunkZ - currentRadiusChunks;
        int endCZ = centerChunkZ + currentRadiusChunks - 1;

        player.sendSystemMessage(Component.literal("§e[TifWorldGen-DHPREGEN] Analyzing TIFF heightmaps for Y >= " + genAboveYLevel + "..."), false);

        for (int tileX = startCX; tileX <= endCX; tileX += TILE_SIZE) {
            for (int tileZ = startCZ; tileZ <= endCZ; tileZ += TILE_SIZE) {
                totalTilesInGrid++;

                int tStartCX = tileX;
                int tEndCX = tileX + TILE_SIZE - 1;
                int tStartCZ = tileZ;
                int tEndCZ = tileZ + TILE_SIZE - 1;

                boolean tileNeedsWork = false;
                for (int cx = tStartCX; cx <= tEndCX; cx++) {
                    for (int cz = tStartCZ; cz <= tEndCZ; cz++) {
                        long k = ChunkPos.asLong(cx, cz);
                        if (!processedChunksRegistry.containsKey(k)) {
                            tileNeedsWork = true;
                            break;
                        }
                    }
                    if (tileNeedsWork) break;
                }

                if (!tileNeedsWork) continue;

                int minBX = tStartCX * 16;
                int maxBX = tEndCX * 16 + 15;
                int minBZ = tStartCZ * 16;
                int maxBZ = tEndCZ * 16 + 15;
                int sizeX = (maxBX - minBX) + 1;
                int sizeZ = (maxBZ - minBZ) + 1;

                boolean tileHasAnyValidTerrain = false;
                int scanStep = 8;

                scanLoop:
                for (int bx = 0; bx < sizeX; bx += scanStep) {
                    for (int bz = 0; bz < sizeZ; bz += scanStep) {
                        int wX = minBX + bx;
                        int wZ = minBZ + bz;
                        ColumnData col = tiffGenerator.getColumnData(wX, wZ);
                        int highestPoint = col.finalHeight;
                        if (col.isWater) {
                            highestPoint = Math.max(highestPoint, col.waterLevel);
                        }
                        if (highestPoint >= genAboveYLevel) {
                            tileHasAnyValidTerrain = true;
                            break scanLoop;
                        }
                    }
                }

                if (tileHasAnyValidTerrain) {
                    validTilesToProcess.add(new int[]{tileX, tileZ});
                } else {
                    List<Long> emptyTileChunks = new ArrayList<>();
                    for (int cx = tStartCX; cx <= tEndCX; cx++) {
                        for (int cz = tStartCZ; cz <= tEndCZ; cz++) {
                            long chunkKey = ChunkPos.asLong(cx, cz);
                            if (!processedChunksRegistry.containsKey(chunkKey)) {
                                emptyTileChunks.add(chunkKey);
                            }
                        }
                    }
                    if (!emptyTileChunks.isEmpty()) {
                        synchronized (processedChunksRegistry) {
                            for (long key : emptyTileChunks) {
                                processedChunksRegistry.put(key, currentFingerprint);
                            }
                        }
                        batchSaveChunksToDisk(emptyTileChunks, currentFingerprint);
                    }
                }
            }
        }

        int skippedTiles = totalTilesInGrid - validTilesToProcess.size();
        player.sendSystemMessage(Component.literal("§a§l[TifWorldGen-DHPREGEN] History mapped & Analysis complete!"), false);
        player.sendSystemMessage(Component.literal("§7Config fingerprint: " + currentFingerprint + " (chunks with an old config are regenerated automatically)"), false);
        player.sendSystemMessage(Component.literal("§7Snow line for LOD: §f" + pregenFreezeLine + " §7(current season; permanent: "
                + com.example.tifworldgen.seasons.TifSeasonManager.getPermanentSnowLineY() + ")"), false);
        player.sendSystemMessage(Component.literal("§bTotal Tiles in Grid: §e" + totalTilesInGrid), false);
        player.sendSystemMessage(Component.literal("§bActive Tiles to Generate: §a" + validTilesToProcess.size()), false);
        player.sendSystemMessage(Component.literal("§bEmpty Tiles Skipped: §7" + skippedTiles), false);
    }

    private static void startPregenLoop(ServerPlayer player) {
        currentFingerprint = configFingerprint();
        if (!LayerSecurity.isAuthorizedCaller()) {
            player.sendSystemMessage(Component.literal("§c[TifWorldGen-DHPREGEN] Access Denied!"), false);
            return;
        }

        if (validTilesToProcess.isEmpty()) {
            player.sendSystemMessage(Component.literal("§c[TifWorldGen-DHPREGEN] No active tiles to generate! Run 'prepare' command first or adjust Y level."), false);
            return;
        }

        if (!isLoopRunning.compareAndSet(false, true)) {
            player.sendSystemMessage(Component.literal("§c[TifWorldGen-DHPREGEN] Pregeneration is already running! Use 'stop' first."), false);
            return;
        }

        activePlayer = player;
        ServerLevel level = player.serverLevel();
        net.minecraft.server.MinecraftServer server = level.getServer();

        player.sendSystemMessage(Component.literal("§e[TifWorldGen-DHPREGEN] Multi-Threaded Tiling Simulation started using pre-scanned map..."), false);

        try {
            if (DhApi.Delayed.worldProxy.getReadOnly()) {
                player.sendSystemMessage(Component.literal("§c[TifWorldGen-DHPREGEN] WARNING: DH is in read-only mode - injected chunks are being discarded!"), false);
                System.err.println("[TifWorldGen-DHPREGEN] DH worldProxy.getReadOnly() == true - injekcie sa ticho zahadzuju");
            }
        } catch (Throwable ignored) {
        }

        Thread masterOrchestratorThread = new Thread(() -> {
            if (!(level.getChunkSource().getGenerator() instanceof TifChunkGenerator tiffGenerator)) {
                isLoopRunning.set(false);
                return;
            }

            int TILE_SIZE = 32;
            int totalChunksToProcess = totalTilesInGrid * TILE_SIZE * TILE_SIZE;
            int processedChunks = (totalTilesInGrid - validTilesToProcess.size()) * TILE_SIZE * TILE_SIZE;
            int nextReportPercent = 5;

            // Full parallel speed: chunks are independent (each has its own
            // LevelChunk), surface goes through directWrite (no setBlockState mixins)
            // and the DH API overwriteChunkDataAsync has its own safe queue.
            int workerThreads = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() - 1));
            ExecutorService chunkExecutor = Executors.newFixedThreadPool(workerThreads, r -> {
                Thread t = new Thread(r, "WMap-DH-ChunkWorker");
                t.setDaemon(true);
                return t;
            });

            int activeTileCounter = 0;
            int totalActiveTiles = validTilesToProcess.size();

            for (int[] tileCoords : validTilesToProcess) {
                if (!isLoopRunning.get()) {
                    chunkExecutor.shutdownNow();
                    clearTileCache();
                    isLoopRunning.set(false);
                    return;
                }

                activeTileCounter++;
                int tileX = tileCoords[0];
                int tileZ = tileCoords[1];

                int tStartCX = tileX;
                int tEndCX = tileX + TILE_SIZE - 1;
                int tStartCZ = tileZ;
                int tEndCZ = tileZ + TILE_SIZE - 1;

                final int displayActiveIdx = activeTileCounter;
                final int displayTotalActive = totalActiveTiles;
                server.execute(() -> {
                    if (activePlayer != null) {
                        activePlayer.sendSystemMessage(Component.literal("§d§l[TifWorldGen-DHPREGEN] RAM Cache: Loading Active Tile [" + displayActiveIdx + "/" + displayTotalActive + "]..."), false);
                    }
                });

                int minBX = tStartCX * 16;
                int maxBX = tEndCX * 16 + 15;
                int minBZ = tStartCZ * 16;
                int maxBZ = tEndCZ * 16 + 15;
                int sizeX = (maxBX - minBX) + 1;
                int sizeZ = (maxBZ - minBZ) + 1;

                tileMinBlockX = minBX;
                tileMinBlockZ = minBZ;

                tileFinalHeight = new short[sizeX][sizeZ];
                tileWaterLevel = new short[sizeX][sizeZ];
                tileIsWater = new boolean[sizeX][sizeZ];

                for (int bx = 0; bx < sizeX; bx++) {
                    for (int bz = 0; bz < sizeZ; bz++) {
                        ColumnData col = tiffGenerator.getColumnData(minBX + bx, minBZ + bz);
                        tileFinalHeight[bx][bz] = (short) col.finalHeight;
                        tileWaterLevel[bx][bz] = (short) col.waterLevel;
                        tileIsWater[bx][bz] = col.isWater;
                    }
                }

                List<Long> newlyProcessedInTile = java.util.Collections.synchronizedList(new ArrayList<>());

                final int finalSizeX = sizeX;
                final int finalSizeZ = sizeZ;

                java.util.List<long[]> pendingChunks = new ArrayList<>();
                for (int cx = tStartCX; cx <= tEndCX; cx++) {
                    for (int cz = tStartCZ; cz <= tEndCZ; cz++) {
                        long chunkKey = ChunkPos.asLong(cx, cz);
                        if (processedChunksRegistry.containsKey(chunkKey)) {
                            processedChunks++;
                        } else {
                            pendingChunks.add(new long[]{chunkKey, cx, cz});
                        }
                    }
                }

                List<Future<?>> chunkFutures = new ArrayList<>();
                for (long[] entry : pendingChunks) {
                    final long[] e = entry;
                    chunkFutures.add(chunkExecutor.submit(() -> {
                        try {
                            int cx = (int) e[1];
                            int cz = (int) e[2];

                            boolean chunkHasTerrainAboveY = false;
                            int chStartBX = cx * 16;
                            int chStartBZ = cz * 16;

                            for (int x = 0; x < 16 && !chunkHasTerrainAboveY; x++) {
                                for (int z = 0; z < 16; z++) {
                                    int cacheX = (chStartBX + x) - tileMinBlockX;
                                    int cacheZ = (chStartBZ + z) - tileMinBlockZ;
                                    if (cacheX >= 0 && cacheX < finalSizeX && cacheZ >= 0 && cacheZ < finalSizeZ) {
                                        int highestPoint = tileFinalHeight[cacheX][cacheZ];
                                        if (tileIsWater[cacheX][cacheZ]) {
                                            highestPoint = Math.max(highestPoint, tileWaterLevel[cacheX][cacheZ]);
                                        }
                                        if (highestPoint >= genAboveYLevel) {
                                            chunkHasTerrainAboveY = true;
                                            break;
                                        }
                                    }
                                }
                            }

                            if (chunkHasTerrainAboveY) {
                                injectSurfaceToDistantHorizons(level, cx, cz, tiffGenerator.getMinY());
                            }

                            newlyProcessedInTile.add(e[0]);
                        } catch (Exception ex) {
                            System.err.println("[TifWorldGen-DHPREGEN] Chunk injection error at [" + e[1] + "," + e[2] + "]: " + ex.getMessage());
                            newlyProcessedInTile.add(e[0]);
                        }
                    }));
                }

                for (Future<?> f : chunkFutures) {
                    try { f.get(); } catch (Exception ignored) {}
                }

                if (!newlyProcessedInTile.isEmpty()) {
                    synchronized (processedChunksRegistry) {
                        for (long key : newlyProcessedInTile) {
                            processedChunksRegistry.put(key, currentFingerprint);
                        }
                    }
                    batchSaveChunksToDisk(newlyProcessedInTile, currentFingerprint);
                    processedChunks += newlyProcessedInTile.size();
                }

                clearTileCache();

                int percent = (int) ((processedChunks * 100.0f) / totalChunksToProcess);
                if (percent >= nextReportPercent) {
                    reportProgress(server, percent, processedChunks, totalChunksToProcess);
                    nextReportPercent = ((percent / 5) * 5) + 5;
                }
            }

            chunkExecutor.shutdown();
            clearTileCache();
            isLoopRunning.set(false);

            server.execute(() -> {
                if (activePlayer != null) {
                    activePlayer.sendSystemMessage(Component.literal("§a§l[TifWorldGen-DHPREGEN] Pregeneration successfully completed! All active tiles processed."), false);
                }
            });
        });
        masterOrchestratorThread.setName("WMap-DH-Orchestrator");
        masterOrchestratorThread.start();
    }

    private static void reportProgress(net.minecraft.server.MinecraftServer server, int percent, int processed, int total) {
        server.execute(() -> {
            if (activePlayer != null && activePlayer.connection != null) {
                activePlayer.sendSystemMessage(Component.literal("§b[TifWorldGen-DHPREGEN] Progress: " + percent + "% (" + processed + "/" + total + ")"), false);
            }
        });
        System.out.println("[TifWorldGen-DHPREGEN] Progress: " + percent + "%");
    }

    private static volatile com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper cachedLevelWrapper = null;
    private static volatile String cachedLevelWrapperDim = null;
    private static volatile ServerLevel cachedLevelWrapperOwner = null;
    private static final java.util.concurrent.atomic.AtomicLong dhRejects = new java.util.concurrent.atomic.AtomicLong();

    /** DH level wrapper lookup is relatively expensive (allocates a list +
     *  string match) - cached per concrete ServerLevel instance. When switching
     *  to another world/rejoining, the wrapper must be refreshed, otherwise
     *  DH injections silently fall into a dead level. */
    private static com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper resolveLevelWrapper(ServerLevel level) {
        String dimensionName = level.dimension().location().toString();
        com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper w = cachedLevelWrapper;
        if (w != null && level == cachedLevelWrapperOwner && dimensionName.equals(cachedLevelWrapperDim)) return w;

        for (com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper wrapper :
                DhApi.Delayed.worldProxy.getAllLoadedLevelsWithDimensionNameLike(dimensionName)) {
            w = wrapper;
            break;
        }
        if (w == null) {
            try { w = DhApi.Delayed.worldProxy.getSinglePlayerLevel(); } catch (IllegalStateException e) { return null; }
        }
        if (w != null) {
            cachedLevelWrapper = w;
            cachedLevelWrapperDim = dimensionName;
            cachedLevelWrapperOwner = level;
        }
        return w;
    }

    private static void injectSurfaceToDistantHorizons(ServerLevel level, int chunkX, int chunkZ, int minY) {
        if (DhApi.Delayed.terrainRepo == null || DhApi.Delayed.worldProxy == null) return;

        com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper levelWrapper = resolveLevelWrapper(level);
        if (levelWrapper == null) return;

        // Keep DH's internal update queue below its 500-item cap, otherwise
        // DH silently drops the furthest queued chunks and LODs go missing.
        waitForDhQueueSpace();

        net.minecraft.world.level.chunk.LevelChunk simulatedChunk =
                com.example.tifworldgen.DhPregenChunk.buildSimulatedChunk(
                        level, chunkX, chunkZ, minY,
                        tileIsWater,
                        tileMinBlockX, tileMinBlockZ, pregenFreezeLine
                );

        Object[] dataPackage = new Object[] { simulatedChunk, level };
        try {
            var result = DhApi.Delayed.terrainRepo.overwriteChunkDataAsync(levelWrapper, dataPackage);
            if (result != null && !result.success && dhRejects.incrementAndGet() <= 3) {
                System.err.println("[TifWorldGen-DHPREGEN] DH rejected chunk [" + chunkX + "," + chunkZ + "]: " + result.message);
            }
        } catch (Exception e) {
            System.err.println("[TifWorldGen-DHPREGEN] DH API data injection failed: " + e.getMessage());
        }
    }

    private static void clearTileCache() {
        tileFinalHeight = null; tileWaterLevel = null; tileIsWater = null;
        System.gc();
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(
                Commands.literal("tifworldgen").requires(s -> s.hasPermission(2))
                        .then(Commands.literal("dhpregen")
                                .then(Commands.literal("radius")
                                        .then(Commands.argument("radius", IntegerArgumentType.integer(1, 4000))
                                                .executes(c -> {
                                                    int inputRadius = IntegerArgumentType.getInteger(c, "radius");
                                                    int alignedRadius = ((inputRadius + 15) / 16) * 16;
                                                    currentRadiusChunks = alignedRadius;
                                                    c.getSource().sendSuccess(() -> Component.literal("§a[TifWorldGen-DHPREGEN] Radius locked to exactly " + alignedRadius + " chunks."), false);
                                                    return 1;
                                                })
                                        )
                                )
                                .then(Commands.literal("genaboveylevel")
                                        .then(Commands.argument("ylevel", IntegerArgumentType.integer(-64, 2000))
                                                .executes(c -> {
                                                    genAboveYLevel = IntegerArgumentType.getInteger(c, "ylevel");
                                                    c.getSource().sendSuccess(() -> Component.literal("§a[TifWorldGen-DHPREGEN] Height filter active! Layer: Y >= " + genAboveYLevel), false);
                                                    return 1;
                                                })
                                        )
                                )
                                .then(Commands.literal("prepare").executes(c -> {
                                    ServerPlayer preparePlayer = c.getSource().getPlayerOrException();
                                    Thread prepareThread = new Thread(() -> prepareAndAnalyzeGrid(preparePlayer), "WMap-DH-Prepare");
                                    prepareThread.start();
                                    c.getSource().sendSuccess(() -> Component.literal("§e[TifWorldGen-DHPREGEN] Tile analysis started in background, watch chat for results..."), false);
                                    return 1;
                                }))
                                .then(Commands.literal("start").executes(c -> {
                                    startPregenLoop(c.getSource().getPlayerOrException());
                                    return 1;
                                }))
                                .then(Commands.literal("stop").executes(c -> {
                                    isLoopRunning.set(false);
                                    c.getSource().sendSuccess(() -> Component.literal("§c[TifWorldGen-DHPREGEN] Stopping after current tile... (cache is cleaned up by the orchestrator)"), false);
                                    return 1;
                                }))
                        )
        );
    }
}