package com.example.tifworldgen.generators;

import com.example.tifworldgen.TifChunkGenerator;
import com.example.tifworldgen.layers.WaterLayer;
import com.example.tifworldgen.layers.utils.HeightMapReader;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

public class WaterLayerGenerator implements LayerGenerator {
    private final WaterLayer waterLayer;
    private final HeightMapReader heightMapReader;

    /**
     * Watercourse algorithm (per design):
     *
     * LEVEL:
     *  - Rivers: per-pixel 8-direction march to the nearest land - the water
     *    surface is the minimum valid bank height found. Rivers then slope
     *    downhill (their banks do) and creeks never vanish.
     *  - Lakes (a cell whose 4 cardinal neighbor cells are all water - i.e.
     *    "lots of white pixels in a circle"): one shared flat surface for the
     *    whole lake. A flood fill over LAKE cells only - it cannot crawl
     *    through narrow rivers, so a mountain lake never collapses to the
     *    sea. The level is the low percentile of the border bank heights -
     *    robust against one anomalous outlier, still the physical waterline.
     *
     * DEPTH: 1 block right at the shore, ~+1 block per 2 blocks out
     * (a pixel 5 blocks from land = 3 deep), capped at DEPTH_CAP, plus an
     * organic bed noise (up to a few blocks up or down) so the floor is
     * alive. The bed is clamped to the config minimum - water cannot carve
     * below the world, which is why lakes sitting at the map's minimum
     * height stay shallow.
     *
     * SHORE SEAL: an edge land pixel (black neighboring white) is raised to
     * exactly the water level - its top block sits on the water surface
     * plane, the water cannot escape sideways (the block occupies the
     * level the water would need), and the bank reads naturally.
     */

    /** Lake analysis grid: cell = 4x4 blocks. */
    private static final int CELL = 4;
    /** March reach per direction, in blocks (per-pixel steps). Wide enough
     *  for 1:1 scale maps (rivers there can be tens of blocks wide). */
    private static final int MARCH_MAX_DIST = 64;
    /** Ramp cap: far-from-shore pixels are this deep before noise. */
    private static final int DEPTH_CAP = 5;
    /** Absolute cap after the bed noise offset. */
    private static final int DEPTH_ABS_MAX = 7;
    /** Gentle ramp: depth 1 for the first ~5 blocks from the shore, then
     *  +1 block roughly every 4 further blocks. The effective distance is
     *  perturbed by a wave noise, so the depth contour lines bend and wobble
     *  instead of forming concentric block rings. */
    private static final int DEPTH_FLAT_DIST = 5;
    private static final double DEPTH_RAMP_BLOCKS_PER_STEP = 5.0;
    /** Lake flood fill limit, in cells. MUST exceed the largest lake body
     *  on the map - a truncated fill publishes a partial level and the rest
     *  of the lake gets solved again as a second body with a different
     *  level, leaving a visible seam where the water suddenly steps down.
     *  2M cells ~ up to 5600x5600 blocks - covers real-world lakes at 1:1
     *  scale (Superior ~9000x9000 blocks would need ~5M; bump freely - the
     *  fill runs once per lake and costs only a few MB). */
    private static final int LAKE_MAX_CELLS = 2_000_000;
    /** Lake level = low-quarter percentile of the immediate rim heights:
     *  sits at the typical bank, flush with the shore. Rim spots BELOW the
     *  level are raised by the shore seal, so the water cannot pour out
     *  there - taking the absolute minimum is unnecessary and would sink
     *  the whole lake to its lowest bank pixel. */
    private static final double LAKE_LEVEL_PERCENTILE = 0.25;

    private static final int[] DX = {1, 1, 0, -1, -1, -1, 0, 1};
    private static final int[] DZ = {0, 1, 1, 1, 0, -1, -1, -1};
    private static final double DIAG = Math.sqrt(2.0);

    private static final int SCAN_MEMO_MAX = 300_000;
    private final java.util.Map<Long, int[]> scanMemo = new java.util.concurrent.ConcurrentHashMap<>();
    /** Lake cell -> {level, distBlocks}; level == MIN_VALUE = not a lake cell. */
    private final java.util.Map<Long, int[]> lakeCellCache = new java.util.concurrent.ConcurrentHashMap<>();

    public WaterLayerGenerator(WaterLayer waterLayer, HeightMapReader heightMapReader) {
        this.waterLayer = waterLayer;
        this.heightMapReader = heightMapReader;
    }

