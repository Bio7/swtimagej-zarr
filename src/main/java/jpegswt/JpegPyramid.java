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
package jpegswt;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import fitsswt.FitsSource;
import zarrswt.ComputedLevels;
import zarrswt.Tile;
import zarrswt.TiledPyramid;

/**
 * A large JPEG (local or an http(s) URL) as a pyramid: level 0 in strips of MCU rows, decoded
 * when needed (see {@link JpegDecoder}), the lower levels computed from it (see
 * {@link ComputedLevels}). Bit depth 8 (gray) or 24 (RGB).
 */
public final class JpegPyramid implements TiledPyramid {

	private static final long CACHE_BYTES = 256L << 20;
	private final FitsSource src;
	private final JpegDecoder jpeg;
	private final int width, height, rowsPerStrip, mcuRowsPerStrip;
	private final ComputedLevels computed;
	private final LinkedHashMap<Integer, Tile> cache = new LinkedHashMap<>(64, 0.75f, true);
	private long cachedBytes;

	private JpegPyramid(FitsSource src, JpegDecoder jpeg) {

		this.src = src;
		this.jpeg = jpeg;
		this.width = jpeg.getWidth();
		this.height = jpeg.getHeight();
		/* Strips of whole MCU rows, about 8 megapixels (at most 256 rows) */
		int mcuH = jpeg.getMcuHeight();
		int rows = (int)Math.max(mcuH, Math.min(256, (8L << 20) / Math.max(1, width)));
		this.mcuRowsPerStrip = Math.max(1, rows / mcuH);
		this.rowsPerStrip = mcuRowsPerStrip * mcuH;
		this.computed = new ComputedLevels(this, (tx, ty) -> decodeStrip(ty));
	}

	/**
	 * Opens a JPEG file or URL: reads the header and builds the index of the MCU rows (reads the
	 * whole file once). {@link JpegDecoder.Unsupported} for JPEGs this reader can't decode.
	 */
	public static JpegPyramid open(String location) throws IOException {

		FitsSource src = FitsSource.open(location);
		try {
			JpegDecoder jpeg = JpegDecoder.read(src);
			jpeg.index();
			return new JpegPyramid(src, jpeg);
		} catch(IOException | RuntimeException e) {
			src.close();
			throw e;
		}
	}

	public JpegDecoder getDecoder() {

		return jpeg;
	}

	public String getName() {

		return src.getName();
	}

	public String getLocation() {

		return src.getLocation();
	}

	public boolean isRemote() {

		return src.isRemote();
	}

	public long getFileLength() {

		return src.length();
	}

	public ComputedLevels getComputedLevels() {

		return computed;
	}

	/** The levels: "i: w x h (size)". */
	public Map<String, String> describeLevels() {

		Map<String, String> m = new LinkedHashMap<>();
		int bytes = jpeg.getComponents() == 1 ? 1 : 4;
		for(int i = 0; i < getLevelCount(); i++) {
			long b = (long)getWidth(i) * getHeight(i) * bytes;
			String size = b >= 1L << 30 ? String.format(Locale.ROOT, "%.1f GB", b / (double)(1L << 30))
					: b >= 1 << 20 ? String.format(Locale.ROOT, "%.1f MB", b / (double)(1 << 20)) : String.format(Locale.ROOT, "%.1f KB", b / 1024.0);
			m.put(String.valueOf(i), i + ": " + getWidth(i) + " x " + getHeight(i) + " (" + size + (i > 0 ? ", computed" : "") + ")");
		}
		return m;
	}

	@Override
	public int getLevelCount() {

		return computed.getLevelCount();
	}

	@Override
	public int getWidth(int level) {

		return level == 0 ? width : computed.getWidth(level);
	}

	@Override
	public int getHeight(int level) {

		return level == 0 ? height : computed.getHeight(level);
	}

	@Override
	public int getTileWidth(int level) {

		return level == 0 ? width : ComputedLevels.TILE;
	}

	@Override
	public int getTileHeight(int level) {

		return level == 0 ? rowsPerStrip : ComputedLevels.TILE;
	}

	@Override
	public int getBitDepth() {

		return jpeg.getComponents() == 1 ? 8 : 24;
	}

	@Override
	public double[] getDownsample(int level) {

		return new double[]{1 << level, 1 << level};
	}

	@Override
	public Tile getCachedTile(int level, int t, int c, int z, int tileX, int tileY) {

		if(level > 0)
			return computed.getCachedTile(level, tileX, tileY);
		synchronized(cache) {
			return cache.get(tileY);
		}
	}

	@Override
	public Tile readTile(int level, int t, int c, int z, int tileX, int tileY) throws Exception {

		if(level > 0)
			return computed.readTile(level, tileX, tileY);
		Tile tile = getCachedTile(0, t, c, z, tileX, tileY);
		if(tile != null)
			return tile;
		tile = decodeStrip(tileY);
		long size = (long)tile.width * tile.height * (jpeg.getComponents() == 1 ? 1 : 4);
		synchronized(cache) {
			if(cache.put(tileY, tile) == null)
				cachedBytes += size;
			var it = cache.entrySet().iterator();
			while(cachedBytes > CACHE_BYTES && it.hasNext()) {
				Tile old = it.next().getValue();
				if(old == tile)
					break;
				cachedBytes -= (long)old.width * old.height * (jpeg.getComponents() == 1 ? 1 : 4);
				it.remove();
			}
		}
		return tile;
	}

	/* Strip s of level 0 (not cached) */
	private Tile decodeStrip(int s) throws IOException {

		int r0 = s * mcuRowsPerStrip;
		if(r0 >= jpeg.getMcuRows())
			throw new IOException("No strip " + s);
		int r1 = Math.min(jpeg.getMcuRows(), r0 + mcuRowsPerStrip);
		int y = s * rowsPerStrip;
		return new Tile(0, y, width, Math.min(rowsPerStrip, height - y), jpeg.decode(r0, r1));
	}

	@Override
	public void clearCache() {

		synchronized(cache) {
			cache.clear();
			cachedBytes = 0;
		}
		computed.clearCache();
	}

	@Override
	public void close() {

		clearCache();
		computed.reset();
		src.close();
	}
}
