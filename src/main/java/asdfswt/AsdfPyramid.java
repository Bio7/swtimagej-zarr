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
package asdfswt;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.Locale;

import zarrswt.Tile;
import zarrswt.TiledPyramid;

/**
 * An array of an ASDF file as a pyramid without stored levels: level k takes every 2^k-th row and
 * column (nearest neighbour, as FitsPyramid). The last two axes are the rows and columns, those
 * before them the planes of a stack. The first row of the array is at the bottom, as for FITS and in
 * the other astronomical software.
 * <p>
 * Pixel types: uint8 and bool8 8-bit; int8, int16 (with ImageJ's signed 16-bit calibration) and
 * uint16 16-bit; float16, float32 and the 32 and 64-bit types 32-bit float (or 64-bit, see set64Bit()).
 */
public final class AsdfPyramid implements TiledPyramid {

	public static final int TILE = 512;
	private static final long CACHE_BYTES = 256L << 20;
	private final AsdfFile file;
	private final AsdfFile.Array array;
	private final AsdfData data;
	private final int width, height, planes, size, levels;
	private final LinkedHashMap<Long, Tile> cache = new LinkedHashMap<>(256, 0.75f, true);
	private long cachedBytes;
	private volatile boolean use64;

	public AsdfPyramid(AsdfFile file, AsdfFile.Array array) throws IOException {

		this.file = file;
		this.array = array;
		this.width = array.getWidth();
		this.height = array.getHeight();
		if(array.getPlanes() > 1 << 20)
			throw new IOException("Too many planes: " + array.getPlanes());
		this.planes = (int)array.getPlanes();
		this.size = AsdfFile.bytes(array.type);
		this.data = AsdfData.of(file.getSource(), array.block);
		if(data.length() < array.block.dataSize)
			throw new IOException("The data of the ASDF block are incomplete: " + data.length() + " of " + array.block.dataSize + " bytes");
		int l = 1;
		while(Math.max(ceilDiv(width, 1 << (l - 1)), ceilDiv(height, 1 << (l - 1))) > TILE && l < 20)
			l++;
		this.levels = l;
	}

	private static int ceilDiv(int a, int b) {

		return (int)(((long)a + b - 1) / b);
	}

	public AsdfFile getFile() {

		return file;
	}

	public AsdfFile.Array getArray() {

		return array;
	}

	/** True for data that ImageJ shows with its signed 16-bit calibration. */
	public boolean isSigned16() {

		return array.type.equals("int16") || array.type.equals("int8");
	}

	/** True if the data have values that 32-bit float can't hold exactly: the 32-bit integers and the 64-bit types. */
	public boolean has64BitData() {

		return size == 8 || size == 4 && !array.type.equals("float32");
	}

	/**
	 * Reads the pixels as 64-bit (double) instead of 32-bit float, for the data of has64BitData(); the
	 * default is 32-bit. Frees the cached tiles: set it before reading.
	 */
	public void set64Bit(boolean use64) {

		if(this.use64 != use64) {
			this.use64 = use64;
			clearTiles();
		}
	}

