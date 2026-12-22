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

import java.awt.Color;
import java.io.File;
import java.util.List;
import java.util.Locale;

import asdfswt.AsdfFile;
import asdfswt.AsdfPyramid;
import fitsswt.FitsPyramid;
import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.io.Opener;
import ij.process.ImageProcessor;
import ij.process.LUT;
import tiffswt.TiffPyramid;

/**
 * Previews of the formats of this plugin for file browsers (e.g. a thumbnail view): which
 * files the plugin reads, a small image of a file (read from the coarsest level that is
 * large enough) and the command that opens it. Called by reflection, so the API only
 * uses strings, files and ImageJ classes.
 * <ul>
 * <li>Zarr and OME-Zarr: a folder with Zarr metadata (.zarr), a .zarr.zip file</li>
 * <li>Slides and tiled or pyramidal TIFFs: SVS, NDPI, BigTIFF, tiled TIFF</li>
 * <li>FITS (.fits, .fit, .fts) and ASDF (.asdf)</li>
 * <li>JPEGs with more than 64 megapixels (.jpg, .jpeg)</li>
 * </ul>
 */
public final class Preview {

	/** The suffixes of the files (and folders) the plugin can read (lower case, with the dot). */
	private static final String[] SUFFIXES = { ".zarr", ".zarr.zip", ".svs", ".ndpi", ".tif", ".tiff", ".btf", ".tf8", ".fits", ".fit", ".fts",
			".asdf", ".jpg", ".jpeg" };

	/* A JPEG with more pixels is read by this plugin (ImageJ cannot open it, or it needs too much memory) */
	private static final long LARGE_JPEG = 64L << 20;

	/* A larger level is reduced tile by tile (it is not read as a whole) */
	private static final long MAX_PIXELS = 16L << 20;

	private Preview() {
	}

	/** The suffixes of files and folders which may be readable (see {@link #accepts(String)}). */
	public static String[] suffixes() {

		return SUFFIXES.clone();
	}

	/** True if the plugin reads the file or folder (a TIFF only if it is a slide or tiled). */
	public static boolean accepts(String path) {

		return reader(path) != null;
	}

	/**
	 * The plugin which opens the file or folder (its run(path) shows the dialog of the
	 * levels), or null if this plugin doesn't read it.
	 */
	public static String reader(String path) {

		File f = new File(path);
		String lower = f.getName().toLowerCase(Locale.ROOT);
		if(f.isDirectory())
			return isZarrFolder(f) ? "zarrswt.Zarr_Reader" : null;
		if(lower.endsWith(".zarr.zip"))
			return "zarrswt.Zarr_Reader";
		if(lower.endsWith(".svs") || lower.endsWith(".ndpi"))
			return "tiffswt.Tiff_Pyramid_Reader";
		if(lower.endsWith(".tif") || lower.endsWith(".tiff") || lower.endsWith(".btf") || lower.endsWith(".tf8"))
			return isSlide(path) ? "tiffswt.Tiff_Pyramid_Reader" : null;
		if(lower.endsWith(".fits") || lower.endsWith(".fit") || lower.endsWith(".fts"))
			return "fitsswt.Fits_Pyramid_Reader";
		if(lower.endsWith(".asdf"))
			return "asdfswt.Asdf_Pyramid_Reader";
		if(lower.endsWith(".jpg") || lower.endsWith(".jpeg"))
			return isLargeJpeg(f) ? "jpegswt.Jpeg_Pyramid_Reader" : null;
		return null;
	}

