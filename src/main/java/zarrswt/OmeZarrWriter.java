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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import dev.zarr.conventions.ome.metadata.Axis;
import dev.zarr.conventions.ome.metadata.MultiscalesEntry;
import dev.zarr.conventions.ome.metadata.transform.CoordinateTransformation;
import dev.zarr.conventions.ome.metadata.transform.ScaleCoordinateTransformation;
import dev.zarr.conventions.ome.v0_5.MultiscaleImage;
import dev.zarr.zarrjava.core.Array;
import dev.zarr.zarrjava.store.FilesystemStore;
import ij.measure.Calibration;
import ij.process.ImageProcessor;
import ucar.ma2.DataType;

/**
 * Writes an OME-Zarr 0.5 pyramid (Zarr v3, zstd): level 0 block by block (writeBlock()), the
 * coarser levels as 2 x 2 means (buildLevels()) and the channel metadata (writeChannels()).
 * Axes t, c, z, y, x (t, c and z only if there is more than one). Pixel types: 8-bit (uint8),
 * 16-bit (uint16, or int16 for signed 16-bit images), 32-bit (float32), 64-bit (float64) and RGB (three uint8
 * channels per channel of the image). Blocks written in parallel must not share chunks (e.g.
 * blocks aligned to the chunk size).
 */
public final class OmeZarrWriter {

	private final Path out;
	private final int width, height, nc, nz, nt, bits, chunk, levels;
	private final boolean signed16;
	private final MultiscaleImage image;
	private final Array[] arrays;

	/**
	 * Creates the pyramid (the folder must not exist).
	 *
	 * @param nc the channels of the image (RGB: written as 3 channels each)
	 * @param cal the calibration of level 0 (pixel size, unit, z spacing, frame interval)
	 */
	public OmeZarrWriter(Path out, int width, int height, int nc, int nz, int nt, int bits, boolean signed16, int chunk, int levels, Calibration cal) throws Exception {

		if(Files.exists(out))
			throw new IllegalArgumentException("The output exists: " + out + "\nChoose another name.");
		this.out = out;
		this.width = width;
		this.height = height;
		this.nc = nc;
		this.nz = nz;
		this.nt = nt;
		this.bits = bits;
		this.signed16 = signed16 && bits == 16;
		this.chunk = chunk;
		this.levels = Math.max(1, levels);
		String unit = omeUnit(cal != null ? cal.getUnit() : null);
		boolean scaled = cal != null && cal.scaled();
		List<Axis> axes = new ArrayList<>();
		if(nt > 1)
			axes.add(new Axis("t", "time", cal != null && cal.frameInterval > 0 ? timeUnit(cal.getTimeUnit()) : null));
		if(outChannels() > 1)
			axes.add(new Axis("c", "channel", null));
		if(nz > 1)
			axes.add(new Axis("z", "space", unit));
		axes.add(new Axis("y", "space", unit));
		axes.add(new Axis("x", "space", unit));
		image = MultiscaleImage.create(new FilesystemStore(out).resolve(), new MultiscalesEntry(axes, new ArrayList<>()));
		dev.zarr.zarrjava.v3.DataType type = bits == 8 || bits == 24 ? dev.zarr.zarrjava.v3.DataType.UINT8
				: bits == 16 ? (this.signed16 ? dev.zarr.zarrjava.v3.DataType.INT16 : dev.zarr.zarrjava.v3.DataType.UINT16)
						: bits == 64 ? dev.zarr.zarrjava.v3.DataType.FLOAT64 : dev.zarr.zarrjava.v3.DataType.FLOAT32;
		double pw = scaled ? cal.pixelWidth : 1, ph = scaled ? cal.pixelHeight : 1, pd = scaled ? cal.pixelDepth : 1;
		double ft = cal != null && cal.frameInterval > 0 ? cal.frameInterval : 1;
		List<String> names = new ArrayList<>();
		for(Axis a : axes)
			names.add(a.name);
		arrays = new Array[this.levels];
		for(int l = 0; l < this.levels; l++) {
			int w = Math.max(1, width >> l), h = Math.max(1, height >> l);
			List<Long> shape = new ArrayList<>();
			List<Integer> chunks = new ArrayList<>();
			List<Double> scale = new ArrayList<>();
			if(nt > 1) {
				shape.add((long)nt);
				chunks.add(1);
				scale.add(ft);
			}
			if(outChannels() > 1) {
				shape.add((long)outChannels());
				chunks.add(1);
				scale.add(1.0);
			}
			if(nz > 1) {
				shape.add((long)nz);
				chunks.add(1);
				scale.add(pd);
			}
			shape.add((long)h);
			shape.add((long)w);
			chunks.add(Math.min(chunk, h));
			chunks.add(Math.min(chunk, w));
			scale.add(ph * (1 << l));
			scale.add(pw * (1 << l));
			var b = dev.zarr.zarrjava.v3.Array.metadataBuilder().withDataType(type).withCodecs(c -> c.withZstd(3)).withFillValue(0)
					.withShape(shape.stream().mapToLong(Long::longValue).toArray()).withChunkShape(chunks.stream().mapToInt(Integer::intValue).toArray())
					.withDimensionNames(names.toArray(new String[0]));
			List<CoordinateTransformation> t = List.of(new ScaleCoordinateTransformation(scale, null));
			image.createScaleLevel(String.valueOf(l), b.build(), t);
		}
		for(int l = 0; l < this.levels; l++)
			arrays[l] = image.openScaleLevel(l);
	}

