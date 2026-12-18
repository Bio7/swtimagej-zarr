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
package fitsswt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import zarrswt.Tile;
import zarrswt.TiledPyramid;

/**
 * A FITS image (uncompressed, BITPIX 8, 16, 32, 64, -32, -64) as a pyramid without stored levels:
 * level k takes every 2^k-th row and column of the image (nearest neighbour), read directly from
 * the file or URL. A region of the full resolution reads only its rows; an overview reads every
 * n-th row. The first image HDU with data is used (the primary HDU or an IMAGE extension); of a
 * cube (NAXIS3 > 1) the first plane. The rows are in ImageJ order (top first: FITS stores the
 * bottom row first, as ImageJ's FITS reader flips the image).
 * <p>
 * Pixel types as ImageJ's FITS reader: 8-bit unsigned; 16-bit as 16-bit (BZERO 32768: unsigned,
 * otherwise signed with ImageJ's signed 16-bit calibration); 32-bit integers and floats as 32-bit
 * float (BSCALE and BZERO applied to integers).
 */
public final class FitsPyramid implements TiledPyramid {

	public static final int TILE = 512;
	private static final long CACHE_BYTES = 256L << 20;
	private final FitsSource source;
	private final String header;
	private final int width, height, bitpix, bytesPerPixel, levels;
	private final long dataStart;
	private final double bscale, bzero;
	private final boolean unsigned16;
	private final int planes;
	private final Map<String, String> keys;
	private final LinkedHashMap<Long, Tile> cache = new LinkedHashMap<>(256, 0.75f, true);
	private long cachedBytes;

	private FitsPyramid(FitsSource source, String header, Map<String, String> keys, long dataStart) throws IOException {

		this.source = source;
		this.header = header;
		this.keys = keys;
		this.dataStart = dataStart;
		this.bitpix = intKey("BITPIX", 0);
		if(bitpix != 8 && bitpix != 16 && bitpix != 32 && bitpix != 64 && bitpix != -32 && bitpix != -64)
			throw new IOException("BITPIX " + bitpix + " is not supported (8, 16, 32, 64, -32, -64)");
		this.bytesPerPixel = Math.abs(bitpix) / 8;
		this.width = intKey("NAXIS1", 0);
		this.height = intKey("NAXIS2", 1);
		this.planes = intKey("NAXIS", 0) >= 3 ? Math.max(1, intKey("NAXIS3", 1)) : 1;
		this.bscale = doubleKey("BSCALE", 1);
		this.bzero = doubleKey("BZERO", 0);
		this.unsigned16 = bitpix == 16 && bscale == 1 && bzero == 32768;
		if(width <= 0 || height <= 0)
			throw new IOException("No image (NAXIS1 " + width + ", NAXIS2 " + height + ")");
		long need = dataStart + (long)width * height * bytesPerPixel;
		if(source.length() > 0 && source.length() < need)
			throw new IOException("The file is incomplete: " + source.length() + " of " + need + " bytes");
		int l = 1;
		while(Math.max(ceilDiv(width, 1 << (l - 1)), ceilDiv(height, 1 << (l - 1))) > TILE && l < 20)
			l++;
		this.levels = l;
	}

	/** Opens a FITS file (path or http(s) URL) and reads its header. */
	public static FitsPyramid open(String location) throws IOException {

		FitsSource src = FitsSource.open(location);
		try {
			long at = 0;
			StringBuilder all = new StringBuilder();
			for(int hdu = 0; hdu < 1000; hdu++) {
				StringBuilder h = new StringBuilder();
				Map<String, String> keys = new LinkedHashMap<>();
				boolean end = false;
				while(!end) {
					if(src.length() > 0 && at + 2880 > src.length())
						throw new IOException(hdu == 0 ? "Not a FITS file (no END card)" : "No image in the FITS file");
					byte[] block = src.read(at, 2880);
					at += 2880;
					for(int c = 0; c < 36; c++) {
						String card = new String(block, c * 80, 80, StandardCharsets.US_ASCII);
						if(hdu == 0 && at == 2880 && c == 0 && !card.startsWith("SIMPLE"))
							throw new IOException("Not a FITS file (no SIMPLE card)");
						String key = card.substring(0, 8).trim();
						if(key.equals("END")) {
							end = true;
							break;
						}
						h.append(card.stripTrailing()).append('\n');
						if(card.length() > 9 && card.charAt(8) == '=' && !keys.containsKey(key))
							keys.put(key, value(card.substring(10)));
					}
				}
				all.append(h);
				int naxis = parseInt(keys.get("NAXIS"), 0);
				int bitpix = parseInt(keys.get("BITPIX"), 8);
				String xt = keys.getOrDefault("XTENSION", "");
				long n = naxis == 0 ? 0 : 1;
				for(int a = 1; a <= naxis; a++)
					n *= parseLong(keys.get("NAXIS" + a), 0);
				long dataBytes = Math.abs(bitpix) / 8 * parseLong(keys.get("GCOUNT"), 1) * (parseLong(keys.get("PCOUNT"), 0) + n);
				boolean image = (hdu == 0 || xt.equals("IMAGE")) && naxis >= 2 && n > 0;
				if(image)
					return new FitsPyramid(src, all.toString(), keys, at);
				if(xt.equals("BINTABLE") && "T".equals(keys.get("ZIMAGE")))
					throw new IOException("Tile-compressed FITS (fpack, .fz) is not supported yet: uncompress it with funpack");
				at += (dataBytes + 2879) / 2880 * 2880;
				if(src.length() > 0 && at >= src.length())
					break;
				all.append("\n");
			}
			throw new IOException("No image in the FITS file");
		} catch(IOException | RuntimeException e) {
			src.close();
			throw e;
		}
	}

