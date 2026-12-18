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

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import dev.zarr.conventions.ome.MultiscaleImage;
import dev.zarr.conventions.ome.metadata.Axis;
import dev.zarr.conventions.ome.metadata.Dataset;
import dev.zarr.conventions.ome.metadata.MultiscalesEntry;
import dev.zarr.conventions.ome.metadata.OmeroChannel;
import dev.zarr.conventions.ome.metadata.OmeroMetadata;
import dev.zarr.conventions.ome.metadata.transform.CoordinateTransformation;
import dev.zarr.conventions.ome.metadata.transform.ScaleCoordinateTransformation;
import dev.zarr.zarrjava.ZarrException;
import dev.zarr.zarrjava.core.Array;
import dev.zarr.zarrjava.store.FilesystemStore;
import dev.zarr.zarrjava.store.HttpStore;
import dev.zarr.zarrjava.store.ReadOnlyZipStore;
import dev.zarr.zarrjava.store.Store;
import dev.zarr.zarrjava.store.StoreHandle;

/**
 * A Zarr image (an OME-Zarr multiscale image or a single Zarr array) as a pyramid:
 * the resolution levels with their sizes, the axes (t, c, z, y, x), the pixel sizes,
 * the channels, and reads of planes, regions and cached tiles in ImageJ pixel arrays
 * (byte[], short[], float[], double[] with set64Bit()). It has no user interface: the importer uses it for
 * images and virtual stacks, a pyramid viewer can use it for the tiles of the
 * visible region at the level of the magnification (see {@link #levelFor(double)}
 * and {@link #readTile}).
 */
public final class ZarrImage implements TiledPyramid {

	/** The axes in ImageJ order; -1 in {@link Level#axis} if a level has no such axis. */
	public static final int T = 0, C = 1, Z = 2, Y = 3, X = 4;
	private static final String[] AXIS_NAMES = { "t", "c", "z", "y", "x" };

	/** One resolution level. */
	public static final class Level {

		public final int index;
		public final String path;
		public final Array array;
		/** The shape and the chunk shape in the order of the array. */
		public final long[] shape;
		public final int[] chunks;
		/** The position of t, c, z, y, x in the array (or -1). */
		public final int[] axis;
		/** The pixel size of x, y, z (in the unit of the axis; 1 if unknown). */
		public final double[] scale;

		Level(int index, String path, Array array, int[] axis, double[] scale) {

			this.index = index;
			this.path = path;
			this.array = array;
			this.shape = array.metadata().shape.clone();
			this.chunks = array.metadata().chunkShape().clone();
			this.axis = axis;
			this.scale = scale;
		}

		/** The size of t, c, z, y or x (1 if the level has no such axis). */
		public int size(int dim) {

			return axis[dim] < 0 ? 1 : (int)Math.min(Integer.MAX_VALUE, shape[axis[dim]]);
		}

		/** The chunk size of t, c, z, y or x (1 if the level has no such axis). */
		public int chunk(int dim) {

			return axis[dim] < 0 ? 1 : chunks[axis[dim]];
		}

		public long planeBytes(int bytesPerPixel) {

			return (long)size(X) * size(Y) * bytesPerPixel;
		}
	}

	/** A channel of the OME metadata (or a default). */
	public static final class Channel {

		public final String label;
		/** RGB color (0xRRGGBB) or -1. */
		public final int color;
		/** The display range (NaN if unknown). */
		public final double start, end;

		Channel(String label, int color, double start, double end) {

			this.label = label;
			this.color = color;
			this.start = start;
			this.end = end;
		}
	}

	private final Store store;
	private final String location;
	private final String name;
	private final boolean ome;
	private final List<Level> levels;
	private final List<Channel> channels;
	private final String unitXY, unitZ, unitT;
	private final double frameInterval;
	private final ucar.ma2.DataType dataType;
	private final TileCache cache = new TileCache(256L << 20);
	/* 64-bit (double) pixels for data types that 32-bit float can't hold exactly (see set64Bit()) */
	private volatile boolean use64;

