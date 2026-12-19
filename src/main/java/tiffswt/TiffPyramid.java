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
package tiffswt;

import java.awt.image.Raster;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fitsswt.FitsSource;
import zarrswt.ComputedLevels;
import zarrswt.Parallel;
import zarrswt.StripTiles;
import zarrswt.Tile;
import zarrswt.TiledPyramid;

/**
 * A tiled (or striped) TIFF as a pyramid: classic TIFF and BigTIFF, both byte orders.
 * The levels are the SubIFDs of the first image (OME-TIFF) or the following images of
 * the same aspect ratio in the file (e.g. Aperio SVS, other slide scanners), sorted by
 * size. Hamamatsu NDPI (a level as one JPEG with restart markers) is read in virtual tiles (see Ndpi).
 * size. Compression: none, LZW, Deflate, PackBits, JPEG (with JPEGTables, YCbCr or RGB);
 * predictors: horizontal and floating point. Pixels: 8 and 16-bit (signed with an offset
 * of 32768), 32-bit integer and float (as float), RGB (8 or 16-bit samples, as RGB).
 * The first image of the file is read (one plane: other pages, e.g. channels of an
 * OME-TIFF, are not read).
 */
public final class TiffPyramid implements TiledPyramid {

	/** One image file directory: an image or a level. */
	public static final class Ifd {

		public long offset;
		public int width, height;
		public int tileWidth, tileHeight;
		public boolean tiled;
		public long[] offsets, counts;
		public int compression = 1, predictor = 1, photometric = 1, spp = 1, bps = 1, sampleFormat = 1, planar = 1, subfileType;
		public byte[] jpegTables;
		public String description;
		public double xResolution, yResolution;
		public int resolutionUnit = 2;
		public long[] subIfds;
		int[] ycbcrSubsampling;
		/* Hamamatsu NDPI: the offsets of the restart intervals in the JPEG strip, and the virtual tiles */
		long[] mcuStarts, mcuStartsHigh;
		Ndpi ndpi;

		/* The width of the tile grid: the stored width (Philips: the image is smaller, see philipsSizes()) */
		int storedWidth;

		/* The rows of a strip in the file, if its strips are divided (see divideStrips()), else 0 */
		int storedRows;

		int tilesAcross() {

			return ((storedWidth > 0 ? storedWidth : width) + tileWidth - 1) / tileWidth;
		}

		@Override
		public String toString() {

			return width + " x " + height + (tiled ? ", tiles " + tileWidth + " x " + tileHeight : ", strips of " + (storedRows > 0 ? storedRows : tileHeight) + " rows") + ", "
					+ TiffCodecs.name(compression) + ", " + spp + " x " + bps + " bit";
		}
	}

	/* The local file (null for a URL) */
	private final Path path;
	/* The bytes: a local file or an http(s) URL (range requests) */
	private final FitsSource channel;
	private final boolean bigTiff;
	private final ByteOrder order;
	private final List<Ifd> levels;
	private final Ifd base;
	private volatile int bitDepth;
	private final TileCacheAccess cache = new TileCacheAccess(256L << 20);
	/* A large image without stored levels: its lower levels computed from level 0 (see ComputedLevels) */
	private final ComputedLevels computed;
	/** Images with only level 0 and more pixels than this get computed levels (64 megapixels; settable for tests). */
	public static volatile long computedLevelsPixels = 64L << 20;

	private TiffPyramid(Path path, FitsSource channel, boolean bigTiff, ByteOrder order, List<Ifd> levels) {

		this.path = path;
		this.channel = channel;
		this.bigTiff = bigTiff;
		this.order = order;
		this.levels = levels;
		this.base = levels.get(0);
		this.bitDepth = bitDepth(base);
		this.computed = levels.size() == 1 && base.ndpi == null && (long)base.width * base.height > computedLevelsPixels
				? new ComputedLevels(this, base.tileWidth, base.tileHeight, this::readLevel0Uncached)
				: null;
		if(computed != null)
			computed.setLevel0(() -> stripTiles(0));
	}

	@Override
	public boolean isReadInRows(int level) {

		return isComputed(level) ? computed.isReadInRows(level) : stripTiles(level) != null;
	}

	@Override
	public void setView(int x, int y, int w, int h) {

		if(computed != null)
			computed.setView(x, y, w, h);
	}

	/* Wide levels in strips: virtual tiles (see StripTiles), per level */
	private final Map<Integer, StripTiles> stripTiles = new java.util.concurrent.ConcurrentHashMap<>();

	/* The virtual tiles of a stored level in strips that is wide, else null */
	private StripTiles stripTiles(int level) {

		if(isComputed(level))
			return null;
		Ifd f = levels.get(level);
		if(f.tiled || f.ndpi != null || f.width <= 2 * StripTiles.TILE)
			return null;
		return stripTiles.computeIfAbsent(level, l -> {
			int k = Math.max(1, 256 / Math.max(1, f.tileHeight)); // strips per band
			return new StripTiles(f.width, f.height, k * f.tileHeight, bitDepth == 24 ? 4 : Math.max(1, bitDepth / 8), 256L << 20, band -> {
				int s0 = band * k, s1 = Math.min(f.offsets.length, s0 + k);
				if(s1 - s0 == 1)
					return readUncached(f, l, 0, s0).pixels;
				/* The strips of the band in parallel */
				Object px = PyramidPixels.empty(bitDepth, f.width * Math.min(k * f.tileHeight, f.height - s0 * f.tileHeight));
				Parallel.run(s1 - s0, i -> {
					Tile t = readUncached(f, l, 0, s0 + i);
					System.arraycopy(t.pixels, 0, px, i * f.tileHeight * f.width, t.width * t.height);
				});
				return px;
			});
		});
	}