	/** The number of levels down to about the chunk size (at least 1). */
	public static int autoLevels(int width, int height, int chunk) {

		int levels = 1;
		while(Math.max(width >> levels, height >> levels) >= chunk / 2 && (width >> levels) > 0 && (height >> levels) > 0)
			levels++;
		return levels;
	}

	/** The channels written: those of the image, three per channel for RGB. */
	public int outChannels() {

		return bits == 24 ? 3 * nc : nc;
	}

	public int getLevels() {

		return levels;
	}

	/* The position of a plane region in the array of a level */
	private long[] offset(int t, int oc, int z, long y, long x) {

		List<Long> o = new ArrayList<>();
		if(nt > 1)
			o.add((long)t);
		if(outChannels() > 1)
			o.add((long)oc);
		if(nz > 1)
			o.add((long)z);
		o.add(y);
		o.add(x);
		return o.stream().mapToLong(Long::longValue).toArray();
	}

	private int[] shape(int h, int w) {

		int lead = (nt > 1 ? 1 : 0) + (outChannels() > 1 ? 1 : 0) + (nz > 1 ? 1 : 0);
		int[] s = new int[lead + 2];
		java.util.Arrays.fill(s, 1);
		s[lead] = h;
		s[lead + 1] = w;
		return s;
	}

	/**
	 * Writes a block of a plane of level 0: the pixels of ip at (x, y). c is the channel of the
	 * image (RGB: its three channels are written).
	 */
	public void writeBlock(int t, int c, int z, int x, int y, ImageProcessor ip) throws Exception {

		int w = ip.getWidth(), h = ip.getHeight();
		if(bits == 24) {
			int[] rgb = (int[])ip.getPixels();
			for(int k = 0; k < 3; k++) {
				byte[] ch = new byte[w * h];
				int shift = 16 - 8 * k;
				for(int i = 0; i < ch.length; i++)
					ch[i] = (byte)(rgb[i] >> shift);
				arrays[0].write(offset(t, 3 * c + k, z, y, x), ucar.ma2.Array.factory(DataType.UBYTE, shape(h, w), ch), false);
			}
			return;
		}
		Object pixels = ip.getPixels();
		DataType type = bits == 8 ? DataType.UBYTE : bits == 16 ? (signed16 ? DataType.SHORT : DataType.USHORT) : bits == 64 ? DataType.DOUBLE : DataType.FLOAT;
		if(signed16) { // ImageJ stores signed 16-bit as unsigned + 32768
			short[] s = (short[])pixels, d = new short[s.length];
			for(int i = 0; i < s.length; i++)
				d[i] = (short)((s[i] & 0xffff) - 32768);
			pixels = d;
		}
		if(bits == 32 && !(pixels instanceof float[]))
			pixels = ip.convertToFloatProcessor().getPixels();
		if(bits == 64 && !(pixels instanceof double[])) {
			double[] d = new double[w * h];
			for(int i = 0; i < d.length; i++)
				d[i] = ip.getf(i);
			pixels = d;
		}
		arrays[0].write(offset(t, c, z, y, x), ucar.ma2.Array.factory(type, shape(h, w), pixels), false);
	}

	/** Builds the coarser levels, each the 2 x 2 mean of the level below (in parallel bands of rows). */
	public void buildLevels(ExecutorService pool, Runnable progress) throws Exception {

		for(int l = 1; l < levels; l++) {
			Array src = arrays[l - 1], dst = arrays[l];
			int sw = Math.max(1, width >> (l - 1)), sh = Math.max(1, height >> (l - 1));
			int w = Math.max(1, width >> l), h = Math.max(1, height >> l);
			List<Future<?>> tasks = new ArrayList<>();
			for(int t = 0; t < nt; t++)
				for(int c = 0; c < outChannels(); c++)
					for(int z = 0; z < nz; z++)
						for(int y0 = 0; y0 < h; y0 += chunk) {
							int tt = t, cc = c, zz = z, yy = y0;
							tasks.add(pool.submit(() -> {
								downsampleBand(src, dst, tt, cc, zz, yy, Math.min(chunk, h - yy), w, sw, sh);
								return null;
							}));
						}
			for(Future<?> f : tasks)
				f.get();
			if(progress != null)
				progress.run();
		}
	}

