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

import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * Virtual tiles of an image stored in bands of its whole width (TIFF strips, rows of JPEG
 * MCUs). A band of a wide image is large (e.g. 55,000 x 128 RGB pixels: 28 MB): a cache of
 * whole bands holds only a few, fewer than the view needs, and the bands are read again and
 * again. Here a band is read once and cut into tiles of TILE columns; the requested tile and its
 * neighbours (the view requests the visible tiles) are cached, so the cache holds the visible
 * part of many bands.
 */
public final class StripTiles {

	/** Reads a band: the pixels (width x the rows of the band) of the image. */
	public interface Band {

		Object read(int band) throws Exception;
	}

	public static final int TILE = 512;
	/* The tiles cached on each side of the requested one (wider than the view: a screen of 5000 pixels) */
	private static final int NEIGHBOURS = 6;
	private final int width, height, bandHeight, bytesPerPixel;
	private final long maxBytes;
	private final Band reader;
	private final LinkedHashMap<Long, Tile> cache = new LinkedHashMap<>(256, 0.75f, true);
	private long bytes;
	private final ConcurrentHashMap<Integer, FutureTask<Object>> reading = new ConcurrentHashMap<>();

	/**
	 * @param width         the width of the image (of the bands)
	 * @param height        the height of the image
	 * @param bandHeight    the rows of a band (the last band may have less)
	 * @param bytesPerPixel the memory of a pixel (for the cache size)
	 * @param maxBytes      the size of the cache
	 * @param reader        reads a band
	 */
	public StripTiles(int width, int height, int bandHeight, int bytesPerPixel, long maxBytes, Band reader) {

		this.width = width;
		this.height = height;
		this.bandHeight = bandHeight;
		this.bytesPerPixel = bytesPerPixel;
		this.maxBytes = maxBytes;
		this.reader = reader;
	}

	public int getTileWidth() {

		return Math.min(TILE, width);
	}

	public int getTileHeight() {

		return bandHeight;
	}

	private static long key(int x, int y) {

		return (long)x << 32 | (y & 0xffffffffL);
	}

	public Tile getCached(int tileX, int tileY) {

		synchronized(cache) {
			return cache.get(key(tileX, tileY));
		}
	}

	public Tile read(int tileX, int tileY) throws Exception {

		Tile t = getCached(tileX, tileY);
		if(t != null)
			return t;
		/* One read of a band at a time (other tiles of the band wait for it) */
		FutureTask<Object> task = new FutureTask<>(() -> reader.read(tileY));
		FutureTask<Object> running = reading.putIfAbsent(tileY, task);
		Object band;
		try {
			if(running == null)
				task.run();
			band = (running != null ? running : task).get();
		} catch(ExecutionException e) {
			throw e.getCause() instanceof Exception ex ? ex : e;
		} finally {
			if(running == null)
				reading.remove(tileY);
		}
		int rows = Math.min(bandHeight, height - tileY * bandHeight);
		int tw = getTileWidth(), across = (width + tw - 1) / tw;
		Tile requested = null;
		int c0 = Math.max(0, tileX - NEIGHBOURS), c1 = Math.min(across - 1, tileX + NEIGHBOURS);
		/* The neighbours first, the requested tile last (the most recent in the cache) */
		for(int c = c0; c <= c1; c++) {
			if(c == tileX)
				continue;
			put(c, tileY, cut(band, c, tileY, rows), false);
		}
		requested = cut(band, tileX, tileY, rows);
		put(tileX, tileY, requested, true);
		return requested;
	}

	private Tile cut(Object band, int c, int tileY, int rows) {

		int tw = getTileWidth(), x = c * tw, w = Math.min(tw, width - x);
		Object px = java.lang.reflect.Array.newInstance(band.getClass().getComponentType(), w * rows);
		for(int j = 0; j < rows; j++)
			System.arraycopy(band, j * width + x, px, j * w, w);
		return new Tile(x, tileY * bandHeight, w, rows, px);
	}

	private void put(int c, int r, Tile t, boolean replace) {

		long k = key(c, r);
		synchronized(cache) {
			if(!replace && cache.containsKey(k))
				return; // a cached neighbour keeps its place
			if(cache.put(k, t) == null)
				bytes += (long)t.width * t.height * bytesPerPixel;
			var it = cache.entrySet().iterator();
			while(bytes > maxBytes && it.hasNext()) {
				var e = it.next();
				if(e.getKey() == k)
					break;
				bytes -= (long)e.getValue().width * e.getValue().height * bytesPerPixel;
				it.remove();
			}
		}
	}

	/* Tiles that are put together from the strips of their band (see offer()) */
	private static final class Partial {

		final Object pixels;
		/* The rows copied (a strip may come twice: one at the border of two bands of a computed level) */
		final java.util.BitSet rows = new java.util.BitSet();

		Partial(Object pixels) {

			this.pixels = pixels;
		}
	}

	private static final int MAX_PARTIAL = 512;
	private final ConcurrentHashMap<Long, Partial> partial = new ConcurrentHashMap<>();

	/**
	 * A strip (the whole width of the image) that was decoded for a computed level: its tiles in the
	 * region (pixels of the image) are kept, so that zooming in does not decode it again.
	 */
	public void offer(Tile strip, java.awt.Rectangle region) {

		/* Tiles whose other strips were not decoded: forgotten now and then */
		if(partial.size() > MAX_PARTIAL)
			partial.clear();
		int tw = getTileWidth();
		int x0 = Math.max(0, region.x) / tw, x1 = (Math.min(width, region.x + region.width) - 1) / tw;
		int y1 = Math.min(height, strip.y + strip.height);
		for(int y = strip.y; y < y1;) {
			int r = y / bandHeight, top = r * bandHeight, bottom = Math.min(height, top + bandHeight), end = Math.min(y1, bottom);
			if(top < region.y + region.height && bottom > region.y)
				for(int c = x0; c <= x1; c++) {
					if(getCached(c, r) != null)
						continue;
					int x = c * tw, w = Math.min(tw, width - x);
					long k = key(c, r);
					Partial p = partial.computeIfAbsent(k,
							n -> new Partial(java.lang.reflect.Array.newInstance(strip.pixels.getClass().getComponentType(), w * (bottom - top))));
					for(int yy = y; yy < end; yy++)
						System.arraycopy(strip.pixels, (yy - strip.y) * strip.width + x, p.pixels, (yy - top) * w, w);
					boolean complete;
					synchronized(p) {
						p.rows.set(y - top, end - top);
						complete = p.rows.cardinality() == bottom - top;
					}
					if(complete) {
						partial.remove(k);
						put(c, r, new Tile(x, top, w, bottom - top, p.pixels), false);
					}
				}
			y = end;
		}
	}

	public void clear() {

		partial.clear();
		synchronized(cache) {
			cache.clear();
			bytes = 0;
		}
	}
}