	/** True if the level is computed from level 0 (the image has no stored levels, see ComputedLevels). */
	public boolean isComputed(int level) {

		return computed != null && level > 0;
	}

	/** The computed levels of a large image without stored levels, or null. */
	public ComputedLevels getComputedLevels() {

		return computed;
	}

	/** Opens a TIFF file and finds its levels. */
	public static TiffPyramid open(Path path) throws IOException {

		return open(path, FitsSource.open(path.toString()));
	}

	/** Opens a local TIFF file or an http(s) URL (the server must support range requests). */
	public static TiffPyramid open(String location) throws IOException {

		FitsSource src = FitsSource.open(location);
		return open(src.isRemote() ? null : Path.of(location.trim()), src);
	}

	private static TiffPyramid open(Path path, FitsSource ch) throws IOException {

		String fileName = ch.getName();
		try {
			ByteBuffer head = read(ch, 0, 16, ByteOrder.BIG_ENDIAN);
			int bo = head.getShort(0) & 0xffff;
			ByteOrder order;
			if(bo == 0x4949)
				order = ByteOrder.LITTLE_ENDIAN;
			else if(bo == 0x4d4d)
				order = ByteOrder.BIG_ENDIAN;
			else
				throw new IOException("Not a TIFF file: " + fileName);
			head.order(order);
			int magic = head.getShort(2) & 0xffff;
			boolean big;
			long first;
			if(magic == 42) {
				big = false;
				first = head.getInt(4) & 0xffffffffL;
			} else if(magic == 43) {
				big = true;
				first = head.getLong(8);
			} else
				throw new IOException("Not a TIFF file (magic " + magic + "): " + fileName);
			/*
			 * Hamamatsu NDPI: a classic TIFF with 64-bit offsets (files larger than 4 GB): the
			 * first IFD offset and the next IFD offsets have 8 bytes, the high 32 bits of the tag
			 * values follow each IFD (as tifffile reads it)
			 */
			boolean ndpi = !big && order == ByteOrder.LITTLE_ENDIAN && fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".ndpi");
			if(ndpi)
				first = head.getLong(4);
			Parser parser = new Parser(ch, big, order, ndpi);
			/* The main chain */
			List<Ifd> chain = new ArrayList<>();
			Set<Long> seen = new HashSet<>();
			long next = first;
			while(next != 0 && seen.add(next) && chain.size() < 100000) {
				Ifd ifd = parser.parse(next);
				chain.add(ifd);
				next = parser.nextOffset;
			}
			if(chain.isEmpty())
				throw new IOException("No image in " + fileName);
			Ifd b = chain.get(0);
			List<Ifd> levels = new ArrayList<>();
			levels.add(b);
			if(b.subIfds != null && b.subIfds.length > 0) {
				/* OME-TIFF and others: the levels are the SubIFDs of the first image */
				for(long o : b.subIfds)
					levels.add(parser.parse(o));
			} else {
				/* Slide scanners (e.g. SVS): smaller images of the same aspect ratio and type */
				double aspect = (double)b.width / b.height;
				for(int i = 1; i < chain.size(); i++) {
					Ifd f = chain.get(i);
					double a = (double)f.width / f.height;
					/*
					 * A tiled slide: images in strips that are no exact reduction are no levels (e.g. the
					 * thumbnail of an SVS file; as in OpenSlide)
					 */
					double fx = (double)b.width / f.width, fy = (double)b.height / f.height;
					boolean exact = Math.abs(fx - Math.round(fx)) < 0.02 && Math.abs(fy - fx) / fx < 0.01;
					if(b.tiled && !f.tiled && !exact)
						continue;
					if(f.width < b.width && Math.abs(a - aspect) / aspect < 0.02 && f.spp == b.spp && f.bps == b.bps && f.sampleFormat == b.sampleFormat)
						levels.add(f);
				}
			}
			levels.sort(Comparator.comparingInt((Ifd f) -> -f.width));
			/* Without equal sizes (e.g. a thumbnail of the size of a level) */
			List<Ifd> unique = new ArrayList<>();
			for(Ifd f : levels)
				if(unique.isEmpty() || unique.get(unique.size() - 1).width > f.width)
					unique.add(f);
			check(unique.get(0));
			checkLargeStrip(unique.get(0), fileName);
			philipsSizes(unique);
			return new TiffPyramid(path, ch, big, order, unique);
		} catch(IOException | RuntimeException e) {
			ch.close();
			throw e;
		}
	}

	/*
	 * Philips TIFF (and slides converted to it, e.g. CAMELYON16): the levels are stored with whole
	 * tiles, larger than the image. The XML description has the pixel spacing of the whole image
	 * extent and of each level; the image sizes follow from them (as in tifffile and OpenSlide).
	 */
	private static final Pattern PHILIPS_SPACING = Pattern
			.compile("Name=\"DICOM_PIXEL_SPACING\"[^>]*>\\s*(?:&quot;|\")?([0-9.eE+-]+)(?:&quot;|\")?\\s+(?:&quot;|\")?([0-9.eE+-]+)");

	private static void philipsSizes(List<Ifd> levels) {

		String d = levels.get(0).description;
		if(d == null || !d.contains("DPUfsImport"))
			return;
		Matcher m = PHILIPS_SPACING.matcher(d);
		List<double[]> spacing = new ArrayList<>();
		while(m.find())
			spacing.add(new double[]{Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2))});
		if(spacing.size() < 2)
			return;
		/* x, y spacing (as tifffile); the first is the whole extent */
		Ifd b = levels.get(0);
		double extentX = b.width * spacing.get(0)[0], extentY = b.height * spacing.get(0)[1];
		int s = 1;
		for(Ifd f : levels) {
			if(!f.tiled || s >= spacing.size())
				break;
			int w = (int)Math.ceil(extentX / spacing.get(s)[0] - 1e-6), h = (int)Math.ceil(extentY / spacing.get(s)[1] - 1e-6);
			s++;
			if(w <= 0 || h <= 0 || w > f.width || h > f.height)
				continue;
			f.storedWidth = f.width;
			f.width = w;
			f.height = h;
		}
	}

	/** Philips TIFF: the pixel size of level 0 in µm (DICOM_PIXEL_SPACING in mm), or null. */
	private double[] philipsPixelSize() {

		String d = base.description;
		if(d == null || !d.contains("DPUfsImport"))
			return null;
		Matcher m = PHILIPS_SPACING.matcher(d);
		if(!(m.find() && m.find()))
			return null;
		return new double[]{Double.parseDouble(m.group(1)) * 1000, Double.parseDouble(m.group(2)) * 1000};
	}

	private static void check(Ifd f) throws IOException {

		if(!TiffCodecs.isSupported(f.compression))
			throw new IOException("Unsupported compression: " + TiffCodecs.name(f.compression));
		if(f.planar == 2 && f.spp > 1)
			throw new IOException("Separate color planes (PlanarConfiguration 2) are not supported");
		if(f.bps != 8 && f.bps != 16 && f.bps != 32 && f.bps != 64)
			throw new IOException("Unsupported bits per sample: " + f.bps);
		if(f.bps == 64 && f.compression == TiffCodecs.JPEG)
			throw new IOException("JPEG with 64 bits per sample is not supported");
		if(f.offsets == null || f.counts == null)
			throw new IOException("No tile or strip offsets");
	}

	/* Decoded strips with more bytes are decoded one at a time, and the last one is kept while there is memory */
	private static final long LARGE_DECODED = 256L << 20;

	/* The bytes of the pixels of a tile or strip in ImageJ form */
	private static long pixelBytes(Ifd f) {

		int bits = bitDepth(f);
		return (long)f.tileWidth * f.tileHeight * (bits == 24 ? 4 : bits / 8);
	}

	/*
	 * A large compressed strip (e.g. the whole image as one strip) can only be decoded as a whole: a clear
	 * message if it is too large for an array or for the memory, instead of an error when zooming in
	 */
	private static void checkLargeStrip(Ifd f, String fileName) throws IOException {

		if(f.tiled || f.ndpi != null || f.compression == 1 || pixelBytes(f) <= LARGE_DECODED)
			return;
		long raw = (long)f.tileWidth * f.tileHeight * f.spp * (f.bps / 8), pixels = pixelBytes(f), stored = 0;
		for(long c : f.counts)
			stored = Math.max(stored, c);
		/* The compressed and the decoded bytes, the pixels, the tiles cut from them, the computed levels, the tile cache; 15 % reserve (the heap is fragmented by such arrays) */
		long need = stored + raw + pixels + Math.min(pixels, 13L * StripTiles.TILE * pixels / f.tileWidth) + Math.min(pixels / 3, 700L << 20) + (256L << 20);
		need += need * 15 / 100;
		boolean tooLarge = raw > Integer.MAX_VALUE - 64 || stored > Integer.MAX_VALUE - 64;
		if(!tooLarge) {
			if(need <= freeMemory())
				return;
			System.gc(); // the memory used may be garbage
			if(need <= freeMemory())
				return;
		}
		String gb = "%.1f GB";
		throw new IOException("The image (" + f.width + " x " + f.height + ") is stored in " + (f.offsets.length == 1 ? "one large compressed strip" : "large compressed strips of " + f.tileHeight + " rows")
				+ " (" + TiffCodecs.name(f.compression) + "),\nwhich can only be decoded as a whole. "
				+ (tooLarge ? "It is too large for this (" + String.format(java.util.Locale.ROOT, gb, Math.max(raw, stored) / 1e9) + ", at most 2.1 GB)."
						: "This needs about " + String.format(java.util.Locale.ROOT, gb, need / 1e9) + " of memory, " + String.format(java.util.Locale.ROOT, gb, Math.max(0, freeMemory()) / 1e9)
								+ " are free.")
				+ "\n \nSave the image with tiles instead, e.g. with tiffcp (libtiff):\ntiffcp -m 0 -t -w 512 -l 512 -c lzw \"" + fileName + "\" tiled.tif"
				+ (tooLarge ? "" : "\nor give ImageJ more memory."));
	}

	private static long freeMemory() {

		Runtime rt = Runtime.getRuntime();
		return rt.maxMemory() - rt.totalMemory() + rt.freeMemory();
	}

	private static int bitDepth(Ifd f) {

		if(f.spp >= 3 && f.bps <= 16 && (f.photometric == 2 || f.photometric == 6 || f.compression == TiffCodecs.JPEG))
			return 24;
		if(f.bps == 8)
			return 8;
		if(f.bps == 16)
			return 16;
		return 32;
	}

	/* n bytes at pos (beyond the end of the file: zeros) */
	static ByteBuffer read(FitsSource ch, long pos, int n, ByteOrder order) throws IOException {

		byte[] b = new byte[n];
		int available = (int)Math.max(0, Math.min(n, ch.length() - pos));
		if(available > 0)
			ch.readSegments(new long[]{pos}, available, b);
		return ByteBuffer.wrap(b).order(order);
	}

	/* Reads the IFDs */
	private static final class Parser {

		final FitsSource ch;
		final boolean big;
		final ByteOrder order;
		final boolean ndpi;
		long nextOffset;

		Parser(FitsSource ch, boolean big, ByteOrder order, boolean ndpi) {

			this.ch = ch;
			this.big = big;
			this.order = order;
			this.ndpi = ndpi;
		}

		Ifd parse(long offset) throws IOException {

			Ifd f = new Ifd();
			f.offset = offset;
			int countSize = big ? 8 : 2, entrySize = big ? 20 : 12;
			ByteBuffer cb = read(ch, offset, countSize, order);
			long n = big ? cb.getLong() : cb.getShort() & 0xffff;
			if(n <= 0 || n > 100000)
				throw new IOException("Invalid IFD at " + offset);
			int nextSize = big || ndpi ? 8 : 4;
			ByteBuffer b = read(ch, offset + countSize, (int)(n * entrySize + nextSize + (ndpi ? 4 * n : 0)), order);
			int highAt = (int)(n * entrySize) + nextSize; // NDPI: the high 32 bits of the values
			for(int i = 0; i < n; i++) {
				int p = i * entrySize;
				int tag = b.getShort(p) & 0xffff;
				int type = b.getShort(p + 2) & 0xffff;
				long count = big ? b.getLong(p + 4) : b.getInt(p + 4) & 0xffffffffL;
				int valueSize = typeSize(type);
				long total = count * valueSize;
				int inline = big ? 8 : 4;
				long high = ndpi ? b.getInt(highAt + 4 * i) & 0xffffffffL : 0;
				ByteBuffer v;
				if(total <= inline && high != 0 && count == 1 && (type == 4 || type == 13)) {
					/* NDPI: a LONG beyond 4 GB (e.g. the offset of a strip) */
					v = ByteBuffer.allocate(8).order(order);
					v.putLong(0, (b.getInt(p + 8) & 0xffffffffL) | high << 32);
					type = 16;
				} else if(total <= inline) {
					v = b.duplicate().order(order);
					v.position(p + (big ? 12 : 8));
					v = v.slice().order(order);
				} else {
					long at = big ? b.getLong(p + 12) : (b.getInt(p + 8) & 0xffffffffL) | high << 32;
					if(total > Integer.MAX_VALUE)
						throw new IOException("TIFF tag too large: " + tag);
					v = read(ch, at, (int)total, order);
				}
				apply(f, tag, type, (int)count, v);
			}
			int end = (int)(n * entrySize);
			nextOffset = big || ndpi ? b.getLong(end) : b.getInt(end) & 0xffffffffL;
			if(f.tileWidth == 0 || f.tileHeight == 0) {
				/* Strips: tiles of the image width and RowsPerStrip rows */
				f.tiled = false;
				f.tileWidth = f.width;
				if(f.tileHeight == 0 || f.tileHeight > f.height)
					f.tileHeight = f.height;
			} else
				f.tiled = true;
			if(f.compression == TiffCodecs.JPEG && f.mcuStarts != null && f.offsets != null && f.offsets.length == 1)
				Ndpi.setup(ch, order, f);
			divideStrips(f);
			return f;
		}

		/* Strips with more bytes are divided, into strips of at most so many rows */
		private static final long LARGE_STRIP = 8L << 20;
		private static final int DIVIDED_ROWS = 64;

		/*
		 * Large uncompressed strips (often the whole image is one strip): the rows can be read directly, thus
		 * they are divided into small strips. Otherwise each tile would read and convert a whole strip.
		 */
		private static void divideStrips(Ifd f) {

			if(f.tiled || f.ndpi != null || f.compression != 1 || f.offsets == null || f.counts == null || f.width <= 0 || f.height <= 0)
				return;
			if(f.planar == 2 && f.spp > 1 || f.photometric == 6 || f.bps < 8 || f.bps % 8 != 0)
				return;
			long rowBytes = (long)f.width * f.spp * (f.bps / 8);
			int strips = (int)(((long)f.height + f.tileHeight - 1) / f.tileHeight);
			if(rowBytes * f.tileHeight <= LARGE_STRIP || f.offsets.length < strips || f.counts.length < strips)
				return;
			/* A divisor of the rows of a strip, so that no new strip is in two strips of the file */
			int rows = Math.min(DIVIDED_ROWS, f.tileHeight);
			while(strips > 1 && f.tileHeight % rows != 0)
				rows--;
			if(rows == f.tileHeight)
				return;
			int n = (int)(((long)f.height + rows - 1) / rows);
			long[] offsets = new long[n], counts = new long[n];
			for(int i = 0; i < n; i++) {
				int y = i * rows, strip = y / f.tileHeight;
				long in = (long)(y - strip * f.tileHeight) * rowBytes, size = Math.min(rows, f.height - y) * rowBytes;
				if(f.offsets[strip] == 0 || f.counts[strip] == 0)
					continue; // not stored: empty
				offsets[i] = f.offsets[strip] + in;
				/* One strip: the size follows from the image (the count may be wrong for more than 4 GB) */
				counts[i] = strips == 1 ? size : Math.max(0, Math.min(size, f.counts[strip] - in));
			}
			f.storedRows = f.tileHeight;
			f.tileHeight = rows;
			f.offsets = offsets;
			f.counts = counts;
		}

		static int typeSize(int type) {

			switch(type) {
				case 1: // BYTE
				case 2: // ASCII
				case 6: // SBYTE
				case 7: // UNDEFINED
					return 1;
				case 3: // SHORT
				case 8: // SSHORT
					return 2;
				case 4: // LONG
				case 9: // SLONG
				case 11: // FLOAT
				case 13: // IFD
					return 4;
				case 5: // RATIONAL
				case 10: // SRATIONAL
				case 12: // DOUBLE
				case 16: // LONG8
				case 17: // SLONG8
				case 18: // IFD8
					return 8;
				default:
					return 1;
			}
		}

		static long[] longs(int type, int count, ByteBuffer v) {

			long[] a = new long[count];
			for(int i = 0; i < count; i++) {
				switch(type) {
					case 1:
					case 7:
						a[i] = v.get(i) & 255;
						break;
					case 3:
						a[i] = v.getShort(i * 2) & 0xffff;
						break;
					case 4:
					case 13:
						a[i] = v.getInt(i * 4) & 0xffffffffL;
						break;
					case 16:
					case 18:
						a[i] = v.getLong(i * 8);
						break;
					default:
						a[i] = v.getInt(i * 4);
				}
			}
			return a;
		}

		static double rational(int type, ByteBuffer v) {

			if(type == 5) {
				long num = v.getInt(0) & 0xffffffffL, den = v.getInt(4) & 0xffffffffL;
				return den == 0 ? 0 : (double)num / den;
			}
			if(type == 12)
				return v.getDouble(0);
			return longs(type, 1, v)[0];
		}

		static void apply(Ifd f, int tag, int type, int count, ByteBuffer v) {

			switch(tag) {
				case 254:
					f.subfileType = (int)longs(type, 1, v)[0];
					break;
				case 256:
					f.width = (int)longs(type, 1, v)[0];
					break;
				case 257:
					f.height = (int)longs(type, 1, v)[0];
					break;
				case 258:
					f.bps = (int)longs(type, 1, v)[0];
					break;
				case 259:
					f.compression = (int)longs(type, 1, v)[0];
					break;
				case 262:
					f.photometric = (int)longs(type, 1, v)[0];
					break;
				case 270: {
					byte[] s = new byte[count];
					v.get(0, s);
					String d = new String(s, java.nio.charset.StandardCharsets.UTF_8).replace("\0", "");
					/* Some writers add a second description: both are kept */
					f.description = f.description == null ? d : f.description + "\n" + d;
					break;
				}
				case 273:
				case 324:
					f.offsets = longs(type, count, v);
					break;
				case 277:
					f.spp = (int)longs(type, 1, v)[0];
					break;
				case 278:
					f.tileHeight = f.tiled ? f.tileHeight : (int)Math.min(Integer.MAX_VALUE, longs(type, 1, v)[0]);
					break;
				case 279:
				case 325:
					f.counts = longs(type, count, v);
					break;
				case 282:
					f.xResolution = rational(type, v);
					break;
				case 283:
					f.yResolution = rational(type, v);
					break;
				case 284:
					f.planar = (int)longs(type, 1, v)[0];
					break;
				case 296:
					f.resolutionUnit = (int)longs(type, 1, v)[0];
					break;
				case 317:
					f.predictor = (int)longs(type, 1, v)[0];
					break;
				case 322:
					f.tileWidth = (int)longs(type, 1, v)[0];
					f.tiled = true;
					break;
				case 323:
					f.tileHeight = (int)longs(type, 1, v)[0];
					f.tiled = true;
					break;
				case 330:
					f.subIfds = longs(type, count, v);
					break;
				case 339:
					f.sampleFormat = (int)longs(type, 1, v)[0];
					break;
				case 347: {
					byte[] s = new byte[count];
					v.get(0, s);
					f.jpegTables = s;
					break;
				}
				case 65426: // NDPI McuStarts
					f.mcuStarts = longs(type, count, v);
					break;
				case 65432: // NDPI McuStartsHighBytes (files larger than 4 GB)
					f.mcuStartsHigh = longs(type, count, v);
					break;
				case 530: {
					long[] s = longs(type, Math.min(count, 2), v);
					f.ycbcrSubsampling = new int[]{(int)s[0], s.length > 1 ? (int)s[1] : 1};
					break;
				}
				default:
			}
		}
	}

	/** The local file, or null for a URL (see getLocation()). */
	public Path getPath() {

		return path;
	}

	/** The file name (of a file or URL). */
	public String getName() {

		return channel.getName();
	}

	/** The path or URL. */
	public String getLocation() {

		return channel.getLocation();
	}

	/** The length of the file in bytes. */
	public long getFileLength() {

		return channel.length();
	}

	/** True if the TIFF is read from an http(s) URL. */
	public boolean isRemote() {

		return channel.isRemote();
	}

	public boolean isBigTiff() {

		return bigTiff;
	}

	/** The image file directory of a stored level (a computed level: the one of level 0). */
	public Ifd getIfd(int level) {

		return levels.get(isComputed(level) ? 0 : level);
	}

	@Override
	public int getLevelCount() {

		return computed != null ? computed.getLevelCount() : levels.size();
	}

	@Override
	public int getWidth(int level) {

		return isComputed(level) ? computed.getWidth(level) : levels.get(level).width;
	}

	@Override
	public int getHeight(int level) {

		return isComputed(level) ? computed.getHeight(level) : levels.get(level).height;
	}

	@Override
	public int getTileWidth(int level) {

		StripTiles st = stripTiles(level);
		return isComputed(level) ? ComputedLevels.TILE : st != null ? st.getTileWidth() : levels.get(level).tileWidth;
	}

	@Override
	public int getTileHeight(int level) {

		StripTiles st = stripTiles(level);
		return isComputed(level) ? ComputedLevels.TILE : st != null ? st.getTileHeight() : levels.get(level).tileHeight;
	}

	/* Computed levels: exactly 2^k level-0 pixels per pixel */
	@Override
	public double[] getDownsample(int level) {

		return isComputed(level) ? new double[]{1 << level, 1 << level} : null;
	}

	@Override
	public int getBitDepth() {

		return bitDepth;
	}

	/**
	 * True if the samples have values that 32-bit float can't hold exactly: 64-bit float and
	 * 32 or 64-bit integers.
	 */
	public boolean has64BitData() {

		return base.bps == 64 || base.bps == 32 && base.sampleFormat != 3;
	}

	/**
	 * Reads the pixels as 64-bit (double) instead of 32-bit float, for the samples of
	 * has64BitData(); the default is 32-bit. Frees the cached tiles: set it before reading.
	 */
	public void set64Bit(boolean use64) {

		int bits = use64 && has64BitData() ? 64 : bitDepth(base);
		if(bits != bitDepth) {
			bitDepth = bits;
			cache.clear();
			stripTiles.clear();
			if(computed != null)
				computed.reset();
		}
	}

	/** True for 16-bit signed data (shifted by 32768, see ImageJ's signed 16-bit calibration). */
	public boolean isSigned16() {

		return bitDepth == 16 && base.sampleFormat == 2;
	}

	@Override
	public Tile getCachedTile(int level, int t, int c, int z, int tileX, int tileY) {

		if(isComputed(level))
			return computed.getCachedTile(level, tileX, tileY);
		StripTiles st = stripTiles(level);
		if(st != null)
			return st.getCached(tileX, tileY);
		return cache.get(level, tileX, tileY);
	}

	@Override
	public Tile readTile(int level, int t, int c, int z, int tileX, int tileY) throws IOException {

		if(isComputed(level)) {
			try {
				return computed.readTile(level, tileX, tileY);
			} catch(IOException | RuntimeException e) {
				throw e;
			} catch(Exception e) {
				throw new IOException(e);
			}
		}
		StripTiles st = stripTiles(level);
		if(st != null) {
			try {
				return st.read(tileX, tileY);
			} catch(IOException | RuntimeException e) {
				throw e;
			} catch(Exception e) {
				throw new IOException(e);
			}
		}
		Tile tile = cache.get(level, tileX, tileY);
		if(tile != null)
			return tile;
		Ifd f = levels.get(level);
		if(f.ndpi != null) {
			Object px = f.ndpi.readTile(this, f, tileX, tileY);
			tile = new Tile(tileX * f.tileWidth, tileY * f.tileHeight, f.tileWidth, f.tileHeight, px);
			cache.put(level, tileX, tileY, tile, (long)f.tileWidth * f.tileHeight * Math.max(1, bitDepth / 8));
			return tile;
		}
		tile = readUncached(f, level, tileX, tileY);
		cache.put(level, tileX, tileY, tile, (long)tile.width * tile.height * Math.max(1, bitDepth / 8));
		return tile;
	}

	/* A tile of level 0 for the computed levels: read without the cache (each tile is read once by a pass) */
	private Tile readLevel0Uncached(int tileX, int tileY) throws IOException {

		Tile tile = cache.get(0, tileX, tileY);
		return tile != null ? tile : readUncached(base, 0, tileX, tileY);
	}

	/* The last large strip decoded (freed if the memory is needed) */
	private java.lang.ref.SoftReference<Tile> lastLarge;
	private String lastLargeKey;
	private final Object largeLock = new Object();

	/* Reads and decodes a stored tile or strip; a large compressed strip is decoded once for all that need it */
	private Tile readUncached(Ifd f, int level, int tileX, int tileY) throws IOException {

		if(f.tiled || f.compression == 1 || pixelBytes(f) <= LARGE_DECODED)
			return readStored(f, level, tileX, tileY);
		synchronized(largeLock) {
			String key = level + "/" + tileY + "/" + bitDepth;
			Tile t = key.equals(lastLargeKey) && lastLarge != null ? lastLarge.get() : null;
			if(t == null) {
				lastLarge = null;
				t = readStored(f, level, tileX, tileY);
				lastLarge = new java.lang.ref.SoftReference<>(t);
				lastLargeKey = key;
			}
			return t;
		}
	}

	private Tile readStored(Ifd f, int level, int tileX, int tileY) throws IOException {

		int index = f.tiled ? tileY * f.tilesAcross() + tileX : tileY;
		if(index >= f.offsets.length)
			throw new IOException("No tile " + tileX + ", " + tileY + " in level " + level);
		int x = tileX * f.tileWidth, y = tileY * f.tileHeight;
		/* The rows of the tile or strip (the last strip may be shorter) */
		int rows = f.tiled ? f.tileHeight : Math.min(f.tileHeight, f.height - y);
		Object pixels;
		long count = f.counts[index];
		if(f.offsets[index] == 0 || count == 0)
			pixels = PyramidPixels.empty(bitDepth, f.tileWidth * rows);
		else {
			byte[] data = read(channel, f.offsets[index], (int)count, order).array();
			pixels = decode(f, data, f.tileWidth, rows);
		}
		return new Tile(x, y, f.tileWidth, rows, pixels);
	}

	/* For Ndpi: bytes of the file, a decoded JPEG in ImageJ form */
	byte[] readBytes(long pos, int n) throws IOException {

		return read(channel, pos, n, order).array();
	}

	Object jpegPixels(Ifd f, byte[] jpeg, int w, int rows) throws IOException {

		return fromJpeg(f, TiffCodecs.decodeJpeg(null, jpeg), w, rows);
	}

	/* The pixels of a tile or strip (w x rows) in ImageJ form */
	private Object decode(Ifd f, byte[] data, int w, int rows) throws IOException {

		int n = w * rows;
		if(f.compression == TiffCodecs.JPEG)
			return fromJpeg(f, TiffCodecs.decodeJpeg(f.jpegTables, data), w, rows);
		int bytesPerSample = f.bps / 8;
		byte[] raw = TiffCodecs.decompress(f.compression, data, n * f.spp * bytesPerSample);
		if(f.bps == 8) {
			if(f.predictor == 2)
				TiffCodecs.unpredict8(raw, w, rows, f.spp);
			if(bitDepth == 24) {
				int[] rgb = new int[n];
				for(int i = 0; i < n; i++) {
					int k = i * f.spp;
					rgb[i] = 0xff000000 | (raw[k] & 255) << 16 | (raw[k + 1] & 255) << 8 | (raw[k + 2] & 255);
				}
				if(f.photometric == 6)
					PyramidPixels.ycbcrToRgb(rgb);
				return rgb;
			}
			byte[] px = f.spp == 1 ? (raw.length == n ? raw : java.util.Arrays.copyOf(raw, n)) : new byte[n];
			if(f.spp > 1)
				for(int i = 0; i < n; i++)
					px[i] = raw[i * f.spp];
			if(f.photometric == 0)
				for(int i = 0; i < n; i++)
					px[i] = (byte)~px[i];
			if(f.sampleFormat == 2)
				for(int i = 0; i < n; i++)
					px[i] = (byte)(px[i] + 128);
			return px;
		}
		ByteBuffer bb = ByteBuffer.wrap(raw).order(order);
		if(f.bps == 16) {
			short[] s = new short[n * f.spp];
			bb.asShortBuffer().get(s, 0, Math.min(s.length, raw.length / 2));
			if(f.predictor == 2)
				TiffCodecs.unpredict16(s, w, rows, f.spp);
			if(bitDepth == 24) {
				int[] rgb = new int[n];
				for(int i = 0; i < n; i++) {
					int k = i * f.spp;
					rgb[i] = 0xff000000 | ((s[k] & 0xffff) >> 8) << 16 | ((s[k + 1] & 0xffff) >> 8) << 8 | ((s[k + 2] & 0xffff) >> 8);
				}
				return rgb;
			}
			short[] px = f.spp == 1 ? s : new short[n];
			if(f.spp > 1)
				for(int i = 0; i < n; i++)
					px[i] = s[i * f.spp];
			if(f.sampleFormat == 2)
				for(int i = 0; i < n; i++)
					px[i] = (short)(px[i] + 32768);
			return px;
		}
		if(bitDepth == 64 || f.bps == 64) {
			/* 64-bit pixels (or 64-bit samples as 32-bit float) */
			double[] px = new double[n];
			if(f.bps == 64 && f.sampleFormat == 3) {
				double[] v;
				if(f.predictor == 3)
					v = TiffCodecs.unpredictDouble(raw, w, rows, f.spp);
				else {
					v = new double[n * f.spp];
					bb.asDoubleBuffer().get(v, 0, Math.min(v.length, raw.length / 8));
				}
				for(int i = 0; i < n; i++)
					px[i] = v[i * f.spp];
			} else if(f.bps == 64) {
				long[] v = new long[n * f.spp];
				bb.asLongBuffer().get(v, 0, Math.min(v.length, raw.length / 8));
				if(f.predictor == 2)
					TiffCodecs.unpredict64(v, w, rows, f.spp);
				boolean unsigned = f.sampleFormat != 2;
				for(int i = 0; i < n; i++) {
					long s = v[i * f.spp];
					px[i] = unsigned && s < 0 ? s + 18446744073709551616.0 : s;
				}
			} else if(f.sampleFormat == 3) {
				float[] v;
				if(f.predictor == 3)
					v = TiffCodecs.unpredictFloat(raw, w, rows, f.spp);
				else {
					v = new float[n * f.spp];
					bb.asFloatBuffer().get(v, 0, Math.min(v.length, raw.length / 4));
				}
				for(int i = 0; i < n; i++)
					px[i] = v[i * f.spp];
			} else {
				int[] v = new int[n * f.spp];
				bb.asIntBuffer().get(v, 0, Math.min(v.length, raw.length / 4));
				if(f.predictor == 2)
					TiffCodecs.unpredict32(v, w, rows, f.spp);
				boolean unsigned = f.sampleFormat != 2;
				for(int i = 0; i < n; i++)
					px[i] = unsigned ? v[i * f.spp] & 0xffffffffL : v[i * f.spp];
			}
			if(bitDepth == 64)
				return px;
			float[] f32 = new float[n];
			for(int i = 0; i < n; i++)
				f32[i] = (float)px[i];
			return f32;
		}
		/* 32-bit: float, or integers as float */
		float[] px = new float[n];
		if(f.sampleFormat == 3) {
			float[] v;
			if(f.predictor == 3)
				v = TiffCodecs.unpredictFloat(raw, w, rows, f.spp);
			else {
				v = new float[n * f.spp];
				bb.asFloatBuffer().get(v, 0, Math.min(v.length, raw.length / 4));
			}
			for(int i = 0; i < n; i++)
				px[i] = v[i * f.spp];
		} else {
			int[] v = new int[n * f.spp];
			bb.asIntBuffer().get(v, 0, Math.min(v.length, raw.length / 4));
			if(f.predictor == 2)
				TiffCodecs.unpredict32(v, w, rows, f.spp);
			boolean unsigned = f.sampleFormat != 2;
			for(int i = 0; i < n; i++)
				px[i] = unsigned ? (float)(v[i * f.spp] & 0xffffffffL) : v[i * f.spp];
		}
		return px;
	}

	/* A decoded JPEG: 1 band gray, 3 bands RGB or YCbCr (converted) */
	private Object fromJpeg(Ifd f, Raster r, int w, int rows) {

		int n = w * rows;
		int rw = Math.min(w, r.getWidth()), rh = Math.min(rows, r.getHeight());
		int bands = r.getNumBands();
		if(bitDepth != 24) {
			byte[] px = new byte[n];
			int[] row = new int[rw];
			for(int y = 0; y < rh; y++) {
				r.getSamples(r.getMinX(), r.getMinY() + y, rw, 1, 0, row);
				for(int x = 0; x < rw; x++)
					px[y * w + x] = (byte)row[x];
			}
			return px;
		}
		int[] rgb = new int[n];
		int[] a = new int[rw], b = new int[rw], c = new int[rw];
		for(int y = 0; y < rh; y++) {
			r.getSamples(r.getMinX(), r.getMinY() + y, rw, 1, 0, a);
			r.getSamples(r.getMinX(), r.getMinY() + y, rw, 1, Math.min(1, bands - 1), b);
			r.getSamples(r.getMinX(), r.getMinY() + y, rw, 1, Math.min(2, bands - 1), c);
			for(int x = 0; x < rw; x++)
				rgb[y * w + x] = 0xff000000 | (a[x] & 255) << 16 | (b[x] & 255) << 8 | (c[x] & 255);
		}
		/* readRaster gives the components as coded: YCbCr (photometric 6, the default of JPEG in TIFF) is converted */
		if(f.photometric == 6 || (f.photometric != 2 && bands == 3 && !rgbComponentIds(f)))
			PyramidPixels.ycbcrToRgb(rgb);
		return rgb;
	}

	/* Photometric RGB: the JPEG holds RGB (e.g. Aperio), no conversion */
	private static boolean rgbComponentIds(Ifd f) {

		return f.photometric == 2;
	}

	/** The pixel size of level 0 (in µm if known), and its unit; from OME-XML, an SVS description or the resolution tags. */
	public double[] getPixelSize() {

		double[] philips = philipsPixelSize();
		if(philips != null)
			return philips;
		String d = base.description;
		if(d != null) {
			Matcher m = Pattern.compile("PhysicalSizeX=\"([0-9.eE+-]+)\"").matcher(d);
			Matcher my = Pattern.compile("PhysicalSizeY=\"([0-9.eE+-]+)\"").matcher(d);
			if(m.find()) {
				double x = Double.parseDouble(m.group(1));
				double y = my.find() ? Double.parseDouble(my.group(1)) : x;
				return new double[]{x, y};
			}
			Matcher mpp = Pattern.compile("MPP\\s*=\\s*([0-9.eE+-]+)").matcher(d);
			if(mpp.find()) {
				double v = Double.parseDouble(mpp.group(1));
				return new double[]{v, v};
			}
		}
		if(base.xResolution > 0 && base.yResolution > 0 && base.resolutionUnit != 1) {
			double perUnit = base.resolutionUnit == 3 ? 10000.0 : 25400.0; // µm per cm or inch
			/* ImageJ TIFFs: "unit=..." with pixels per unit */
			if(d != null && d.startsWith("ImageJ") && d.contains("unit=")) {
				return new double[]{1.0 / base.xResolution, 1.0 / base.yResolution};
			}
			return new double[]{perUnit / base.xResolution, perUnit / base.yResolution};
		}
		return null;
	}

	/** The unit of getPixelSize(). */
	public String getUnit() {

		String d = base.description;
		if(d != null) {
			Matcher m = Pattern.compile("PhysicalSizeXUnit=\"([^\"]+)\"").matcher(d);
			if(m.find())
				return m.group(1).equals("um") ? "µm" : m.group(1);
			if(d.startsWith("ImageJ")) {
				Matcher u = Pattern.compile("unit=([^\\n]+)").matcher(d);
				if(u.find())
					return u.group(1).trim().replace("micron", "µm").replace("\\u00B5m", "µm");
			}
		}
		return "µm";
	}

	/** A short description of the levels (for the dialog and the info). */
	public Map<String, String> describeLevels() {

		Map<String, String> m = new LinkedHashMap<>();
		int bytes = bitDepth == 24 ? 4 : bitDepth / 8;
		for(int i = 0; i < getLevelCount(); i++) {
			int w = getWidth(i), h = getHeight(i);
			m.put(String.valueOf(i), String.format(Locale.ROOT, "%d: %d x %d (%s%s)", i, w, h, zarrswtBytes((long)w * h * bytes), isComputed(i) ? ", computed" : ""));
		}
		return m;
	}

	static String zarrswtBytes(long b) {

		if(b >= (1L << 30))
			return String.format(Locale.ROOT, "%.1f GB", b / (double)(1L << 30));
		if(b >= (1L << 20))
			return String.format(Locale.ROOT, "%.1f MB", b / (double)(1L << 20));
		return String.format(Locale.ROOT, "%.1f KB", b / 1024.0);
	}

	@Override
	public void clearCache() {

		cache.clear();
		stripTiles.values().forEach(StripTiles::clear);
		if(computed != null)
			computed.clearCache();
	}

	@Override
	public void close() {

		cache.clear();
		stripTiles.clear();
		if(computed != null)
			computed.reset();
		channel.close();
	}

	/* An LRU cache of the tiles (level, x, y), limited by bytes */
	private static final class TileCacheAccess {

		private final long max;
		private long bytes;
		private final LinkedHashMap<Long, Tile> tiles = new LinkedHashMap<>(256, 0.75f, true);
		private final Map<Long, Long> sizes = new java.util.HashMap<>();

		TileCacheAccess(long max) {

			this.max = max;
		}

		private static long key(int level, int x, int y) {

			return ((long)level << 56) | ((long)(x & 0xfffffff) << 28) | (y & 0xfffffff);
		}

		synchronized Tile get(int level, int x, int y) {

			return tiles.get(key(level, x, y));
		}

		synchronized void put(int level, int x, int y, Tile tile, long size) {

			long k = key(level, x, y);
			if(tiles.put(k, tile) == null) {
				sizes.put(k, size);
				bytes += size;
			}
			var it = tiles.entrySet().iterator();
			while(bytes > max && it.hasNext()) {
				long old = it.next().getKey();
				if(old == k)
					break;
				it.remove();
				Long s = sizes.remove(old);
				bytes -= s == null ? 0 : s;
			}
		}

		synchronized void clear() {

			tiles.clear();
			sizes.clear();
			bytes = 0;
		}
	}
}