	private void downsampleBand(Array src, Array dst, int t, int c, int z, int yy, int bh, int w, int sw, int sh) throws Exception {

		int sy = 2 * yy, rows = Math.min(2 * bh, sh - sy);
		long[] off = offset(t, c, z, sy, 0);
		int[] shp = shape(rows, sw);
		long[] lshp = new long[shp.length];
		for(int i = 0; i < shp.length; i++)
			lshp[i] = shp[i];
		double[] in = (double[])src.read(off, lshp).get1DJavaArray(DataType.DOUBLE);
		boolean unsigned = bits != 32 && bits != 64 && !signed16;
		if(unsigned)
			for(int i = 0; i < in.length; i++)
				if(in[i] < 0)
					in[i] += bits == 16 ? 65536 : 256;
		int n = w * bh;
		Object o = bits == 8 || bits == 24 ? new byte[n] : bits == 16 ? new short[n] : bits == 64 ? new double[n] : new float[n];
		for(int y = 0; y < bh; y++) {
			int r0 = Math.min(2 * y, rows - 1) * sw, r1 = Math.min(2 * y + 1, rows - 1) * sw;
			for(int x = 0; x < w; x++) {
				int x0 = Math.min(2 * x, sw - 1), x1 = Math.min(2 * x + 1, sw - 1);
				double v = (in[r0 + x0] + in[r0 + x1] + in[r1 + x0] + in[r1 + x1]) / 4;
				int k = y * w + x;
				if(o instanceof byte[] b)
					b[k] = (byte)Math.round(v);
				else if(o instanceof short[] s)
					s[k] = (short)Math.round(v);
				else if(o instanceof double[] d)
					d[k] = v;
				else
					((float[])o)[k] = (float)v;
			}
		}
		DataType type = bits == 8 || bits == 24 ? DataType.UBYTE : bits == 16 ? (signed16 ? DataType.SHORT : DataType.USHORT) : bits == 64 ? DataType.DOUBLE : DataType.FLOAT;
		dst.write(offset(t, c, z, yy, 0), ucar.ma2.Array.factory(type, shape(bh, w), o), false);
	}

	/** The min and max of a written channel in the coarsest level (all t and z). */
	public double[] coarseRange(int oc) throws Exception {

		Array a = arrays[levels - 1];
		int w = Math.max(1, width >> (levels - 1)), h = Math.max(1, height >> (levels - 1));
		double min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
		for(int t = 0; t < nt; t++)
			for(int z = 0; z < nz; z++) {
				int[] shp = shape(h, w);
				long[] lshp = new long[shp.length];
				for(int i = 0; i < shp.length; i++)
					lshp[i] = shp[i];
				double[] v = (double[])a.read(offset(t, oc, z, 0, 0), lshp).get1DJavaArray(DataType.DOUBLE);
				for(double d : v) {
					if(bits != 32 && bits != 64 && !signed16 && d < 0)
						d += bits == 16 ? 65536 : 256;
					min = Math.min(min, d);
					max = Math.max(max, d);
				}
			}
		return new double[]{min, max};
	}

	/** The metadata of a written channel: label, color (RRGGBB) and display range (as written). */
	public static Map<String, Object> channel(String label, String color, double min, double max) {

		Map<String, Object> ch = new LinkedHashMap<>();
		ch.put("active", true);
		ch.put("coefficient", 1.0);
		ch.put("color", color);
		ch.put("family", "linear");
		ch.put("inverted", false);
		ch.put("label", label);
		ch.put("window", Map.of("min", min, "max", max, "start", min, "end", max));
		return ch;
	}

	/** Writes the channel metadata (attributes.ome.omero of zarr.json; zarr-java writes none for 0.5) and the name. */
	public void writeChannels(List<Map<String, Object>> channels, String name) throws Exception {

		Path json = out.resolve("zarr.json");
		com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
		com.fasterxml.jackson.databind.node.ObjectNode root = (com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(json.toFile());
		com.fasterxml.jackson.databind.node.ObjectNode ome = (com.fasterxml.jackson.databind.node.ObjectNode)root.with("attributes").with("ome");
		Map<String, Object> omero = new LinkedHashMap<>();
		if(name != null)
			omero.put("name", name);
		omero.put("channels", channels);
		ome.set("omero", mapper.valueToTree(omero));
		if(name != null && ome.get("multiscales") instanceof com.fasterxml.jackson.databind.node.ArrayNode ms && ms.size() > 0
				&& ms.get(0) instanceof com.fasterxml.jackson.databind.node.ObjectNode m0)
			m0.put("name", name);
		mapper.writerWithDefaultPrettyPrinter().writeValue(json.toFile(), root);
	}

	static String omeUnit(String unit) {

		if(unit == null)
			return null;
		switch(unit) {
			case "µm":
			case "um":
			case "micron":
			case "microns":
			case "micrometer":
				return "micrometer";
			case "nm":
			case "nanometer":
				return "nanometer";
			case "mm":
			case "millimeter":
				return "millimeter";
			case "cm":
			case "centimeter":
				return "centimeter";
			case "m":
			case "meter":
				return "meter";
			case "inch":
			case "inches":
				return "inch";
			default:
				return null;
		}
	}

	static String timeUnit(String unit) {

		if(unit == null)
			return null;
		switch(unit) {
			case "s":
			case "sec":
			case "second":
			case "seconds":
				return "second";
			case "ms":
			case "msec":
				return "millisecond";
			case "min":
			case "minute":
			case "minutes":
				return "minute";
			case "h":
			case "hr":
			case "hour":
			case "hours":
				return "hour";
			default:
				return null;
		}
	}
}