	/*
	 * A JPEG with more than 64 megapixels (the frame header is read; ImageJ cannot open a
	 * JPEG with 2^31 or more pixels and needs 4 bytes for each RGB pixel)
	 */
	private static boolean isLargeJpeg(File f) {

		try(java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(f), 1 << 16))) {
			if(in.readUnsignedShort() != 0xFFD8)
				return false;
			for(int n = 0; n < 1000; n++) {
				int marker = in.readUnsignedShort();
				while((marker & 0xFF) == 0xFF)
					marker = (marker << 8 | in.readUnsignedByte()) & 0xFFFF;
				if(marker < 0xFF00)
					return false;
				int len = in.readUnsignedShort();
				/* SOF0 to SOF15, without DHT, JPG and DAC */
				if(marker >= 0xFFC0 && marker <= 0xFFCF && marker != 0xFFC4 && marker != 0xFFC8 && marker != 0xFFCC) {
					in.readUnsignedByte();
					long h = in.readUnsignedShort(), w = in.readUnsignedShort();
					return w * h > LARGE_JPEG;
				}
				if(marker == 0xFFDA)
					return false;
				in.skipNBytes(len - 2);
			}
		} catch(java.io.IOException e) {
			return false;
		}
		return false;
	}

	/* A slide, BigTIFF or tiled TIFF (the test of ImageJ's Opener; false with an older ImageJ) */
	private static boolean isSlide(String path) {

		try {
			return Opener.isSlide(path);
		} catch(LinkageError e) {
			return false;
		}
	}

	/* A Zarr v2 or v3 folder (an OME-Zarr image, a group or an array) */
	private static boolean isZarrFolder(File f) {

		for(String m : new String[] { "zarr.json", ".zattrs", ".zgroup", ".zarray" })
			if(new File(f, m).isFile())
				return true;
		return false;
	}

	/** Opens the file or folder with its reader (the dialog of the levels). */
	public static void open(String path) {

		String reader = reader(path);
		if(reader == null) {
			IJ.error("Preview", "The file is not supported:\n" + path);
			return;
		}
		IJ.runPlugIn(reader, path);
	}

	/**
	 * A small image of the file (not shown): the coarsest level whose width or height is at
	 * least size, the middle z plane, the first time point; the channels of an OME-Zarr image
	 * as a composite with their colors. The property "Info" describes the file.
	 */
	public static ImagePlus thumbnail(String path, int size) throws Exception {

		String reader = reader(path);
		if(reader == null)
			throw new IllegalArgumentException("Not supported: " + path);
		TiledPyramid p = null;
		try {
			String format;
			boolean signed16;
			ZarrImage zarr = null;
			switch(reader) {
				case "zarrswt.Zarr_Reader" -> {
					zarr = ZarrImage.open(path);
					p = zarr;
					format = zarr.isOme() ? "OME-Zarr" : "Zarr array";
					signed16 = zarr.isSigned16();
				}
				case "tiffswt.Tiff_Pyramid_Reader" -> {
					TiffPyramid t = TiffPyramid.open(path);
					p = t;
					format = t.isBigTiff() ? "BigTIFF" : "TIFF";
					signed16 = t.isSigned16();
				}
				case "fitsswt.Fits_Pyramid_Reader" -> {
					FitsPyramid fits = FitsPyramid.open(path);
					p = fits;
					format = "FITS";
					signed16 = fits.isSigned16();
				}
				case "jpegswt.Jpeg_Pyramid_Reader" -> {
					return jpegThumbnail(path, size);
				}
				default -> {
					AsdfFile file = AsdfFile.open(path);
					AsdfFile.Array array = file.getImages().isEmpty() ? null : file.getImage("auto");
					if(array == null) {
						file.close();
						throw new java.io.IOException("The ASDF file has no image");
					}
					AsdfPyramid a = new AsdfPyramid(file, array);
					p = a;
					format = "ASDF";
					signed16 = a.isSigned16();
				}
			}
			int level = level(p, size);
			int w = p.getWidth(level), h = p.getHeight(level);
			boolean reduce = (long)w * h > MAX_PIXELS;
			int z = p.getDepth(level) / 2;
			int nc = zarr != null ? zarr.getLevel(level).size(ZarrImage.C) : 1;
			String name = new File(path).getName();
			ImagePlus imp;
			if(nc > 1 && nc <= 7 && p.getBitDepth() != 24)
				imp = channels(zarr, level, z, nc, name, reduce, size);
			else {
				ImageProcessor ip = reduce ? reduced(p, level, 0, z, size) : PyramidView.readLevel(p, level, 0, 0, z);
				imp = new ImagePlus(name, ip);
				if(signed16)
					imp.getCalibration().setSigned16BitCalibration();
				if(zarr != null && !zarr.getChannels().isEmpty() && range(zarr.getChannels().get(0)))
					imp.setDisplayRange(zarr.getChannels().get(0).start + (signed16 ? 32768 : 0), zarr.getChannels().get(0).end + (signed16 ? 32768 : 0));
				else if(p.getBitDepth() != 24)
					stretch(imp.getProcessor());
			}
			imp.setProperty("Info", info(p, format, level, z, nc));
			return imp;
		} finally {
			if(p != null)
				p.close();
		}
	}

	/*
	 * A large JPEG: the means of its 8 x 8 blocks (one pass without the IDCT, a few seconds for
	 * gigapixels), reduced to at least size pixels
	 */
	private static ImagePlus jpegThumbnail(String path, int size) throws Exception {

		try(fitsswt.FitsSource src = fitsswt.FitsSource.open(path)) {
			jpegswt.JpegDecoder jpeg = jpegswt.JpegDecoder.read(src);
			Object px = jpeg.decodeDc();
			int w = (jpeg.getWidth() + 7) / 8, h = (jpeg.getHeight() + 7) / 8;
			ImageProcessor ip = px instanceof int[] rgb ? new ij.process.ColorProcessor(w, h, rgb) : new ij.process.ByteProcessor(w, h, (byte[])px);
			double f = (double)size / Math.max(w, h);
			if(f < 1) {
				ip.setInterpolationMethod(ImageProcessor.BILINEAR);
				ip = ip.resize(Math.max(1, (int)Math.round(w * f)), Math.max(1, (int)Math.round(h * f)), true);
			}
			ImagePlus imp = new ImagePlus(new File(path).getName(), ip);
			imp.setProperty("Info", jpeg.describe() + "\nPreview: the means of the 8 x 8 blocks");
			return imp;
		}
	}

	/*
	 * A level which is too large to be read as a whole (e.g. a slide whose smallest stored level
	 * has 16000 x 12000 pixels): the means of blocks of pixels, accumulated tile by tile (in
	 * parallel), at least size pixels wide or high. RGB as RGB, other data as 32-bit.
	 */
	private static ImageProcessor reduced(TiledPyramid p, int level, int c, int z, int size) throws Exception {

		int w = p.getWidth(level), h = p.getHeight(level);
		int f = Math.max(1, Math.max(w, h) / Math.max(1, size));
		int ow = (w + f - 1) / f, oh = (h + f - 1) / f;
		boolean rgb = p.getBitDepth() == 24;
		int bands = rgb ? 3 : 1;
		double[][] sum = new double[bands][ow * oh];
		int[] count = new int[ow * oh];
		int tw = p.getTileWidth(level), th = p.getTileHeight(level);
		int ntx = (w + tw - 1) / tw, nty = (h + th - 1) / th;
		Exception[] error = new Exception[1];
		java.util.stream.IntStream.range(0, ntx * nty).parallel().forEach(i -> {
			try {
				Tile tile = p.readTile(level, 0, c, z, i % ntx, i / ntx);
				int x1 = Math.min(w, tile.x + tile.width), y1 = Math.min(h, tile.y + tile.height);
				/* The sums of this tile (blocks shared with other tiles are added under the lock) */
				int ox0 = tile.x / f, oy0 = tile.y / f, ox1 = (x1 - 1) / f, oy1 = (y1 - 1) / f;
				int lw = ox1 - ox0 + 1, lh = oy1 - oy0 + 1;
				double[][] ls = new double[bands][lw * lh];
				int[] lc = new int[lw * lh];
				for(int y = tile.y; y < y1; y++) {
					int row = (y - tile.y) * tile.width - tile.x, oy = (y / f - oy0) * lw;
					for(int x = tile.x; x < x1; x++) {
						int o = oy + x / f - ox0;
						if(rgb) {
							int v = ((int[])tile.pixels)[row + x];
							ls[0][o] += (v >> 16) & 0xff;
							ls[1][o] += (v >> 8) & 0xff;
							ls[2][o] += v & 0xff;
						} else
							ls[0][o] += value(tile.pixels, row + x);
						lc[o]++;
					}
				}
				synchronized(count) {
					for(int y = 0; y < lh; y++)
						for(int x = 0; x < lw; x++) {
							int o = (oy0 + y) * ow + ox0 + x, l = y * lw + x;
							for(int b = 0; b < bands; b++)
								sum[b][o] += ls[b][l];
							count[o] += lc[l];
						}
				}
			} catch(Exception e) {
				error[0] = e;
			}
		});
		if(error[0] != null)
			throw error[0];
		if(rgb) {
			int[] px = new int[ow * oh];
			for(int i = 0; i < px.length; i++) {
				int n = Math.max(1, count[i]);
				px[i] = 0xff000000 | (int)Math.round(sum[0][i] / n) << 16 | (int)Math.round(sum[1][i] / n) << 8 | (int)Math.round(sum[2][i] / n);
			}
			return new ij.process.ColorProcessor(ow, oh, px);
		}
		float[] px = new float[ow * oh];
		for(int i = 0; i < px.length; i++)
			px[i] = count[i] == 0 ? Float.NaN : (float)(sum[0][i] / count[i]);
		ij.process.FloatProcessor fp = new ij.process.FloatProcessor(ow, oh, px);
		fp.resetMinAndMax();
		return fp;
	}

	/* A value of byte[] (unsigned), short[] (unsigned), float[] or double[] pixels */
	private static double value(Object pixels, int i) {

		if(pixels instanceof byte[] b)
			return b[i] & 0xff;
		if(pixels instanceof short[] s)
			return s[i] & 0xffff;
		if(pixels instanceof float[] f)
			return f[i];
		return ((double[])pixels)[i];
	}

	/* The display range of a preview: the percentiles of the values (see range()) */
	private static void stretch(ImageProcessor ip) {

		double[] r = range(ip);
		ip.setMinAndMax(r[0], r[1]);
	}

	/*
	 * The 0.5 and 99.5 percentiles of the values (NaN and infinite values ignored): images of
	 * the sky (a dark background with a few very bright stars) would be black with the minimum
	 * and maximum.
	 */
	private static double[] range(ImageProcessor ip) {

		int n = ip.getPixelCount();
		double[] v = new double[n];
		int k = 0;
		for(int i = 0; i < n; i++) {
			double x = ip.getf(i);
			if(!Double.isNaN(x) && !Double.isInfinite(x))
				v[k++] = x;
		}
		if(k == 0)
			return new double[]{0, 1};
		java.util.Arrays.sort(v, 0, k);
		double lo = v[(int)Math.floor(0.005 * (k - 1))], hi = v[(int)Math.ceil(0.995 * (k - 1))];
		if(hi <= lo) {
			lo = v[0];
			hi = v[k - 1] > lo ? v[k - 1] : lo + 1;
		}
		return new double[]{lo, hi};
	}

	/* The coarsest level which is at least size pixels wide or high (level 0 if none) */
	private static int level(TiledPyramid p, int size) {

		for(int l = p.getLevelCount() - 1; l > 0; l--)
			if(Math.max(p.getWidth(l), p.getHeight(l)) >= size)
				return l;
		return 0;
	}

	private static boolean range(ZarrImage.Channel ch) {

		return !Double.isNaN(ch.start) && !Double.isNaN(ch.end) && ch.end > ch.start;
	}

	/* The channels of a level as a composite with the colors and display ranges of the OME metadata */
	private static ImagePlus channels(ZarrImage image, int level, int z, int nc, String name, boolean reduce, int size) throws Exception {

		ImageStack stack = null;
		for(int c = 0; c < nc; c++) {
			ImageProcessor ip = reduce ? reduced(image, level, c, z, size) : PyramidView.readLevel(image, level, 0, c, z);
			if(stack == null)
				stack = new ImageStack(ip.getWidth(), ip.getHeight());
			stack.addSlice(ip);
		}
		ImagePlus imp = new ImagePlus(name, stack);
		imp.setDimensions(nc, 1, 1);
		if(image.isSigned16())
			imp.getCalibration().setSigned16BitCalibration();
		double offset = image.isSigned16() ? 32768 : 0;
		CompositeImage ci = new CompositeImage(imp, IJ.COMPOSITE);
		List<ZarrImage.Channel> channels = image.getChannels();
		for(int c = 0; c < nc; c++) {
			ZarrImage.Channel ch = c < channels.size() ? channels.get(c) : null;
			LUT lut = ch != null && ch.color >= 0 ? LUT.createLutFromColor(new Color(ch.color)) : ci.getChannelLut(c + 1);
			if(ch != null && range(ch)) {
				lut.min = ch.start + offset;
				lut.max = ch.end + offset;
			} else {
				ImageProcessor ip = stack.getProcessor(c + 1);
				double[] r = range(ip);
				lut.min = r[0];
				lut.max = r[1];
			}
			ci.setChannelLut(lut, c + 1);
		}
		return ci;
	}

	private static String info(TiledPyramid p, String format, int level, int z, int nc) {

		StringBuilder sb = new StringBuilder("Format: ").append(format).append('\n');
		sb.append("Size: ").append(p.getWidth(0)).append(" x ").append(p.getHeight(0));
		if(p.getDepth(0) > 1)
			sb.append(" x ").append(p.getDepth(0)).append(" planes");
		if(nc > 1)
			sb.append(", ").append(nc).append(" channels");
		sb.append('\n');
		sb.append("Bit depth: ").append(p.getBitDepth() == 24 ? "RGB" : p.getBitDepth() + " bit").append('\n');
		sb.append("Resolution levels: ").append(p.getLevelCount()).append('\n');
		sb.append("Preview: level ").append(level).append(" (").append(p.getWidth(level)).append(" x ").append(p.getHeight(level)).append(')');
		if(p.getDepth(level) > 1)
			sb.append(", plane ").append(z + 1);
		sb.append('\n');
		return sb.toString();
	}
}
