/*******************************************************************************
 * Copyright (c) 2026 M. Austenfeld
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     M. Austenfeld
 *******************************************************************************/
package zarrswt;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

import ij.IJ;

/**
 * The lower resolution levels of an image that has only its full resolution (level 0), e.g. a
 * large TIFF in strips or a large JPEG: level k has 2^k x 2^k level-0 pixels per pixel (their
 * mean; RGB per channel). The levels are computed from the tiles (or strips) of level 0:
 * <ul>
 * <li>the coarser levels (from the finest level that fits into the memory budget) in one pass
 * over all tiles of level 0, when the first of them is read; then they are kept in memory;</li>
 * <li>the finer levels (between level 0 and the levels in memory) when a tile is read: a band of
 * tiles from the level-0 tiles that cover it (images in strips: the whole width of the band,
 * because each strip is read in its whole width), kept in a cache.</li>
 * </ul>
 * Used by readers of images without stored levels (see the TIFF and JPEG readers).
 */
public final class ComputedLevels {

	/** Reads a tile of level 0 without caching it (the passes read each tile once). */
	public interface Source {

		Tile read(int tileX, int tileY) throws Exception;
	}

	/** The tile size of the computed levels. */
	public static final int TILE = 512;
	/** The memory of the finest level kept in memory (at most; less if the free memory is smaller; settable for tests). */
	public static volatile long memoryLevelsBytes = 256L << 20;
	/** The same if this is at most 1/8 of the free memory: a finer level can be shown without decoding. */
	public static volatile long largeMemoryLevelsBytes = 512L << 20;
	/* The sums of the rows being reduced and the decoded level-0 tiles of one batch */
	private static final long ACC_BUDGET = 96L << 20, DECODE_BUDGET = 768L << 20;
	private static final long CACHE_BYTES = 256L << 20;
	private final TiledPyramid base;
	private final Source source;
	/* The tiles (or strips) of level 0 that the source reads */
	private final int srcTileW, srcTileH;
	private final int w0, h0, levels;
	private final Object memoryLock = new Object();
	private volatile int memoryLevel = -1;
	/* The pixels of the levels kept in memory (index: the level), null before the pass */
	private volatile Object[] memory;
	private final LinkedHashMap<Long, Tile> cache = new LinkedHashMap<>(256, 0.75f, true);
	private long cachedBytes;
	private final ConcurrentHashMap<Long, FutureTask<Void>> bands = new ConcurrentHashMap<>();
	/* Images in strips: the tiles of level 0, which keep the region shown (see setView()) */
	private java.util.function.Supplier<StripTiles> level0;
	private volatile Rectangle view;
	/* The pixels of level 0 kept for a region (bytes, at most) */
	private static final long VIEW_BYTES = 128L << 20;

	/**
	 * @param base     the image (its level 0: size, bit depth)
	 * @param srcTileW the width of the tiles of level 0 that the source reads (the image width for strips)
	 * @param srcTileH their height
	 * @param source   reads the tiles of level 0 (uncached)
	 */
	public ComputedLevels(TiledPyramid base, int srcTileW, int srcTileH, Source source) {

		this.base = base;
		this.source = source;
		this.srcTileW = srcTileW;
		this.srcTileH = srcTileH;
		this.w0 = base.getWidth(0);
		this.h0 = base.getHeight(0);
		int l = 1;
		while(Math.max(ceilDiv(w0, 1 << (l - 1)), ceilDiv(h0, 1 << (l - 1))) > TILE && l < 30)
			l++;
		this.levels = l;
	}

	/** Images in strips: the tiles of level 0 that keep the region shown when it is decoded for a finer level. */
	public void setLevel0(java.util.function.Supplier<StripTiles> tiles) {

		level0 = tiles;
	}

	/** The region shown, in pixels of level 0 (see TiledPyramid.setView()). */
	public void setView(int x, int y, int w, int h) {

		view = new Rectangle(x, y, w, h).intersection(new Rectangle(0, 0, w0, h0));
	}