	private ZarrImage(Store store, String location, String name, boolean ome, List<Level> levels, List<Channel> channels,
			String unitXY, String unitZ, String unitT, double frameInterval) {

		this.store = store;
		this.location = location;
		this.name = name;
		this.ome = ome;
		this.levels = Collections.unmodifiableList(levels);
		this.channels = Collections.unmodifiableList(channels);
		this.unitXY = unitXY;
		this.unitZ = unitZ;
		this.unitT = unitT;
		this.frameInterval = frameInterval;
		this.dataType = levels.get(0).array.metadata().dataType().getMA2DataType();
	}

	/**
	 * Opens a Zarr image: a folder (".zarr"), a zip file or an http(s) URL. An
	 * OME-Zarr multiscale image (also in the bioformats2raw layout: the first image
	 * "0") gives all its levels, a single array one level.
	 */
	public static ZarrImage open(String location) throws IOException, ZarrException {

		String trimmed = location.trim();
		while(trimmed.length() > 1 && (trimmed.endsWith("/") || trimmed.endsWith("\\")))
			trimmed = trimmed.substring(0, trimmed.length() - 1);
		Store store;
		String name;
		String lower = trimmed.toLowerCase(Locale.ROOT);
		if(lower.startsWith("http://") || lower.startsWith("https://")) {
			store = new HttpStore(trimmed);
			String p = URI.create(trimmed).getPath();
			name = p == null || p.isEmpty() ? trimmed : p.substring(p.lastIndexOf('/') + 1);
		} else {
			Path path = Paths.get(trimmed);
			if(!Files.exists(path))
				throw new IOException("Not found: " + path);
			store = Files.isRegularFile(path) && lower.endsWith(".zip") ? new ReadOnlyZipStore(path) : new FilesystemStore(path);
			name = path.getFileName().toString();
		}
		StoreHandle root = new StoreHandle(store);
		/* OME-Zarr: the multiscales metadata of the root, else of the first image (bioformats2raw) */
		for(StoreHandle handle : new StoreHandle[]{root, root.resolve("0")}) {
			MultiscaleImage image = tryMultiscale(handle);
			if(image != null)
				return fromMultiscale(store, trimmed, name, image);
		}
		/* A single array */
		Array array = Array.open(root);
		int[] axis = guessAxes(array.metadata().ndim(), dimensionNames(array));
		List<Level> levels = new ArrayList<>();
		levels.add(new Level(0, "", array, axis, new double[]{1, 1, 1}));
		return new ZarrImage(store, trimmed, name, false, levels, defaultChannels(levels.get(0)), "pixel", "pixel", "sec", 1);
	}

	private static MultiscaleImage tryMultiscale(StoreHandle handle) {

		try {
			MultiscaleImage image = MultiscaleImage.open(handle);
			return image.getScaleLevelCount() > 0 ? image : null;
		} catch(Exception | LinkageError e) {
			return null;
		}
	}

	private static ZarrImage fromMultiscale(Store store, String location, String name, MultiscaleImage image) throws IOException, ZarrException {

		MultiscalesEntry entry = image.getMultiscaleNode(0);
		List<Axis> axes = entry.axes;
		int[] axis = new int[5];
		Arrays.fill(axis, -1);
		String unitXY = "pixel", unitZ = "pixel", unitT = "sec";
		if(axes != null && !axes.isEmpty()) {
			for(int i = 0; i < axes.size(); i++) {
				Axis a = axes.get(i);
				String n = a.name == null ? "" : a.name.toLowerCase(Locale.ROOT);
				String type = a.type == null ? "" : a.type.toLowerCase(Locale.ROOT);
				int dim = indexOf(n);
				if(dim < 0 && "channel".equals(type))
					dim = C;
				if(dim < 0 && "time".equals(type))
					dim = T;
				if(dim >= 0 && axis[dim] < 0)
					axis[dim] = i;
				if(a.unit != null) {
					if(dim == X || dim == Y)
						unitXY = unit(a.unit);
					else if(dim == Z)
						unitZ = unit(a.unit);
					else if(dim == T)
						unitT = unit(a.unit);
				}
			}
		}
		List<Level> levels = new ArrayList<>();
		int count = image.getScaleLevelCount();
		double frameInterval = 1;
		for(int i = 0; i < count; i++) {
			Array array = image.openScaleLevel(i);
			int[] ax = axis;
			if(axes == null || axes.isEmpty())
				ax = guessAxes(array.metadata().ndim(), dimensionNames(array));
			Dataset ds = i < entry.datasets.size() ? entry.datasets.get(i) : null;
			double[] s = scaleOf(ds, entry.coordinateTransformations, ax, array.metadata().ndim());
			if(i == 0 && ax[T] >= 0) {
				double[] all = allScales(ds, entry.coordinateTransformations, array.metadata().ndim());
				if(all != null && all[ax[T]] > 0)
					frameInterval = all[ax[T]];
			}
			levels.add(new Level(i, ds != null ? ds.path : String.valueOf(i), array, ax.clone(), s));
		}
		List<Channel> channels = channels(image.getOmeroMetadata(), levels.get(0));
		return new ZarrImage(store, location, name, true, levels, channels, unitXY, unitZ, unitT, frameInterval);
	}