    private int cfgMinY() {
        if (com.example.tifworldgen.config.ConfigManager.configData != null
                && com.example.tifworldgen.config.ConfigManager.configData.terrainBuilder != null) {
            return com.example.tifworldgen.config.ConfigManager.configData.terrainBuilder.minY;
        }
        return Integer.MIN_VALUE;
    }

    /**
     * The deepest allowed water bed: terrain minY - UNDERGROUND_DEPTH (the
     * same floor the underground uses). NOTE: must NOT pass the config minY
     * as the world minimum - getUndergroundFloorY takes max(worldMinY,
     * terrainMin - 128), and config minY (246) is BIGGER than the floor
     * (118), so it would clamp the bed right back to config minY. Passing
     * the smallest int resolves to the pure floor.
     */
    private int worldFloorY() {
        return TifChunkGenerator.getUndergroundFloorY(Integer.MIN_VALUE);
    }

    private double getOrganicNoise(int x, int z, double scale) {
        double nx = x * scale;
        double nz = z * scale;
        double noise = Math.sin(nx) * Math.cos(nz);
        noise += 0.5 * Math.sin(nx * 1.732 + 4.2) * Math.cos(nz * 2.193 - 1.1);
        noise += 0.25 * Math.sin(nx * 3.141 - 0.5) * Math.sin(nz * 2.718 + 0.8);
        return noise / 1.75;
    }

    private BlockState getRiverbedBlockState(int x, int z) {
        double bedNoise = getOrganicNoise(x, z, 0.1);
        if (bedNoise > 0.5) return Blocks.SAND.defaultBlockState();
        if (bedNoise < -0.5) return Blocks.CLAY.defaultBlockState();
        if (bedNoise > 0.2) return Blocks.GRAVEL.defaultBlockState();
        return Blocks.DIRT.defaultBlockState();
    }