	/** True for the levels computed in bands of the whole width (images in strips, not the levels in memory). */
	public boolean isReadInRows(int level) {

		return srcTileW >= w0 && level < getMemoryLevel();
	}

	/** The number of levels, level 0 included. */
	public int getLevelCount() {

		return levels;
	}

	public int getWidth(int level) {

		return ceilDiv(w0, 1 << level);
	}

	public int getHeight(int level) {

		return ceilDiv(h0, 1 << level);
	}

	/** The first level kept in memory (computed in one pass over level 0). */
	public int getMemoryLevel() {

		int m = memoryLevel;
		if(m < 0) {
			int bpp = bytesPerPixel(base.getBitDepth());
			Runtime rt = Runtime.getRuntime();
			long free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory());
			long budget = Math.max(Math.min(memoryLevelsBytes, free / 4), Math.min(largeMemoryLevelsBytes, free / 8));
			m = levels - 1;
			for(int k = 1; k < levels; k++)
				if((long)getWidth(k) * getHeight(k) * bpp <= budget) {
					m = k;
					break;
				}
			memoryLevel = m;
		}
		return m;
	}

	/** True if the levels in memory have been computed. */
	public boolean isComputed() {

		return memory != null;
	}

	private static int ceilDiv(int a, int b) {

		return (int)(((long)a + b - 1) / b);
	}

	private static int bytesPerPixel(int bits) {

		return bits == 8 ? 1 : bits == 16 ? 2 : bits == 64 ? 8 : 4;
	}

	private static long key(int level, int x, int y) {

		return (long)level << 56 | (long)(x & 0xfffffff) << 28 | (y & 0xfffffff);
	}

	/** A tile of a computed level (1 - getLevelCount()-1) from the cache, or null (does not compute). */
	public Tile getCachedTile(int level, int tileX, int tileY) {

		synchronized(cache) {
			Tile t = cache.get(key(level, tileX, tileY));
			if(t != null)
				return t;
		}
		Object[] mem = memory;
		if(mem != null && level >= memoryLevel)
			return cut(mem, level, tileX, tileY);
		return null;
	}

	/** A tile of a computed level (1 - getLevelCount()-1): computed if needed. */
	public Tile readTile(int level, int tileX, int tileY) throws Exception {

		Tile t = getCachedTile(level, tileX, tileY);
		if(t != null)
			return t;
		if(tileX * TILE >= getWidth(level) || tileY * TILE >= getHeight(level))
			throw new IllegalArgumentException("No tile " + tileX + ", " + tileY + " in level " + level);
		if(level >= getMemoryLevel())
			return cut(computeMemoryLevels(), level, tileX, tileY);
		/*
		 * A band of the finer levels: for images in strips all tiles of the row, in the view those
		 * shown and a view width on both sides; else the tile
		 */
		boolean strips = srcTileW >= w0;
		long bandKey = key(level, strips ? -1 : tileX, tileY);
		/* A second try if the band was computed at the same time for another part of the row */
		for(int i = 0; i < 2; i++) {
			FutureTask<Void> task = new FutureTask<>(() -> {
				int[] columns = strips ? columns(level, tileX, tileY) : new int[]{tileX, tileX};
				computeBand(level, columns[0], columns[1], tileY);
				return null;
			});
			FutureTask<Void> running = bands.putIfAbsent(bandKey, task);
			try {
				if(running == null)
					task.run();
				(running != null ? running : task).get();
			} catch(ExecutionException e) {
				throw e.getCause() instanceof Exception ex ? ex : e;
			} finally {
				if(running == null)
					bands.remove(bandKey);
			}
			t = getCachedTile(level, tileX, tileY);
			if(t != null)
				return t;
			if(running == null)
				break;
		}
		return computeTile(level, tileX, tileY); // evicted at once (a tiny cache): the tile alone
	}

	/* The first and the last tile computed with a tile: the view and its width on both sides, or the whole row */
	private int[] columns(int level, int tileX, int tileY) {

		int last = (getWidth(level) - 1) / TILE, size = TILE << level;
		Rectangle v = view;
		if(v != null && !v.isEmpty() && (long)tileY * size < v.y + v.height && (tileY + 1L) * size > v.y) {
			int c0 = Math.max(0, v.x - v.width) / size, c1 = (int)Math.min(last, (v.x + 2L * v.width) / size);
			if(tileX >= c0 && tileX <= c1)
				return new int[]{c0, c1};
		}
		return new int[]{0, last};
	}

	/* The part of the view whose level-0 pixels are kept: its centre if it is too large */
	private Rectangle keptRegion() {

		Rectangle v = view;
		if(v == null || v.isEmpty())
			return null;
		double f = Math.sqrt((double)VIEW_BYTES / bytesPerPixel(base.getBitDepth()) / ((double)v.width * v.height));
		if(f >= 1)
			return v;
		int w = (int)(v.width * f), h = (int)(v.height * f);
		return new Rectangle(v.x + (v.width - w) / 2, v.y + (v.height - h) / 2, w, h);
	}

	/* The tile of a level in memory (cached, a copy of its part of the level) */
	private Tile cut(Object[] mem, int level, int tileX, int tileY) {

		int lw = getWidth(level), lh = getHeight(level);
		int x = tileX * TILE, y = tileY * TILE, tw = Math.min(TILE, lw - x), th = Math.min(TILE, lh - y);
		Object px = newPixels(tw * th);
		for(int j = 0; j < th; j++)
			System.arraycopy(mem[level], (y + j) * lw + x, px, j * tw, tw);
		Tile t = new Tile(x, y, tw, th, px);
		put(level, tileX, tileY, t);
		return t;
	}

	private void put(int level, int tileX, int tileY, Tile t) {

		long size = (long)t.width * t.height * bytesPerPixel(base.getBitDepth());
		synchronized(cache) {
			if(cache.put(key(level, tileX, tileY), t) == null)
				cachedBytes += size;
			var it = cache.entrySet().iterator();
			while(cachedBytes > CACHE_BYTES && it.hasNext()) {
				Tile old = it.next().getValue();
				if(old == t)
					break;
				cachedBytes -= (long)old.width * old.height * bytesPerPixel(base.getBitDepth());
				it.remove();
			}
		}
	}

	private Object newPixels(int n) {

		switch(base.getBitDepth()) {
			case 8:
				return new byte[n];
			case 16:
				return new short[n];
			case 24:
				return new int[n];
			case 64:
				return new double[n];
			default:
				return new float[n];
		}
	}

	/**
	 * Computes the levels kept in memory (once): the finest of them in one pass over all tiles
	 * of level 0, the coarser ones from it. Shows the progress in the status bar.
	 */
	public Object[] computeMemoryLevels() throws Exception {

		Object[] mem = memory;
		if(mem != null)
			return mem;
		synchronized(memoryLock) {
			if(memory != null)
				return memory;
			int m = getMemoryLevel();
			Object[] levelsInMemory = new Object[levels];
			int mw = getWidth(m), mh = getHeight(m);
			for(int k = m; k < levels; k++)
				levelsInMemory[k] = newPixels(getWidth(k) * getHeight(k));
			long t0 = System.currentTimeMillis();
			/* The coarser levels from the sums of level m (exact means, not means of rounded means) */
			Chain chain = new Chain(m, levelsInMemory, base.getBitDepth() == 24 ? 3 : 1);
			reduce(1 << m, 0, mw, 0, mh, levelsInMemory[m], "Computing the overview of level 0 (" + w0 + " x " + h0 + ")", chain);
			IJ.showStatus("Overview computed in " + (System.currentTimeMillis() - t0) / 1000.0 + " s");
			memory = levelsInMemory;
			return levelsInMemory;
		}
	}

	/* A band of a finer level (the tiles tileX0 - tileX1 of a row), its tiles into the cache */
	private void computeBand(int level, int tileX0, int tileX1, int tileY) throws Exception {

		int lw = getWidth(level), lh = getHeight(level);
		int ox0 = tileX0 * TILE, ox1 = Math.min(lw, (tileX1 + 1) * TILE);
		int oy0 = tileY * TILE, oy1 = Math.min(lh, oy0 + TILE);
		int bw = ox1 - ox0, bh = oy1 - oy0;
		Object band = newPixels(bw * bh);
		reduce(1 << level, ox0, ox1, oy0, oy1, band, null, null);
		for(int x = ox0; x < ox1; x += TILE) {
			int tw = Math.min(TILE, ox1 - x);
			Object px = newPixels(tw * bh);
			for(int j = 0; j < bh; j++)
				System.arraycopy(band, j * bw + (x - ox0), px, j * tw, tw);
			put(level, x / TILE, tileY, new Tile(x, oy0, tw, bh, px));
		}
	}

	private Tile computeTile(int level, int tileX, int tileY) throws Exception {

		int lw = getWidth(level), lh = getHeight(level);
		int x = tileX * TILE, y = tileY * TILE, tw = Math.min(TILE, lw - x), th = Math.min(TILE, lh - y);
		Object px = newPixels(tw * th);
		reduce(1 << level, x, x + tw, y, y + th, px, null, null);
		return new Tile(x, y, tw, th, px);
	}

	/* The sums of one output row (and its lock) */
	private static final class Acc {

		final double[] sum;

		Acc(int n) {

			sum = new double[n];
		}
	}

	/*
	 * The means of the level-0 pixels in blocks of f x f for the output rows oy0 - oy1 and the
	 * columns ox0 - ox1 (of the level with the factor f) into dst (width ox1 - ox0). The level-0
	 * tiles are read in batches of tile rows (in parallel); an output row is written when all
	 * its level-0 rows have been added.
	 */
	private void reduce(int f, int ox0, int ox1, int oy0, int oy1, Object dst, String status, Chain chain) throws Exception {

		int bits = base.getBitDepth(), ch = bits == 24 ? 3 : 1;
		int tw0 = srcTileW, th0 = srcTileH;
		int c0 = ox0 * f, c1 = (int)Math.min(w0, (long)ox1 * f), r0 = oy0 * f, r1 = (int)Math.min(h0, (long)oy1 * f);
		int ow = ox1 - ox0;
		int tx0 = c0 / tw0, tx1 = (c1 - 1) / tw0, ty0 = r0 / th0, ty1 = (r1 - 1) / th0;
		int ntx = tx1 - tx0 + 1;
		/* The tile rows of a batch: the sums of the open output rows and the decoded tiles within budgets */
		long rowBytes = (long)ow * ch * 8;
		long openRows = Math.max(1, Math.min(th0, r1 - r0) / f) + 1;
		long tileBytes = (long)Math.min(tw0, w0) * Math.min(th0, h0) * (bytesPerPixel(bits) + 4L);
		int cores = Runtime.getRuntime().availableProcessors();
		int batch = (int)Math.max(1, Math.min(cores, Math.min(ACC_BUDGET / rowBytes / openRows, DECODE_BUDGET / (tileBytes * ntx))));
		Map<Integer, Acc> accs = new ConcurrentHashMap<>();
		/* Bands for the view (not the pass over the whole image): the level-0 pixels shown are kept for zooming in */
		StripTiles strips = status == null && srcTileW >= w0 && level0 != null ? level0.get() : null;
		Rectangle kept = strips != null ? keptRegion() : null;
		int rows = ty1 - ty0 + 1;
		AtomicInteger done = new AtomicInteger();
		for(int b = ty0; b <= ty1; b += batch) {
			int first = b, last = Math.min(ty1, b + batch - 1);
			int n = (last - first + 1) * ntx;
			Parallel.run(n, i -> {
				Tile t = source.read(tx0 + i % ntx, first + i / ntx);
				add(t, f, c0, c1, r0, r1, ox0, ow, ch, accs);
				if(kept != null)
					strips.offer(t, kept);
			});
			/* The output rows whose level-0 rows have all been added */
			int added = (int)Math.min(r1, (long)(last + 1) * th0);
			List<Integer> complete = new ArrayList<>();
			for(int o : accs.keySet())
				if(Math.min(r1, (o + 1L) * f) <= added)
					complete.add(o);
			Collections.sort(complete);
			writeRows(complete, accs, f, c0, c1, r0, r1, ox0, ow, oy0, ch, dst, chain);
			int d = done.addAndGet(last - first + 1);
			if(status != null) {
				IJ.showStatus(status + ": " + d + "/" + rows);
				IJ.showProgress(d, rows);
			}
		}
		List<Integer> rest = new ArrayList<>(accs.keySet());
		Collections.sort(rest);
		writeRows(rest, accs, f, c0, c1, r0, r1, ox0, ow, oy0, ch, dst, chain);
		if(status != null)
			IJ.showProgress(1.0);
	}

	/* Writes finished output rows (in parallel) and passes their sums on (in order) */
	private void writeRows(List<Integer> rows, Map<Integer, Acc> accs, int f, int c0, int c1, int r0, int r1, int ox0, int ow, int oy0, int ch, Object dst, Chain chain)
			throws Exception {

		if(rows.isEmpty())
			return;
		Parallel.run(rows.size(), i -> {
			int o = rows.get(i);
			write(accs.get(o), o, f, c0, c1, r0, r1, ox0, ow, oy0, ch, dst);
		});
		for(int o : rows) {
			Acc a = accs.remove(o);
			if(chain != null)
				chain.add(0, o, a.sum);
		}
	}

	/* Adds the pixels of a level-0 tile to the sums of its output rows */
	private void add(Tile t, int f, int c0, int c1, int r0, int r1, int ox0, int ow, int ch, Map<Integer, Acc> accs) {

		int ya = Math.max(r0, t.y), yb = Math.min(Math.min(r1, h0), t.y + t.height);
		int xa = Math.max(c0, t.x), xb = Math.min(Math.min(c1, w0), t.x + t.width);
		if(ya >= yb || xa >= xb)
			return;
		Object px = t.pixels;
		int sh = Integer.numberOfTrailingZeros(f); // f is a power of two
		/* The sums of the tile for one output row, added to the row under its lock */
		int oxa = (xa >> sh) - ox0, oxb = ((xb - 1) >> sh) - ox0;
		double[] local = new double[(oxb - oxa + 1) * ch];
		int y = ya;
		while(y < yb) {
			int o = y >> sh;
			int yEnd = Math.min(yb, (o + 1) * f);
			java.util.Arrays.fill(local, 0);
			for(int yy = y; yy < yEnd; yy++) {
				int row = (yy - t.y) * t.width - t.x;
				if(px instanceof byte[] b) {
					for(int x = xa; x < xb; x++)
						local[(x >> sh) - ox0 - oxa] += b[row + x] & 255;
				} else if(px instanceof short[] s) {
					for(int x = xa; x < xb; x++)
						local[(x >> sh) - ox0 - oxa] += s[row + x] & 65535;
				} else if(px instanceof int[] rgb) {
					for(int x = xa; x < xb; x++) {
						int v = rgb[row + x], k = ((x >> sh) - ox0 - oxa) * 3;
						local[k] += (v >> 16) & 255;
						local[k + 1] += (v >> 8) & 255;
						local[k + 2] += v & 255;
					}
				} else if(px instanceof float[] fl) {
					for(int x = xa; x < xb; x++)
						local[(x >> sh) - ox0 - oxa] += fl[row + x];
				} else {
					double[] d = (double[])px;
					for(int x = xa; x < xb; x++)
						local[(x >> sh) - ox0 - oxa] += d[row + x];
				}
			}
			Acc a = accs.computeIfAbsent(o, k -> new Acc(ow * ch));
			synchronized(a) {
				int at = oxa * ch;
				for(int i = 0; i < local.length; i++)
					a.sum[at + i] += local[i];
			}
			y = yEnd;
		}
	}

	/* Writes the means of an output row */
	private static void write(Acc a, int o, int f, int c0, int c1, int r0, int r1, int ox0, int ow, int oy0, int ch, Object dst) {

		int rowsIn = (int)(Math.min(r1, (o + 1L) * f) - Math.max(r0, (long)o * f));
		int at = (o - oy0) * ow;
		for(int i = 0; i < ow; i++) {
			int ox = ox0 + i;
			int colsIn = (int)(Math.min(c1, (ox + 1L) * f) - Math.max(c0, (long)ox * f));
			double n = Math.max(1, (double)rowsIn * colsIn);
			if(dst instanceof byte[] b)
				b[at + i] = (byte)Math.round(a.sum[i] / n);
			else if(dst instanceof short[] s)
				s[at + i] = (short)Math.round(a.sum[i] / n);
			else if(dst instanceof int[] rgb) {
				int r = (int)Math.round(a.sum[i * 3] / n), g = (int)Math.round(a.sum[i * 3 + 1] / n), bl = (int)Math.round(a.sum[i * 3 + 2] / n);
				rgb[at + i] = 0xff000000 | r << 16 | g << 8 | bl;
			} else if(dst instanceof float[] fl)
				fl[at + i] = (float)(a.sum[i] / n);
			else
				((double[])dst)[at + i] = a.sum[i] / n;
		}
	}

	/*
	 * The levels above the level m of a pass: the sums of each finished row are added to the
	 * row of the next level (2 x 2 pixels); its row is written when its rows below are added
	 */
	private final class Chain {

		final int m, ch;
		final Object[] dst;
		final List<Map<Integer, Acc>> accs = new ArrayList<>();
		final List<Map<Integer, Integer>> added = new ArrayList<>();

		Chain(int m, Object[] dst, int ch) {

			this.m = m;
			this.dst = dst;
			this.ch = ch;
			for(int k = m; k < levels; k++) {
				accs.add(new java.util.HashMap<>());
				added.add(new java.util.HashMap<>());
			}
		}

		/* The sums of row o of level m + j (all its columns) */
		void add(int j, int o, double[] sum) {

			int k = m + j;
			if(k + 1 >= levels)
				return;
			int pw = getWidth(k + 1), cw = getWidth(k), ch0 = getHeight(k);
			int po = o >> 1;
			Acc a = accs.get(j + 1).computeIfAbsent(po, x -> new Acc(pw * ch));
			for(int i = 0; i < cw; i++) {
				int at = (i >> 1) * ch;
				for(int c = 0; c < ch; c++)
					a.sum[at + c] += sum[i * ch + c];
			}
			int n = added.get(j + 1).merge(po, 1, Integer::sum);
			if(n == Math.min(2, ch0 - 2 * po)) {
				accs.get(j + 1).remove(po);
				added.get(j + 1).remove(po);
				int F = 1 << (k + 1);
				write(a, po, F, 0, w0, 0, h0, 0, pw, 0, ch, dst[k + 1]);
				add(j + 1, po, a.sum);
			}
		}
	}

	/** Frees the cached tiles of the finer levels (the levels in memory stay). */
	public void clearCache() {

		synchronized(cache) {
			cache.clear();
			cachedBytes = 0;
		}
	}

	/** Frees everything (e.g. when the bit depth of the pixels changes): computed again when read. */
	public void reset() {

		synchronized(memoryLock) {
			memory = null;
			memoryLevel = -1;
		}
		clearCache();
	}
}