	@Override
	public int getBitDepth() {

		if(array.type.equals("uint8") || array.type.equals("bool8"))
			return 8;
		if(isSigned16() || array.type.equals("uint16"))
			return 16;
		return use64 && has64BitData() ? 64 : 32;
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

	@Override
	public int getDepth(int level) {

		return planes;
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

	private static long key(int level, int z, int tx, int ty) {

		return (long)level << 58 | (long)z << 38 | (long)tx << 19 | ty;
	}

	@Override
	public Tile getCachedTile(int level, int t, int c, int z, int tileX, int tileY) {

		synchronized(cache) {
			return cache.get(key(level, z, tileX, tileY));
		}
	}

	/* The position of the first element of a plane: the planes count through the axes before the last two (the last of them first) */
	private long planeOffset(int z) {

		long at = array.offset;
		for(int i = array.shape.length - 3; i >= 0; i--) {
			at += z % array.shape[i] * array.strides[i];
			z /= (int)array.shape[i];
		}
		return at;
	}

	@Override
	public Tile readTile(int level, int t, int c, int z, int tileX, int tileY) throws IOException {

		Tile tile = getCachedTile(level, t, c, z, tileX, tileY);
		if(tile != null)
			return tile;
		int f = 1 << level, lw = getWidth(level), lh = getHeight(level);
		int x0 = tileX * TILE, y0 = tileY * TILE;
		if(x0 >= lw || y0 >= lh || z < 0 || z >= planes)
			throw new IOException("No tile " + tileX + ", " + tileY + " in level " + level + ", plane " + z);
		int tw = Math.min(TILE, lw - x0), th = Math.min(TILE, lh - y0), n = array.shape.length;
		long xStride = array.strides[n - 1], yStride = array.strides[n - 2];
		/* The first pixel of the tile and the steps to the next column and row (the first row of the array at the bottom) */
		long origin = planeOffset(z) + (long)x0 * f * xStride + (height - 1 - (long)y0 * f) * yStride;
		long dx = xStride * f, dy = -yStride * f;
		/* One segment per row, or per column if the elements of a column are the neighbours (Fortran order) */
		boolean columns = Math.abs(xStride) > Math.abs(yStride);
		int segs = columns ? tw : th, count = columns ? th : tw;
		long step = columns ? dy : dx, next = columns ? dx : dy;
		long segBytes = (count - 1) * Math.abs(step) + size;
		Object pixels = empty(tw * th);
		/* Segments of a coarse level of a very wide image: in groups, so that the buffer stays small */
		int group = (int)Math.max(1, Math.min(segs, (64L << 20) / segBytes));
		if(segBytes > Integer.MAX_VALUE - 64)
			throw new IOException("The rows of the array are too long");
		for(int s = 0; s < segs; s += group) {
			int m = Math.min(group, segs - s);
			long[] pos = new long[m];
			for(int j = 0; j < m; j++)
				pos[j] = origin + (s + j) * next + (step < 0 ? (count - 1) * step : 0);
			byte[] raw = new byte[(int)(m * segBytes)];
			data.readSegments(pos, (int)segBytes, raw);
			ByteBuffer b = ByteBuffer.wrap(raw).order(array.littleEndian ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
			for(int j = 0; j < m; j++) {
				int first = (int)(j * segBytes + (step < 0 ? -(count - 1) * step : 0));
				int to = columns ? s + j : (s + j) * tw;
				convert(b, first, (int)step, count, pixels, to, columns ? tw : 1);
			}
		}
		tile = new Tile(x0, y0, tw, th, pixels);
		long bytes = (long)tw * th * (getBitDepth() / 8);
		synchronized(cache) {
			if(cache.put(key(level, z, tileX, tileY), tile) == null)
				cachedBytes += bytes;
			var it = cache.entrySet().iterator();
			while(cachedBytes > CACHE_BYTES && it.hasNext()) {
				Tile old = it.next().getValue();
				if(old == tile)
					break;
				cachedBytes -= (long)old.width * old.height * (getBitDepth() / 8);
				it.remove();
			}
		}
		return tile;
	}

	private Object empty(int n) {

		switch(getBitDepth()) {
			case 8:
				return new byte[n];
			case 16:
				return new short[n];
			case 64:
				return new double[n];
			default:
				return new float[n];
		}
	}

	/* n elements from position p (with a step in bytes) into out from index o (with a step) */
	private void convert(ByteBuffer b, int p, int step, int n, Object out, int o, int oStep) {

		String type = array.type;
		if(out instanceof byte[] px) {
			for(int i = 0; i < n; i++)
				px[o + i * oStep] = b.get(p + i * step);
		} else if(out instanceof short[] px) {
			for(int i = 0; i < n; i++) {
				int q = p + i * step;
				/* Signed: + 32768 (ImageJ's signed 16-bit calibration) */
				px[o + i * oStep] = type.equals("uint16") ? b.getShort(q) : (short)((size == 1 ? b.get(q) : b.getShort(q)) ^ 0x8000);
			}
		} else if(type.equals("float32")) {
			float[] px = (float[])out;
			for(int i = 0; i < n; i++)
				px[o + i * oStep] = b.getFloat(p + i * step);
		} else if(type.equals("float16")) {
			float[] px = (float[])out;
			for(int i = 0; i < n; i++)
				px[o + i * oStep] = Float.float16ToFloat(b.getShort(p + i * step));
		} else {
			for(int i = 0; i < n; i++) {
				int q = p + i * step;
				if(out instanceof double[] d)
					d[o + i * oStep] = switch(type) {
						case "int32" -> b.getInt(q);
						case "uint32" -> b.getInt(q) & 0xffffffffL;
						case "int64" -> b.getLong(q);
						case "uint64" -> unsigned(b.getLong(q));
						default -> b.getDouble(q);
					};
				else
					((float[])out)[o + i * oStep] = switch(type) {
						case "int32" -> b.getInt(q);
						case "uint32" -> b.getInt(q) & 0xffffffffL;
						case "int64" -> b.getLong(q);
						case "uint64" -> (float)unsigned(b.getLong(q));
						default -> (float)b.getDouble(q);
					};
			}
		}
	}

	/* The nearest double of an unsigned 64-bit integer (halved with its lowest bit kept for the rounding) */
	private static double unsigned(long v) {

		return v >= 0 ? v : ((v >>> 1) | (v & 1)) * 2.0;
	}

	/** The bytes of the file that are read for a level (all planes). */
	public long getReadBytes(int level) {

		if(!array.block.compression.isEmpty())
			return array.block.used;
		int n = array.shape.length;
		long xs = Math.abs(array.strides[n - 1]), ys = Math.abs(array.strides[n - 2]);
		long f = 1L << level;
		return planes * (xs > ys ? file.getSource().getReadBytes(getWidth(level), ys * height, xs * f) : file.getSource().getReadBytes(getHeight(level), xs * width, ys * f));
	}

	/** The levels for the dialog: "k: width x height (factor)". */
	public String describeLevel(int level) {

		return String.format(Locale.ROOT, "%d: %d x %d%s", level, getWidth(level), getHeight(level), level == 0 ? " (full resolution)" : " (1/" + (1 << level) + ")");
	}

	private void clearTiles() {

		synchronized(cache) {
			cache.clear();
			cachedBytes = 0;
		}
	}

	@Override
	public void clearCache() {

		clearTiles();
		data.clearCache();
	}

	@Override
	public void close() {

		clearCache();
		data.close();
		file.close();
	}
}