	/* x, y, z pixel sizes from the scale transformations (dataset and multiscale, multiplied) */
	private static double[] scaleOf(Dataset ds, List<CoordinateTransformation> global, int[] axis, int ndim) {

		double[] all = allScales(ds, global, ndim);
		double[] s = {1, 1, 1};
		if(all == null)
			return s;
		int[] dims = {X, Y, Z};
		for(int k = 0; k < 3; k++) {
			int a = axis[dims[k]];
			if(a >= 0 && all[a] > 0)
				s[k] = all[a];
		}
		return s;
	}

	private static double[] allScales(Dataset ds, List<CoordinateTransformation> global, int ndim) {

		double[] all = null;
		List<List<CoordinateTransformation>> lists = new ArrayList<>();
		if(ds != null && ds.coordinateTransformations != null)
			lists.add(ds.coordinateTransformations);
		if(global != null)
			lists.add(global);
		for(List<CoordinateTransformation> list : lists) {
			for(CoordinateTransformation t : list) {
				if(t instanceof ScaleCoordinateTransformation && ((ScaleCoordinateTransformation)t).scale != null) {
					List<Double> scale = ((ScaleCoordinateTransformation)t).scale;
					if(scale.size() != ndim)
						continue;
					if(all == null) {
						all = new double[ndim];
						Arrays.fill(all, 1);
					}
					for(int i = 0; i < ndim; i++)
						all[i] *= scale.get(i);
				}
			}
		}
		return all;
	}

	private static List<Channel> channels(OmeroMetadata omero, Level level) {

		int n = level.size(C);
		if(omero == null || omero.channels == null || omero.channels.isEmpty())
			return defaultChannels(level);
		List<Channel> list = new ArrayList<>();
		for(int i = 0; i < n; i++) {
			OmeroChannel ch = i < omero.channels.size() ? omero.channels.get(i) : null;
			if(ch == null) {
				list.add(new Channel("Channel " + (i + 1), -1, Double.NaN, Double.NaN));
				continue;
			}
			int color = -1;
			if(ch.color != null) {
				try {
					color = Integer.parseInt(ch.color.replace("#", ""), 16) & 0xffffff;
				} catch(NumberFormatException e) {
					color = -1;
				}
			}
			double start = ch.window != null && ch.window.start != null ? ch.window.start : Double.NaN;
			double end = ch.window != null && ch.window.end != null ? ch.window.end : Double.NaN;
			list.add(new Channel(ch.label != null ? ch.label : "Channel " + (i + 1), color, start, end));
		}
		return list;
	}

	private static List<Channel> defaultChannels(Level level) {

		List<Channel> list = new ArrayList<>();
		for(int i = 0; i < level.size(C); i++)
			list.add(new Channel("Channel " + (i + 1), -1, Double.NaN, Double.NaN));
		return list;
	}