	/* The value of a card: a string in quotes, or up to a comment '/' */
	private static String value(String v) {

		v = v.trim();
		if(v.startsWith("'")) {
			int e = v.indexOf('\'', 1);
			while(e > 0 && e + 1 < v.length() && v.charAt(e + 1) == '\'')
				e = v.indexOf('\'', e + 2);
			return (e > 0 ? v.substring(1, e) : v.substring(1)).replace("''", "'").trim();
		}
		int slash = v.indexOf('/');
		return (slash >= 0 ? v.substring(0, slash) : v).trim();
	}

	private static int ceilDiv(int a, int b) {

		return (a + b - 1) / b;
	}

	private static int parseInt(String s, int d) {

		return (int)parseLong(s, d);
	}

	private static long parseLong(String s, long d) {

		try {
			return s == null ? d : (long)Double.parseDouble(s.replace('D', 'E'));
		} catch(NumberFormatException e) {
			return d;
		}
	}

	private int intKey(String k, int d) {

		return parseInt(keys.get(k), d);
	}

	private double doubleKey(String k, double d) {

		try {
			String s = keys.get(k);
			return s == null ? d : Double.parseDouble(s.replace('D', 'E'));
		} catch(NumberFormatException e) {
			return d;
		}
	}

	/** A header value (null if missing). */
	public String getKey(String key) {

		return keys.get(key);
	}

	/** The header (all cards up to the image HDU). */
	public String getHeader() {

		return header;
	}

	public FitsSource getSource() {

		return source;
	}

	public int getBitpix() {

		return bitpix;
	}

	public int getPlaneCount() {

		return planes;
	}

	/** True for 16-bit data that ImageJ shows with its signed 16-bit calibration. */
	public boolean isSigned16() {

		return bitpix == 16 && !unsigned16;
	}

	/**
	 * The pixel size of level 0 in arcsec (from CD1_1/CD2_1 and CD1_2/CD2_2, or CDELT1/2), if the
	 * axes are celestial or the unit is degrees; otherwise null.
	 */
	public double[] getPixelSizeArcsec() {

		String c1 = keys.getOrDefault("CTYPE1", ""), u = keys.getOrDefault("CUNIT1", "deg");
		boolean sky = c1.startsWith("RA") || c1.startsWith("DEC") || c1.startsWith("GLON") || c1.startsWith("ELON");
		if(!sky && !u.startsWith("deg"))
			return null;
		double sx, sy;
		if(keys.containsKey("CD1_1") || keys.containsKey("CD2_2")) {
			sx = Math.hypot(doubleKey("CD1_1", 0), doubleKey("CD2_1", 0));
			sy = Math.hypot(doubleKey("CD1_2", 0), doubleKey("CD2_2", 0));
		} else if(keys.containsKey("CDELT1")) {
			sx = Math.abs(doubleKey("CDELT1", 0));
			sy = Math.abs(doubleKey("CDELT2", sx));
		} else
			return null;
		if(sx <= 0 || sy <= 0)
			return null;
		return new double[]{sx * 3600, sy * 3600};
	}

	@Override
	public int getLevelCount() {

		return levels;
	}

	@Override
	public int getWidth(int level) {

		return ceilDiv(width, 1 << level);
	}

	@Override
	public int getHeight(int level) {

		return ceilDiv(height, 1 << level);
	}

	/* Level k is every 2^k-th pixel: exactly 2^k level-0 pixels per pixel */
	@Override
	public double[] getDownsample(int level) {

		return new double[]{1 << level, 1 << level};
	}

	@Override
	public int getTileWidth(int level) {

		return TILE;
	}

	@Override
	public int getTileHeight(int level) {

		return TILE;
	}

	@Override
	public int getBitDepth() {

		return bitpix == 8 ? 8 : bitpix == 16 ? 16 : use64 && has64BitData() ? 64 : 32;
	}

	/** True if the data has values that 32-bit float can't hold exactly: BITPIX 32, 64 and -64. */
	public boolean has64BitData() {

		return bitpix == 32 || bitpix == 64 || bitpix == -64;
	}