    private static long posKey(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    // ------------------------------------------------------------------
    // Lake analysis (cells of CELL x CELL blocks)
    // ------------------------------------------------------------------

    private boolean cellWater(int cx, int cz) {
        int bx = cx * CELL;
        int bz = cz * CELL;
        return waterLayer.isWater(bx + 1, bz + 1) || waterLayer.isWater(bx + CELL - 1, bz + 1)
                || waterLayer.isWater(bx + 1, bz + CELL - 1) || waterLayer.isWater(bx + CELL - 1, bz + CELL - 1);
    }

    /** A LAKE cell: all 4 cardinal neighbor cells are water - narrow rivers
     *  fail this test, which is what keeps the flood fill inside lakes. */
    private boolean cellIsLake(int cx, int cz) {
        return cellWater(cx + 1, cz) && cellWater(cx - 1, cz)
                && cellWater(cx, cz + 1) && cellWater(cx, cz - 1);
    }

    /** {level, distBlocks} for the lake cell containing this block, or
     *  {MIN_VALUE, 0} when the block is not part of a lake. Memoized. */
    private int[] lakeInfoFor(int worldX, int worldZ) {
        int cx = Math.floorDiv(worldX, CELL);
        int cz = Math.floorDiv(worldZ, CELL);
        long ck = posKey(cx, cz);

        int[] cached = lakeCellCache.get(ck);
        if (cached != null) return cached;

        if (!cellIsLake(cx, cz)) {
            int[] r = {Integer.MIN_VALUE, 0};
            lakeCellCache.put(ck, r);
            return r;
        }
        return computeLake(cx, cz);
    }

    /**
     * Solve a whole lake once: flood fill over LAKE cells, then level from
     * the IMMEDIATE rim - direct land neighbors of the body/border cells.
     * The level is a low-quarter percentile of those heights (typical
     * bank); rim spots below it are closed by the shore seal, so the water
     * reads flush with the banks. A multi-source BFS from the rim inwards
     * gives every cell its distance to the shore.
     */
    private static final int[][] RIM_SAMPLES = {{1, 1}, {2, 2}, {1, 2}, {2, 1}};

    private int[] computeLake(int startCx, int startCz) {
        java.util.Set<Long> body = new java.util.HashSet<>();
        java.util.List<long[]> bodyList = new java.util.ArrayList<>(); // cell coords
        java.util.List<long[]> border = new java.util.ArrayList<>(); // cell coords
        java.util.Set<Long> borderSeen = new java.util.HashSet<>();

        java.util.ArrayDeque<long[]> queue = new java.util.ArrayDeque<>();
        queue.add(new long[]{startCx, startCz});
        body.add(posKey(startCx, startCz));
        bodyList.add(new long[]{startCx, startCz});

        while (!queue.isEmpty() && body.size() < LAKE_MAX_CELLS) {
            long[] cell = queue.poll();
            int cx = (int) cell[0];
            int cz = (int) cell[1];
            int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            for (int[] d : dirs) {
                int nx = cx + d[0];
                int nz = cz + d[1];
                long nk = posKey(nx, nz);
                if (body.contains(nk)) continue;
                if (cellIsLake(nx, nz)) {
                    if (body.add(nk)) {
                        bodyList.add(new long[]{nx, nz});
                        queue.add(new long[]{nx, nz});
                    }
                } else if (cellWater(nx, nz) && borderSeen.add(nk)) {
                    // narrow water ring around the lake: receives the lake
                    // level so the shoreline stays continuous
                    border.add(new long[]{nx, nz});
                }
            }
        }

        // Immediate rim heights: direct LAND neighbors of the body and the
        // border ring, sampled inside the bank cell. NOT shore marches -
        // a march can cross a river outlet and return the valley floor far
        // below the real banks, sinking the whole lake ("water much lower
        // than the shore"). One sample set per bank cell.
        java.util.List<Integer> levels = new java.util.ArrayList<>();
        java.util.Set<Long> rimSeen = new java.util.HashSet<>();
        int minCfg = cfgMinY();
        java.util.List<long[]> shoreCells = new java.util.ArrayList<>(bodyList);
        shoreCells.addAll(border);
        for (long[] cell : shoreCells) {
            int cx = (int) cell[0];
            int cz = (int) cell[1];
            for (int dir = 0; dir < 8; dir++) {
                int nx = cx + DX[dir];
                int nz = cz + DZ[dir];
                long nk = posKey(nx, nz);
                if (body.contains(nk) || !rimSeen.add(nk)) continue;
                if (cellWater(nx, nz)) continue; // water cell - not a bank
                int bx = nx * CELL;
                int bz = nz * CELL;
                for (int[] off : RIM_SAMPLES) {
                    int sx = bx + off[0];
                    int sz = bz + off[1];
                    if (heightMapReader != null && heightMapReader.isOutOfBounds(sx, sz)) continue;
                    if (waterLayer.isWater(sx, sz)) continue;
                    int h = heightMapReader.getHeight(sx, sz);
                    if (h >= minCfg) levels.add(h);
                }
            }
        }

        // pathological body with no direct land contact: fall back to the
        // border ring's neighborhood minimum
        if (levels.isEmpty()) {
            for (long[] b : border) {
                int lx = (int) b[0] * CELL + 1;
                int lz = (int) b[1] * CELL + 1;
                int lvl = localWaterSurface(lx, lz, heightMapReader != null ? heightMapReader.getHeight(lx, lz) : 0);
                if (lvl != Integer.MIN_VALUE) levels.add(lvl);
            }
        }

        int level = Integer.MIN_VALUE;
        if (!levels.isEmpty()) {
            levels.sort(Integer::compareTo);
            int idx = (int) Math.floor((levels.size() - 1) * LAKE_LEVEL_PERCENTILE);
            level = levels.get(idx);
        }

        // multi-source BFS from the border inwards: distance to the shore
        java.util.Map<Long, Integer> dist = new java.util.HashMap<>();
        java.util.ArrayDeque<long[]> distQueue = new java.util.ArrayDeque<>();
        if (level != Integer.MIN_VALUE) {
            for (long[] b : border) {
                dist.put(posKey((int) b[0], (int) b[1]), 1);
                distQueue.add(b);
            }
            while (!distQueue.isEmpty()) {
                long[] cell = distQueue.poll();
                int cx = (int) cell[0];
                int cz = (int) cell[1];
                int d = dist.get(posKey(cx, cz));
                int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                for (int[] dir : dirs) {
                    int nx = cx + dir[0];
                    int nz = cz + dir[1];
                    long nk = posKey(nx, nz);
                    if (body.contains(nk) && !dist.containsKey(nk)) {
                        dist.put(nk, d + 1);
                        distQueue.add(new long[]{nx, nz});
                    }
                }
            }
        }

        // publish: body + border cells get {level, distBlocks}
        int[] result = {level, 1};
        for (Long key : body) {
            Integer d = dist.get(key);
            int[] entry = {level, d != null ? d * CELL : LAKE_LEVEL_UNREACHED};
            lakeCellCache.put(key, entry);
        }
        for (long[] b : border) {
            lakeCellCache.put(posKey((int) b[0], (int) b[1]), new int[]{level, CELL});
        }
        if (lakeCellCache.size() > SCAN_MEMO_MAX) lakeCellCache.clear();

        return result;
    }

    private static final int LAKE_LEVEL_UNREACHED = Integer.MAX_VALUE / 4;

    // ------------------------------------------------------------------
    // River analysis (per-pixel march)
    // ------------------------------------------------------------------

    /**
     * Per-pixel march in 8 directions: distance to the nearest land pixel
     * and the lowest valid shore height around. Memoized per position.
     * Returns {distance, level} (MAX_VALUE / MIN_VALUE when unresolved).
     */
    private int[] shoreScan(int worldX, int worldZ) {
        long key = posKey(worldX, worldZ);
        int[] memo = scanMemo.get(key);
        if (memo != null) return memo;

        int minCfg = cfgMinY();
        int bestDist = Integer.MAX_VALUE;
        int level = Integer.MIN_VALUE;

        for (int dir = 0; dir < 8; dir++) {
            int dx = DX[dir];
            int dz = DZ[dir];
            double stepLen = (dx != 0 && dz != 0) ? DIAG : 1.0;
            for (int step = 1; step <= MARCH_MAX_DIST; step++) {
                int nx = worldX + dx * step;
                int nz = worldZ + dz * step;
                if (heightMapReader != null && heightMapReader.isOutOfBounds(nx, nz)) break;
                if (!waterLayer.isWater(nx, nz)) {
                    int d = (int) Math.round(step * stepLen);
                    if (d < bestDist) bestDist = d;
                    int h = heightMapReader.getHeight(nx, nz);
                    if (h >= minCfg && (level == Integer.MIN_VALUE || h < level)) {
                        level = h;
                    }
                    break;
                }
            }
        }

        int[] result = new int[]{bestDist, level};
        if (scanMemo.size() > SCAN_MEMO_MAX) scanMemo.clear();
        scanMemo.put(key, result);
        return result;
    }

    /**
     * Fallback water level when no valid shore is within reach (DEM nodata
     * holes): the lowest VALID height among neighboring water columns,
     * widening to +/-16 blocks; own height as the last resort.
     */
    private int localWaterSurface(int worldX, int worldZ, int ownHeight) {
        int minCfg = cfgMinY();

        int surface = Integer.MAX_VALUE;
        if (ownHeight >= minCfg) surface = ownHeight;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = worldX + dx;
                int nz = worldZ + dz;
                if (heightMapReader != null && heightMapReader.isOutOfBounds(nx, nz)) continue;
                if (!waterLayer.isWater(nx, nz)) continue;
                int nh = heightMapReader.getHeight(nx, nz);
                if (nh < minCfg) continue;
                if (nh < surface) surface = nh;
            }
        }
        if (surface != Integer.MAX_VALUE) return surface;