	/* Zarr v3 dimension names, else null */
	private static String[] dimensionNames(Array array) {

		if(array.metadata() instanceof dev.zarr.zarrjava.v3.ArrayMetadata) {
			dev.zarr.zarrjava.v3.ArrayMetadata m = (dev.zarr.zarrjava.v3.ArrayMetadata)array.metadata();
			if(m.dimensionNames != null)
				return m.dimensionNames;
		}
		return null;
	}

	/* The axes from the dimension names, else from the number of dimensions (the last two are y, x) */
	static int[] guessAxes(int ndim, String[] names) {

		int[] axis = new int[5];
		Arrays.fill(axis, -1);
		if(names != null && names.length == ndim) {
			for(int i = 0; i < ndim; i++) {
				int dim = indexOf(names[i] == null ? "" : names[i].toLowerCase(Locale.ROOT));
				if(dim >= 0 && axis[dim] < 0)
					axis[dim] = i;
			}
			if(axis[X] >= 0 && axis[Y] >= 0)
				return axis;
			Arrays.fill(axis, -1);
		}
		/* tczyx from the end: 2 -> yx, 3 -> zyx, 4 -> czyx, 5 -> tczyx */
		int[] order = {X, Y, Z, C, T};
		for(int k = 0; k < Math.min(ndim, 5); k++)
			axis[order[k]] = ndim - 1 - k;
		return axis;
	}

	private static int indexOf(String name) {

		for(int i = 0; i < AXIS_NAMES.length; i++)
			if(AXIS_NAMES[i].equals(name))
				return i;
		return -1;
	}

	private static String unit(String unit) {

		switch(unit) {
			case "micrometer":
				return "µm";
			case "nanometer":
				return "nm";
			case "millimeter":
				return "mm";
			case "second":
				return "sec";
			case "millisecond":
				return "ms";
			default:
				return unit;
		}
	}

	public String getLocation() {

		return location;
	}

	public String getName() {

		return name;
	}

	public boolean isOme() {

		return ome;
	}

	public List<Level> getLevels() {

		return levels;
	}

	public Level getLevel(int index) {

		return levels.get(index);
	}

	public List<Channel> getChannels() {

		return channels;
	}

	public String getUnitXY() {

		return unitXY;
	}

	public String getUnitZ() {

		return unitZ;
	}

	public String getUnitT() {

		return unitT;
	}

	public double getFrameInterval() {

		return frameInterval;
	}

	/** The Zarr data type (e.g. "uint16"). */
	public String getDataTypeName() {

		return levels.get(0).array.metadata().dataType().toString().toLowerCase(Locale.ROOT);
	}

	/**
	 * The ImageJ bit depth: 8 (uint8), 16 (uint16, int16 with a signed calibration), 64 (float64
	 * and 32/64-bit integers, if set64Bit(true)) or 32 (other types as float).
	 */
	@Override
	public int getBitDepth() {

		switch(dataType) {
			case UBYTE:
				return 8;
			case USHORT:
			case SHORT:
				return 16;
			default:
				return use64 && has64BitData() ? 64 : 32;
		}
	}

	/**
	 * True if the data type has values that 32-bit float can't hold exactly: float64 and 32 or
	 * 64-bit integers (e.g. label images with more than 16,777,216 labels). With 64-bit
	 * (double) pixels they are exact (integers up to 2^53).
	 */
	public boolean has64BitData() {

		switch(dataType) {
			case DOUBLE:
			case INT:
			case UINT:
			case LONG:
			case ULONG:
				return true;
			default:
				return false;
		}
	}

	/**
	 * Reads the pixels as 64-bit (double) instead of 32-bit float, for the data types of
	 * has64BitData(); the default is 32-bit. Frees the cached tiles: set it before reading.
	 */
	public void set64Bit(boolean use64) {

		if(this.use64 == use64)
			return;
		this.use64 = use64;
		cache.clear();
		synchronized(planeBlocks) {
			planeBlocks.clear();
		}
	}

	public boolean is64Bit() {

		return getBitDepth() == 64;
	}

	/** True for int16: the pixels are shifted by 32768 (ImageJ's signed 16-bit calibration). */
	public boolean isSigned16() {

		return dataType == ucar.ma2.DataType.SHORT;
	}

