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

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import ij.IJ;
import ij.ImagePlus;
import ij.gui.ImageCanvas;
import ij.gui.ViewportProvider;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/**
 * The pyramid view of a tiled multi-resolution image (Zarr, tiled TIFF): the ImagePlus
 * holds an overview level, when the view is zoomed in the canvas gets the pixels of the
 * finer levels from here (see ij.gui.ViewportProvider). For each view the coarsest level
 * with at least one pixel per screen pixel is sampled from its cached tiles. Missing
 * tiles are loaded in the background (the most recently requested first) and drawn from
 * a coarser level meanwhile; when a tile arrives the canvas is repainted.
 */
public class PyramidView implements ViewportProvider {

	private final TiledPyramid pyramid;
	private final int overview;
	private final ImagePlus imp;
	private final AtomicLong version = new AtomicLong();
	private final Set<String> pending = ConcurrentHashMap.newKeySet();
	private final ThreadPoolExecutor loader;
	private volatile boolean closed;
	/* For tests and the info: the level of the last view */
	private volatile int lastLevel = -1;

	public PyramidView(TiledPyramid pyramid, int overview, ImagePlus imp) {

		this.pyramid = pyramid;
		this.overview = overview;
		this.imp = imp;
		int threads = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));
		/* LIFO: the tiles of the current view first while panning and zooming */
		LinkedBlockingDeque<Runnable> queue = new LinkedBlockingDeque<Runnable>() {

			private static final long serialVersionUID = 1L;

			@Override
			public boolean offer(Runnable r) {

				return offerFirst(r);
			}
		};
		loader = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, queue, r -> {
			Thread t = new Thread(r, "Pyramid tile loader");
			t.setDaemon(true);
			return t;
		});
		loader.allowCoreThreadTimeOut(true);
	}

	/** The overview level suggested for a pyramid view: the coarsest level at most maxFactor times smaller than level 0. */
	public static int suggestOverview(TiledPyramid pyramid, double maxFactor) {

		int w0 = pyramid.getWidth(0);
		int best = 0;
		for(int l = 0; l < pyramid.getLevelCount(); l++)
			if((double)w0 / pyramid.getWidth(l) <= maxFactor + 1e-9)
				best = l;
		return best;
	}

	/** A whole plane of a level assembled from its tiles (read in parallel). */
	public static ImageProcessor readLevel(TiledPyramid p, int level, int t, int c, int z) throws Exception {

		return readRegion(p, level, t, c, z, 0, 0, p.getWidth(level), p.getHeight(level), true);
	}

	/**
	 * A region (x, y, w, h, in pixels of the level, clipped to it) of a plane of a level,
	 * assembled from its tiles (in parallel if parallel is true).
	 */
	public static ImageProcessor readRegion(TiledPyramid p, int level, int t, int c, int z, int x, int y, int w, int h, boolean parallel) throws Exception {

		int lw = p.getWidth(level), lh = p.getHeight(level);
		int x0 = Math.max(0, x), y0 = Math.max(0, y);
		int x1 = Math.min(lw, x + w), y1 = Math.min(lh, y + h);
		if(x1 <= x0 || y1 <= y0)
			throw new IllegalArgumentException("The region is outside of level " + level);
		int rw = x1 - x0, rh = y1 - y0;
		ImageProcessor ip = createProcessor(p.getBitDepth(), rw, rh);
		Object dst = ip.getPixels();
		int tw = p.getTileWidth(level), th = p.getTileHeight(level);
		int tx0 = x0 / tw, ty0 = y0 / th, tx1 = (x1 - 1) / tw, ty1 = (y1 - 1) / th;
		int ntx = tx1 - tx0 + 1, nty = ty1 - ty0 + 1;
		Exception[] error = new Exception[1];
		IntStream range = IntStream.range(0, ntx * nty);
		(parallel ? range.parallel() : range).forEach(i -> {
			try {
				Tile tile = p.readTile(level, t, c, z, tx0 + i % ntx, ty0 + i / ntx);
				/* The part of the tile inside the region */
				int ax = Math.max(x0, tile.x), ay = Math.max(y0, tile.y);
				int bx = Math.min(x1, Math.min(lw, tile.x + tile.width)), by = Math.min(y1, Math.min(lh, tile.y + tile.height));
				for(int yy = ay; yy < by; yy++)
					System.arraycopy(tile.pixels, (yy - tile.y) * tile.width + (ax - tile.x), dst, (yy - y0) * rw + (ax - x0), bx - ax);
			} catch(Exception e) {
				error[0] = e;
			}
		});
		if(error[0] != null)
			throw error[0];
		return ip;
	}

	public TiledPyramid getPyramid() {

		return pyramid;
	}

	static ImageProcessor createProcessor(int bits, int w, int h) {

		switch(bits) {
			case 8:
				return new ByteProcessor(w, h);
			case 16:
				return new ShortProcessor(w, h);
			case 24:
				return new ColorProcessor(w, h);
			default:
				return new FloatProcessor(w, h);
		}
	}

	public int getOverviewLevel() {

		return overview;
	}

	public int getLastLevel() {

		return lastLevel;
	}

	@Override
	public double getMaxDetail() {

		return (double)pyramid.getWidth(0) / pyramid.getWidth(overview);
	}

	/**
	 * The plane of a level for the z of the image. Pyramids reduced in z (e.g. electron
	 * microscopy volumes): the plane of the level that contains it (the image has the planes of
	 * level 0 or of its own level).
	 */
	public int levelZ(int level, int z) {

		int d = pyramid.getDepth(level), n = Math.max(1, imp.getNSlices());
		if(d == n)
			return z;
		return Math.min(d - 1, Math.max(0, (int)((z + 0.5) * d / n)));
	}

	@Override
	public double[] getPixelValue(int c, int z, int t, double x, double y) {

		if(closed)
			return null;
		double fx = x * pyramid.getWidth(0) / pyramid.getWidth(overview), fy = y * pyramid.getHeight(0) / pyramid.getHeight(overview);
		/* The finest level with a loaded tile at the position */
		for(int l = 0; l < overview; l++) {
			int lw = pyramid.getWidth(l), lh = pyramid.getHeight(l);
			int lx = (int)Math.min(lw - 1, Math.max(0, Math.floor(x * lw / pyramid.getWidth(overview))));
			int ly = (int)Math.min(lh - 1, Math.max(0, Math.floor(y * lh / pyramid.getHeight(overview))));
			Tile tile = pyramid.getCachedTile(l, t, c, levelZ(l, z), lx / pyramid.getTileWidth(l), ly / pyramid.getTileHeight(l));
			if(tile == null)
				continue;
			int k = (ly - tile.y) * tile.width + (lx - tile.x);
			double v;
			if(tile.pixels instanceof byte[] b)
				v = b[k] & 255;
			else if(tile.pixels instanceof short[] s)
				v = s[k] & 65535;
			else if(tile.pixels instanceof int[] rgb)
				v = rgb[k];
			else
				v = ((float[])tile.pixels)[k];
			return new double[]{v, Math.floor(fx), Math.floor(fy), (double)lw / pyramid.getWidth(overview)};
		}
		/* The image (the overview level) */
		ImageProcessor ip = imp.getProcessor();
		int ox = (int)Math.min(ip.getWidth() - 1, Math.max(0, Math.floor(x))), oy = (int)Math.min(ip.getHeight() - 1, Math.max(0, Math.floor(y)));
		double v = ip.getBitDepth() == 32 ? ip.getPixelValue(ox, oy) : ip.getPixel(ox, oy);
		return new double[]{v, Math.floor(fx), Math.floor(fy), 1};
	}

	@Override
	public long getVersion() {

		return version.get();
	}

	@Override
	public ImageProcessor getViewportPixels(int c, int z, int t, int x, int y, int w, int h, int vw, int vh) {

		if(closed)
			return null;
		/* Samples per overview pixel: the coarsest level with at least that density */
		double density = Math.max((double)vw / w, (double)vh / h);
		int level = overview;
		for(int l = overview; l >= 0; l--) {
			level = l;
			if((double)pyramid.getWidth(l) / pyramid.getWidth(overview) >= density - 1e-6)
				break;
		}
		lastLevel = level;
		if(level == overview)
			return null; // the image itself
		ImageProcessor vp = createProcessor(pyramid.getBitDepth(), vw, vh);
		boolean[] missing = new boolean[vw * vh];
		java.util.Arrays.fill(missing, true);
		/* The chosen level, then coarser ones for the pixels of tiles that are not loaded yet */
		boolean request = true;
		for(int l = level; l <= overview; l++) {
			int left = sample(l, c, z, t, x, y, w, h, vw, vh, vp.getPixels(), missing, request, l == overview);
			request = false;
			if(left == 0)
				break;
		}
		return vp;
	}

	/*
	 * Samples level l for the pixels still missing (nearest neighbour at the pixel centres) from
	 * its cached tiles; requests missing tiles (request) or reads them now (load: the overview
	 * level, as a last resort). Returns the number of pixels still missing.
	 */
	private int sample(int l, int c, int zImage, int t, int x, int y, int w, int h, int vw, int vh, Object dst, boolean[] missing, boolean request, boolean load) {

		int z = levelZ(l, zImage);

		double sx = (double)pyramid.getWidth(l) / pyramid.getWidth(overview);
		double sy = (double)pyramid.getHeight(l) / pyramid.getHeight(overview);
		int lw = pyramid.getWidth(l), lh = pyramid.getHeight(l);
		int tw = pyramid.getTileWidth(l), th = pyramid.getTileHeight(l);
		int[] xs = new int[vw];
		for(int i = 0; i < vw; i++)
			xs[i] = Math.min(lw - 1, (int)((x + (i + 0.5) * w / vw) * sx));
		int[] ys = new int[vh];
		for(int j = 0; j < vh; j++)
			ys[j] = Math.min(lh - 1, (int)((y + (j + 0.5) * h / vh) * sy));
		int tx0 = xs[0] / tw, tx1 = xs[vw - 1] / tw, ty0 = ys[0] / th, ty1 = ys[vh - 1] / th;
		int ntx = tx1 - tx0 + 1, nty = ty1 - ty0 + 1;
		Tile[] tiles = new Tile[ntx * nty];
		for(int ty = ty0; ty <= ty1; ty++) {
			for(int tx = tx0; tx <= tx1; tx++) {
				Tile tile = pyramid.getCachedTile(l, t, c, z, tx, ty);
				if(tile == null && load) {
					try {
						tile = pyramid.readTile(l, t, c, z, tx, ty);
					} catch(Exception e) {
						IJ.log("Pyramid tile: " + e);
					}
				}
				tiles[(ty - ty0) * ntx + (tx - tx0)] = tile;
			}
		}
		if(request) {
			/* Farthest from the centre first: the LIFO queue loads the centre first */
			double cx = (tx0 + tx1) / 2.0, cy = (ty0 + ty1) / 2.0;
			List<int[]> wanted = new ArrayList<>();
			for(int ty = ty0; ty <= ty1; ty++)
				for(int tx = tx0; tx <= tx1; tx++)
					if(tiles[(ty - ty0) * ntx + (tx - tx0)] == null)
						wanted.add(new int[]{tx, ty});
			wanted.sort((a, b) -> Double.compare(Math.hypot(b[0] - cx, b[1] - cy), Math.hypot(a[0] - cx, a[1] - cy)));
			for(int[] tt : wanted)
				requestTile(l, t, c, z, tt[0], tt[1]);
		}
		int[] left = new int[vh];
		IntStream.range(0, vh).parallel().forEach(j -> {
			int ly = ys[j];
			int tyi = ly / th - ty0;
			int row = j * vw;
			int n = 0;
			for(int i = 0; i < vw; i++) {
				if(!missing[row + i])
					continue;
				int lx = xs[i];
				Tile tile = tiles[tyi * ntx + (lx / tw - tx0)];
				if(tile == null) {
					n++;
					continue;
				}
				int k = (ly - tile.y) * tile.width + (lx - tile.x);
				if(dst instanceof byte[] d)
					d[row + i] = ((byte[])tile.pixels)[k];
				else if(dst instanceof short[] d)
					d[row + i] = ((short[])tile.pixels)[k];
				else if(dst instanceof int[] d)
					d[row + i] = ((int[])tile.pixels)[k];
				else
					((float[])dst)[row + i] = ((float[])tile.pixels)[k];
				missing[row + i] = false;
			}
			left[j] = n;
		});
		int sum = 0;
		for(int n : left)
			sum += n;
		return sum;
	}

	private void requestTile(int l, int t, int c, int z, int tx, int ty) {

		String key = l + "/" + t + "/" + c + "/" + z + "/" + tx + "/" + ty;
		if(!pending.add(key))
			return;
		loader.execute(() -> {
			try {
				if(!closed && pyramid.getCachedTile(l, t, c, z, tx, ty) == null)
					pyramid.readTile(l, t, c, z, tx, ty);
			} catch(Exception e) {
				IJ.log("Pyramid tile " + key + ": " + e);
			} finally {
				pending.remove(key);
			}
			if(closed)
				return;
			version.incrementAndGet();
			ImageCanvas ic = imp.getCanvas();
			if(ic != null)
				ic.repaint();
		});
	}

	/**
	 * The image stops using the view (it was changed, e.g. by a filter): the waiting tile
	 * requests are dropped and the cached tiles freed (the loader threads end when idle).
	 * Active again (e.g. after Undo): tiles are loaded again as needed.
	 */
	@Override
	public void setActive(boolean active) {

		if(active)
			return;
		loader.getQueue().clear();
		pending.clear();
		pyramid.clearCache();
	}

	/** Stops loading (the image was closed). */
	public void close() {

		closed = true;
		loader.shutdownNow();
	}
}