        for (int dx = -16; dx <= 16; dx += 4) {
            for (int dz = -16; dz <= 16; dz += 4) {
                if (dx == 0 && dz == 0) continue;
                int nx = worldX + dx;
                int nz = worldZ + dz;
                if (heightMapReader != null && heightMapReader.isOutOfBounds(nx, nz)) continue;
                if (!waterLayer.isWater(nx, nz)) continue;
                int nh = heightMapReader.getHeight(nx, nz);
                if (nh < minCfg) continue;
                if (nh < surface) surface = nh;
            }
        }
        if (surface != Integer.MAX_VALUE) return surface;

        return ownHeight;
    }

    /**
     * Water surface of the adjacent mask-water columns - the level against
     * which a shore land pixel seals. All 8 neighbors are checked (water
     * flows diagonally too), lakes resolve to their shared level, rivers to
     * their bank march; the MAX over the neighbors is used so the seal
     * holds against every adjacent body.
     */
    private int neighborWaterSurface(int worldX, int worldZ) {
        int best = Integer.MIN_VALUE;
        for (int dir = 0; dir < 8; dir++) {
            int nx = worldX + DX[dir];
            int nz = worldZ + DZ[dir];
            if (heightMapReader != null && heightMapReader.isOutOfBounds(nx, nz)) continue;
            if (!waterLayer.isWater(nx, nz)) continue;

            int[] lake = lakeInfoFor(nx, nz);
            int surface;
            if (lake[0] != Integer.MIN_VALUE) {
                surface = lake[0];
            } else {
                int[] scan = shoreScan(nx, nz);
                surface = scan[1] != Integer.MIN_VALUE
                        ? scan[1]
                        : localWaterSurface(nx, nz, heightMapReader.getHeight(nx, nz));
            }
            if (surface > best) best = surface;
        }
        return best;
    }

    @Override
    public void processColumn(int worldX, int worldZ, ColumnData columnData) {
        boolean isWaterMask = waterLayer.isWater(worldX, worldZ);

        if (!isWaterMask) {
            int waterNeighbors = 0;
            for (int dir = 0; dir < 8; dir++) {
                if (waterLayer.isWater(worldX + DX[dir], worldZ + DZ[dir])) waterNeighbors++;
            }

            if (waterNeighbors >= 1) {
                // SHORE SEAL: an edge land pixel is raised to exactly the
                // water level - its top block occupies the surface plane, so
                // the water cannot escape sideways, and the bank sits flush
                // with the waterline. Land already above the level keeps its
                // height (may get the gentle -1 soft bank, never below level).
                int waterSurface = neighborWaterSurface(worldX, worldZ);
                if (waterSurface != Integer.MIN_VALUE) {
                    if (columnData.finalHeight < waterSurface) {
                        columnData.finalHeight = waterSurface;
                    } else if (waterNeighbors >= 2 && columnData.finalHeight - 1 >= waterSurface) {
                        columnData.finalHeight -= 1;
                    }
                    return;
                }
            }

            if (waterNeighbors >= 2) {
                columnData.finalHeight -= 1;
            }
            return;
        }

        columnData.isWater = true;

        int ownHeight = columnData.finalHeight;
        int dist;
        int surface;

        // LEVEL + distance: lakes first (shared flat level + distance from
        // the lake shore), rivers via the per-pixel bank march
        int[] lake = lakeInfoFor(worldX, worldZ);
        if (lake[0] != Integer.MIN_VALUE) {
            surface = lake[0];
            dist = lake[1];
        } else {
            int[] scan = shoreScan(worldX, worldZ);
            surface = scan[1] != Integer.MIN_VALUE
                    ? scan[1]
                    : localWaterSurface(worldX, worldZ, ownHeight);
            dist = scan[0];
        }

        // DEPTH: the effective distance is the real one bent by a wave noise
        // (+- a few blocks), so the depth contours are wavy lines instead of
        // hard concentric rings. Depth 1 for ~5 blocks from the shore, then
        // +1 per 4 blocks out, capped. Beyond the reach = fully deep.
        int distEff = dist;
        if (dist != Integer.MAX_VALUE && dist < LAKE_LEVEL_UNREACHED) {
            double wave = getOrganicNoise(worldX, worldZ, 0.09);
            distEff = Math.max(1, dist + (int) Math.round(wave * 4.0));
        }
        int baseDepth = dist == Integer.MAX_VALUE || dist >= LAKE_LEVEL_UNREACHED
                ? DEPTH_CAP
                : (distEff <= DEPTH_FLAT_DIST)
                        ? 1
                        : (int) Math.min(DEPTH_CAP, 1 + Math.ceil((distEff - DEPTH_FLAT_DIST) / DEPTH_RAMP_BLOCKS_PER_STEP));

        // BED NOISE: finer-scale bumps make the bed rise or dip by a few
        // blocks so it never reads as a machine-cut staircase
        double bedNoise = getOrganicNoise(worldX, worldZ, 0.11);
        int offset = (int) Math.round(bedNoise * Math.min(0.8 + baseDepth * 0.35, 2.6));
        int depth = Math.max(1, Math.min(DEPTH_ABS_MAX, baseDepth + offset));

        // carve the bed; the clamp is the WORLD floor (terrain minY - 128),
        // so low-lying lakes can carve their full ramp below the surface -
        // independent of the config minY. Keep at least one block of water.
        int bed = surface - depth;
        int floor = worldFloorY();
        if (bed < floor) bed = floor;
        if (surface <= bed) surface = bed + 1;

        columnData.finalHeight = bed;
        columnData.waterLevel = surface;
        columnData.waterDepth = Math.max(1, surface - bed);

        columnData.surfaceBlock = getRiverbedBlockState(worldX, worldZ);
        columnData.underBlock = Blocks.DIRT.defaultBlockState();
    }
}