	public int getBytesPerPixel() {

		return getBitDepth() / 8;
	}

	/**
	 * The level for a magnification (screen pixels per pixel of level 0): the
	 * coarsest level that still has at least one pixel per screen pixel (for a pyramid
	 * viewer).
	 */
	public int levelFor(double magnification) {

		Level base = levels.get(0);
		int best = 0;
		for(Level level : levels) {
			double factor = (double)base.size(X) / level.size(X);
			if(factor * magnification <= 1.0 + 1e-9)
				best = level.index;
		}
		return best;
	}

	/** Reads a whole plane (t, c, z) of a level. */
	public Object readPlane(int level, int t, int c, int z) throws ZarrException {

		Level l = levels.get(level);
		int cz = zChunk(l);
		long blockBytes = (long)l.size(X) * l.size(Y) * getBytesPerPixel() * cz;
		if(cz <= 1 || blockBytes > PLANE_BLOCK_BYTES)
			return readRegion(level, t, c, z, 0, 0, l.size(X), l.size(Y));
		/*
		 * Chunks of several planes (e.g. 64 x 64 x 64): the planes of a chunk depth are read
		 * together (otherwise each chunk is read again for each of its planes)
		 */
		int zb = z / cz * cz;
		String key = level + "/" + t + "/" + c + "/" + zb;
		Object[] block;
		synchronized(planeBlocks) {
			block = planeBlocks.get(key);
		}
		if(block == null) {
			block = readBlock(level, t, c, zb, Math.min(cz, l.size(Z) - zb), 0, 0, l.size(X), l.size(Y));
			synchronized(planeBlocks) {
				planeBlocks.put(key, block);
			}
		}
		return block[z - zb];
	}