	/**
	 * Reads the pixels as 64-bit (double) instead of 32-bit float, for the data of
	 * has64BitData(); the default is 32-bit. Frees the cached tiles: set it before reading.
	 */
	public void set64Bit(boolean use64) {

		if(this.use64 != use64) {
			this.use64 = use64;
			clearCache();
		}
	}

	private volatile boolean use64;

	private static long key(int level, int tx, int ty) {

		return (long)level << 56 | (long)tx << 28 | ty;
	}

	@Override
	public Tile getCachedTile(int level, int t, int c, int z, int tileX, int tileY) {

		synchronized(cache) {
			return cache.get(key(level, tileX, tileY));
		}
	}

	@Override
	public Tile readTile(int level, int t, int c, int z, int tileX, int tileY) throws IOException {

		Tile tile = getCachedTile(level, t, c, z, tileX, tileY);
		if(tile != null)
			return tile;
		int f = 1 << level;
		int lw = getWidth(level), lh = getHeight(level);
		int x0 = tileX * TILE, y0 = tileY * TILE;
		if(x0 >= lw || y0 >= lh)
			throw new IOException("No tile " + tileX + ", " + tileY + " in level " + level);
		int tw = Math.min(TILE, lw - x0), th = Math.min(TILE, lh - y0);
		/* One segment per row: from the first to the last sampled column of level 0 */
		int segPixels = (tw - 1) * f + 1;
		int segLen = segPixels * bytesPerPixel;
		long[] pos = new long[th];
		for(int j = 0; j < th; j++) {
			long fileRow = height - 1 - (long)(y0 + j) * f; // FITS: the bottom row first
			pos[j] = dataStart + (fileRow * width + (long)x0 * f) * bytesPerPixel;
		}
		byte[] raw = new byte[th * segLen];
		source.readSegments(pos, segLen, raw);
		Object pixels = convert(raw, segLen, tw, th, f);
		tile = new Tile(x0, y0, tw, th, pixels);
		long size = (long)tw * th * Math.max(1, getBitDepth() / 8);
		synchronized(cache) {
			cache.put(key(level, tileX, tileY), tile);
			cachedBytes += size;
			var it = cache.entrySet().iterator();
			while(cachedBytes > CACHE_BYTES && it.hasNext()) {
				Tile old = it.next().getValue();
				if(old == tile)
					break;
				cachedBytes -= (long)old.width * old.height * Math.max(1, getBitDepth() / 8);
				it.remove();
			}
		}
		return tile;
	}

	/* Big-endian samples (every f-th of each row segment) in ImageJ form */
	private Object convert(byte[] raw, int segLen, int tw, int th, int f) {

		int n = tw * th, step = f * bytesPerPixel;
		java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(raw); // big-endian
		switch(bitpix) {
			case 8: {
				byte[] px = new byte[n];
				for(int j = 0; j < th; j++)
					for(int i = 0; i < tw; i++)
						px[j * tw + i] = raw[j * segLen + i * step];
				return px;
			}
			case 16: {
				/* As ImageJ: the raw value + 32768 (unsigned with BZERO 32768, signed otherwise) */
				short[] px = new short[n];
				for(int j = 0; j < th; j++)
					for(int i = 0; i < tw; i++)
						px[j * tw + i] = (short)(b.getShort(j * segLen + i * step) ^ 0x8000);
				return px;
			}
			case 32:
			case 64:
			case -64: {
				/* With BSCALE and BZERO for the integers (as ImageJ); as double or float */
				double[] d = new double[n];
				for(int j = 0; j < th; j++)
					for(int i = 0; i < tw; i++) {
						int k = j * segLen + i * step;
						d[j * tw + i] = bitpix == 32 ? b.getInt(k) * bscale + bzero : bitpix == 64 ? b.getLong(k) * bscale + bzero : b.getDouble(k);
					}
				if(getBitDepth() == 64)
					return d;
				float[] px = new float[n];
				for(int i = 0; i < n; i++)
					px[i] = (float)d[i];
				return px;
			}
			case -32: {
				float[] px = new float[n];
				for(int j = 0; j < th; j++)
					for(int i = 0; i < tw; i++)
						px[j * tw + i] = b.getFloat(j * segLen + i * step);
				return px;
			}
			default:
				throw new IllegalStateException("BITPIX " + bitpix);
		}
	}

	/** The levels for the dialog: "k: width x height (factor)". */
	public String describeLevel(int level) {

		return String.format(Locale.ROOT, "%d: %d x %d%s", level, getWidth(level), getHeight(level), level == 0 ? " (full resolution)" : " (1/" + (1 << level) + ")");
	}

	@Override
	public void clearCache() {

		synchronized(cache) {
			cache.clear();
			cachedBytes = 0;
		}
	}

	@Override
	public void close() {

		clearCache();
		source.close();
	}
}