	/* Blocks of whole planes (see readPlane()): the last two */
	private static final long PLANE_BLOCK_BYTES = 256L << 20;
	private final Map<String, Object[]> planeBlocks = new java.util.LinkedHashMap<>(4, 0.75f, true) {

		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Object[]> e) {

			return size() > 2;
		}
	};

	/* The chunk size in z (1 without a z axis) */
	private static int zChunk(Level l) {

		return l.axis[Z] < 0 || l.size(Z) <= 1 ? 1 : l.chunk(Z);
	}

	/* Reads nz planes (z0 ...) of a region at once */
	private Object[] readBlock(int level, int t, int c, int z0, int nz, int x, int y, int w, int h) throws ZarrException {

		Level l = levels.get(level);
		int ndim = l.shape.length;
		long[] offset = new long[ndim];
		long[] shape = new long[ndim];
		Arrays.fill(shape, 1);
		int[] pos = {t, c, z0, y, x};
		int[] size = {1, 1, nz, h, w};
		for(int d = 0; d < 5; d++) {
			if(l.axis[d] < 0)
				continue;
			offset[l.axis[d]] = pos[d];
			shape[l.axis[d]] = size[d];
		}
		ucar.ma2.Array data = l.array.read(offset, shape, true);
		boolean transpose = l.axis[Y] > l.axis[X];
		Object[] planes = new Object[nz];
		for(int k = 0; k < nz; k++)
			planes[k] = toImageJ(data.slice(l.axis[Z], k).copy(), w, h, transpose);
		return planes;
	}

	/** Reads a region of a plane: w * h pixels, row by row (as ImageJ). */
	public Object readRegion(int level, int t, int c, int z, int x, int y, int w, int h) throws ZarrException {

		Level l = levels.get(level);
		int ndim = l.shape.length;
		long[] offset = new long[ndim];
		long[] shape = new long[ndim];
		Arrays.fill(shape, 1);
		int[] pos = {t, c, z, y, x};
		int[] size = {1, 1, 1, h, w};
		for(int d = 0; d < 5; d++) {
			if(l.axis[d] < 0)
				continue;
			offset[l.axis[d]] = pos[d];
			shape[l.axis[d]] = size[d];
		}
		ucar.ma2.Array data = l.array.read(offset, shape, true);
		boolean transpose = l.axis[Y] > l.axis[X];
		return toImageJ(data, w, h, transpose);
	}

	/* The ImageJ pixel array of a read region (C order: y, x; or x, y if the axes are swapped) */
	private Object toImageJ(ucar.ma2.Array data, int w, int h, boolean transpose) {

		Object storage = data.get1DJavaArray(data.getDataType());
		int n = w * h;
		Object out;
		switch(getBitDepth()) {
			case 8: {
				byte[] src = (byte[])storage;
				out = src.length == n ? src : Arrays.copyOf(src, n);
				break;
			}
			case 16: {
				short[] src = (short[])storage;
				short[] dst = src.length == n ? src : Arrays.copyOf(src, n);
				if(isSigned16()) {
					if(dst == src)
						dst = src.clone();
					for(int i = 0; i < n; i++)
						dst[i] = (short)(dst[i] + 32768);
				}
				out = dst;
				break;
			}
			case 64: {
				double[] dst = new double[n];
				if(storage instanceof double[])
					System.arraycopy(storage, 0, dst, 0, n);
				else
					toDouble(data, storage, dst);
				out = dst;
				break;
			}
			default: {
				float[] dst = new float[n];
				if(storage instanceof float[])
					System.arraycopy(storage, 0, dst, 0, n);
				else {
					double[] d = new double[n];
					toDouble(data, storage, d);
					for(int i = 0; i < n; i++)
						dst[i] = (float)d[i];
				}
				out = dst;
			}
		}
		return transpose ? transpose(out, w, h) : out;
	}

	/* The values of a read region as double (unsigned integer types without the sign) */
	private static void toDouble(ucar.ma2.Array data, Object storage, double[] dst) {

		int n = dst.length;
		boolean unsigned = data.getDataType().isUnsigned();
		if(storage instanceof int[] s) {
			for(int i = 0; i < n; i++)
				dst[i] = unsigned ? s[i] & 0xFFFFFFFFL : s[i];
		} else if(storage instanceof long[] s) {
			for(int i = 0; i < n; i++)
				dst[i] = unsigned && s[i] < 0 ? s[i] + 18446744073709551616.0 : s[i];
		} else if(storage instanceof byte[] s) {
			for(int i = 0; i < n; i++)
				dst[i] = unsigned ? s[i] & 255 : s[i];
		} else if(storage instanceof short[] s) {
			for(int i = 0; i < n; i++)
				dst[i] = unsigned ? s[i] & 65535 : s[i];
		} else if(storage instanceof float[] s) {
			for(int i = 0; i < n; i++)
				dst[i] = s[i];
		} else if(storage instanceof double[] s) {
			System.arraycopy(s, 0, dst, 0, n);
		} else {
			ucar.ma2.IndexIterator it = data.getIndexIterator();
			for(int i = 0; i < n && it.hasNext(); i++)
				dst[i] = ((Number)it.getObjectNext()).doubleValue();
		}
	}

	/* The data was read as x rows of y: to y rows of x */
	private static Object transpose(Object a, int w, int h) {

		if(a instanceof byte[]) {
			byte[] s = (byte[])a, d = new byte[s.length];
			for(int x = 0; x < w; x++)
				for(int y = 0; y < h; y++)
					d[y * w + x] = s[x * h + y];
			return d;
		}
		if(a instanceof short[]) {
			short[] s = (short[])a, d = new short[s.length];
			for(int x = 0; x < w; x++)
				for(int y = 0; y < h; y++)
					d[y * w + x] = s[x * h + y];
			return d;
		}
		if(a instanceof double[]) {
			double[] s = (double[])a, d = new double[s.length];
			for(int x = 0; x < w; x++)
				for(int y = 0; y < h; y++)
					d[y * w + x] = s[x * h + y];
			return d;
		}
		float[] s = (float[])a, d = new float[s.length];
		for(int x = 0; x < w; x++)
			for(int y = 0; y < h; y++)
				d[y * w + x] = s[x * h + y];
		return d;
	}

	/**
	 * A tile of a plane: the region of chunk (tileX, tileY) of a level, cached (for a
	 * pyramid viewer that draws the visible tiles). Tiles at the right and bottom
	 * edges are smaller.
	 */
	@Override
	public Tile readTile(int level, int t, int c, int z, int tileX, int tileY) throws ZarrException {

		Level l = levels.get(level);
		int tw = l.chunk(X), th = l.chunk(Y);
		int x = tileX * tw, y = tileY * th;
		int w = Math.min(tw, l.size(X) - x), h = Math.min(th, l.size(Y) - y);
		if(w <= 0 || h <= 0)
			throw new IllegalArgumentException("No tile " + tileX + ", " + tileY + " in level " + level);
		TileCache.Key key = new TileCache.Key(level, t, c, z, tileX, tileY);
		Tile tile = cache.get(key);
		if(tile == null) {
			int cz = zChunk(l);
			if(cz > 1) {
				/* Chunks of several planes: the tiles of all planes of the chunk are read together */
				int zb = z / cz * cz, nz = Math.min(cz, l.size(Z) - zb);
				Object[] planes = readBlock(level, t, c, zb, nz, x, y, w, h);
				for(int k = 0; k < nz; k++) {
					Tile tk = new Tile(x, y, w, h, planes[k]);
					cache.put(new TileCache.Key(level, t, c, zb + k, tileX, tileY), tk, (long)w * h * getBytesPerPixel());
					if(zb + k == z)
						tile = tk;
				}
			} else {
				tile = new Tile(x, y, w, h, readRegion(level, t, c, z, x, y, w, h));
				cache.put(key, tile, (long)w * h * getBytesPerPixel());
			}
		}
		return tile;
	}

	/** A tile from the cache, or null if it is not loaded (does not read). */
	@Override
	public Tile getCachedTile(int level, int t, int c, int z, int tileX, int tileY) {

		return cache.get(new TileCache.Key(level, t, c, z, tileX, tileY));
	}

	@Override
	public int getDepth(int level) {

		return getLevel(level).size(Z);
	}

	@Override
	public int getLevelCount() {

		return levels.size();
	}

	@Override
	public int getWidth(int level) {

		return levels.get(level).size(X);
	}

	@Override
	public int getHeight(int level) {

		return levels.get(level).size(Y);
	}

	@Override
	public int getTileWidth(int level) {

		return levels.get(level).chunk(X);
	}

	@Override
	public int getTileHeight(int level) {

		return levels.get(level).chunk(Y);
	}

	@Override
	public int getTileDepth(int level) {

		return levels.get(level).chunk(Z);
	}

	/** A short description of the levels (for the dialog and the info). */
	public Map<String, String> describeLevels() {

		Map<String, String> m = new LinkedHashMap<>();
		for(Level l : levels) {
			long bytes = l.planeBytes(getBytesPerPixel()) * l.size(C) * l.size(Z) * l.size(T);
			m.put(String.valueOf(l.index), String.format(Locale.ROOT, "%d: %d x %d%s%s%s (%s)", l.index, l.size(X), l.size(Y),
					l.size(C) > 1 ? ", " + l.size(C) + " ch" : "", l.size(Z) > 1 ? ", " + l.size(Z) + " z" : "",
					l.size(T) > 1 ? ", " + l.size(T) + " t" : "", bytes(bytes)));
		}
		return m;
	}

	static String bytes(long b) {

		if(b >= (1L << 30))
			return String.format(Locale.ROOT, "%.1f GB", b / (double)(1L << 30));
		if(b >= (1L << 20))
			return String.format(Locale.ROOT, "%.1f MB", b / (double)(1L << 20));
		return String.format(Locale.ROOT, "%.1f KB", b / 1024.0);
	}

	@Override
	public void clearCache() {

		synchronized(planeBlocks) {
			planeBlocks.clear();
		}

		cache.clear();
	}

	@Override
	public void close() {

		cache.clear();
		if(store instanceof AutoCloseable) {
			try {
				((AutoCloseable)store).close();
			} catch(Exception e) {
				// ignore
			}
		}
	}
}
