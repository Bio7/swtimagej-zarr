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

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;

import fitsswt.FitsSource;
import fitsswt.ReadProgress;
import ij.IJ;
import ij.ImageListener;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Prefs;
import ij.gui.GenericDialog;
import ij.measure.Calibration;
import ij.plugin.PlugIn;
import zarrswt.PyramidView;
import zarrswt.Zarr_Reader;

/**
 * File > Import > ASDF (local or URL): opens an array of an ASDF file (astronomy, e.g. the Roman
 * Space Telescope) as an image or a stack, large ones as a pyramid image (see AsdfPyramid): a coarser
 * level in memory, with the pyramid view for the finer levels.
 * <p>
 * Macro: {@code call("asdfswt.Asdf_Pyramid_Reader.open", "/path/or/url.asdf", "auto", "auto", "true");}
 * (location; array: its path, e.g. "roman/data", its index or "auto"; level; pyramid view)
 */
public class Asdf_Pyramid_Reader implements PlugIn {

	private static final String PREF = "asdfswt.", TITLE = "ASDF";
	/* The level suggested: the finest one that has at most so many bytes */
	private static final long SUGGESTED_LOCAL = 256L << 20, SUGGESTED_REMOTE = 64L << 20;

	@Override
	public void run(String arg) {

		String location = arg != null && !arg.isEmpty() ? arg : null;
		String macro = ij.Macro.getOptions();
		if(location == null && macro != null)
			location = ij.Macro.getValue(macro, "open", null);
		if(location == null) {
			GenericDialog gd = new GenericDialog(TITLE);
			gd.addFileField("File or URL:", Prefs.get(PREF + "last", ""), 50);
			gd.addMessage("A local ASDF file or an http(s) URL (read with range requests).");
			gd.showDialog();
			if(gd.wasCanceled())
				return;
			location = gd.getNextString().trim();
			if(location.isEmpty())
				return;
			Prefs.set(PREF + "last", location);
		}
		AsdfFile file = null;
		try {
			String l0 = location;
			file = ReadProgress.run(TITLE, "Reading the list of arrays: " + name(location), () -> AsdfFile.open(l0));
			if(file.getImages().isEmpty())
				throw new java.io.IOException(noImages(file));
			AsdfFile.Array array = file.getImage(macro != null ? ij.Macro.getValue(macro, "array", "auto") : "auto");
			if(array == null)
				throw new java.io.IOException("No array \"" + ij.Macro.getValue(macro, "array", "") + "\" in the file");
			if(macro == null && file.getImages().size() > 1) {
				List<AsdfFile.Array> images = file.getImages();
				String[] labels = new String[images.size()];
				for(int i = 0; i < labels.length; i++)
					labels[i] = images.get(i).toString();
				GenericDialog gd = new GenericDialog(TITLE);
				gd.addMessage(file.getSource().getName() + ": " + labels.length + " arrays");
				gd.addChoice("Array:", labels, labels[images.indexOf(array)]);
				gd.showDialog();
				if(gd.wasCanceled()) {
					file.close();
					return;
				}
				array = images.get(gd.getNextChoiceIndex());
			}
			AsdfPyramid p = new AsdfPyramid(file, array);
			int level = suggested(p);
			boolean pyramid;
			if(macro != null) {
				String l = ij.Macro.getValue(macro, "level", "auto");
				level = "auto".equals(l) ? level : (int)ij.util.Tools.parseDouble(l, 0);
				pyramid = macro.contains("pyramid");
				p.set64Bit(macro.contains("64-bit"));
			} else {
				String[] labels = new String[p.getLevelCount()];
				for(int i = 0; i < labels.length; i++)
					labels[i] = p.describeLevel(i) + " " + (file.getSource().isRemote() ? megabytes(p.getReadBytes(i)).replace("(", "(reads ") : megabytes(bytes(p, i)));
				GenericDialog gd = new GenericDialog(TITLE);
				gd.addMessage(file.getSource().getName() + "\n" + array);
				gd.addChoice("Level:", labels, labels[level]);
				gd.addCheckbox("Pyramid view (finer levels when zoomed in)", Prefs.get(PREF + "pyramid", true));
				if(p.has64BitData())
					gd.addCheckbox(Zarr_Reader.BITS64_LABEL, Prefs.get(PREF + "64bit", false));
				gd.showDialog();
				if(gd.wasCanceled()) {
					p.close();
					return;
				}
				level = gd.getNextChoiceIndex();
				pyramid = gd.getNextBoolean();
				Prefs.set(PREF + "pyramid", pyramid);
				boolean bits64 = p.has64BitData() && gd.getNextBoolean();
				if(p.has64BitData())
					Prefs.set(PREF + "64bit", bits64);
				p.set64Bit(bits64);
				if(ij.plugin.frame.Recorder.record) {
					ij.plugin.frame.Recorder.setCommand(null);
					ij.plugin.frame.Recorder.recordString("call(\"asdfswt.Asdf_Pyramid_Reader.open\", \"" + location.replace("\\", "/") + "\", \"" + array.path + "\", \"" + level
							+ "\", \"" + pyramid + "\"" + (bits64 ? ", \"64-bit\"" : "") + ");\n");
				}
			}
			ImagePlus imp = open(p, Math.max(0, Math.min(p.getLevelCount() - 1, level)), pyramid);
			if(imp != null)
				imp.show();
			else
				p.close();
		} catch(CancellationException e) {
			if(file != null)
				file.close();
		} catch(Throwable e) {
			if(file != null)
				file.close();
			IJ.showStatus("");
			IJ.error(TITLE, "Can't open\n" + location + "\n \n" + (e instanceof NoClassDefFoundError ? "a library is missing (" + e.getMessage() + ")" : e.getMessage() != null ? e.getMessage() : e));
		}
	}

	private static String name(String location) {

		return location.substring(Math.max(location.lastIndexOf('/'), location.lastIndexOf('\\')) + 1);
	}

	private static String noImages(AsdfFile file) {

		StringBuilder s = new StringBuilder("No image in the ASDF file (an array with rows and columns).");
		List<String> skipped = file.getSkipped();
		for(int i = 0; i < Math.min(8, skipped.size()); i++)
			s.append("\n").append(skipped.get(i));
		return s.toString();
	}

	private static long bytes(AsdfPyramid p, int level) {

		return (long)p.getWidth(level) * p.getHeight(level) * p.getDepth(level) * (p.getBitDepth() / 8);
	}

	private static int suggested(AsdfPyramid p) {

		long max = p.getFile().getSource().isRemote() ? SUGGESTED_REMOTE : SUGGESTED_LOCAL;
		for(int l = 0; l < p.getLevelCount(); l++)
			if(bytes(p, l) <= max)
				return l;
		return p.getLevelCount() - 1;
	}

	private static String megabytes(long b) {

		return b > 1e9 ? String.format(Locale.ROOT, "(%.1f GB)", b / 1e9) : String.format(Locale.ROOT, "(%.1f MB)", b / 1e6);
	}

	/** For macros: opens and shows an array at a level (a number or "auto"). Returns the title or an error. */
	public static String open(String location, String array, String level, String pyramid) {

		return open(location, array, level, pyramid, "");
	}

	/** For macros: as above; bits64 "64-bit" (or "true"): the 32-bit integers and the 64-bit types as exact 64-bit pixels. */
	public static String open(String location, String array, String level, String pyramid, String bits64) {

		AsdfFile file = null;
		try {
			file = AsdfFile.open(location);
			AsdfFile.Array a = file.getImage(array);
			if(a == null)
				throw new java.io.IOException(file.getImages().isEmpty() ? noImages(file) : "No array \"" + array + "\" in the file");
			AsdfPyramid p = new AsdfPyramid(file, a);
			p.set64Bit("64-bit".equalsIgnoreCase(bits64) || "true".equalsIgnoreCase(bits64));
			int l = "auto".equals(level) ? suggested(p) : Math.max(0, Math.min(p.getLevelCount() - 1, (int)ij.util.Tools.parseDouble(level, 0)));
			ImagePlus imp = open(p, l, Boolean.parseBoolean(pyramid));
			if(imp == null) {
				p.close();
				return "";
			}
			imp.show();
			return imp.getTitle();
		} catch(Throwable e) {
			if(file != null)
				file.close();
			IJ.log("ASDF: " + location + ": " + e);
			return "Error: " + e;
		}
	}

	/** The arrays of a file that can be opened as images, one per line (for macros). */
	public static String list(String location) {

		try(AsdfFile f = AsdfFile.open(location)) {
			StringBuilder s = new StringBuilder();
			for(AsdfFile.Array a : f.getImages())
				s.append(a).append('\n');
			return s.toString();
		} catch(Throwable e) {
			return "Error: " + e;
		}
	}

	/** A level of the array as an image or a stack (with the pyramid view if pyramid and level > 0); not shown. */
	public static ImagePlus open(AsdfPyramid p, int level, boolean pyramid) throws Exception {

		int w = p.getWidth(level), h = p.getHeight(level), n = p.getDepth(level);
		if(bytes(p, level) > IJ.maxMemory() - IJ.currentMemory() || (long)w * h > Integer.MAX_VALUE - 64) {
			IJ.error(TITLE, "Level " + level + " (" + w + " x " + h + (n > 1 ? " x " + n : "") + ") is too large for the memory:\nchoose a coarser level (with the pyramid view).");
			return null;
		}
		FitsSource src = p.getFile().getSource();
		AsdfFile.Array array = p.getArray();
		long t0 = System.currentTimeMillis();
		ImageStack stack = ReadProgress.run(TITLE, "Reading " + array.path + ", level " + level + " (" + w + " x " + h + (n > 1 ? " x " + n : "") + ")", src, p.getReadBytes(level), () -> {
			ImageStack s = new ImageStack(w, h);
			for(int z = 0; z < n; z++)
				s.addSlice(null, PyramidView.readLevel(p, level, 0, 0, z));
			return s;
		});
		IJ.showStatus("Level " + level + " read in " + (System.currentTimeMillis() - t0) + " ms");
		boolean pyr = pyramid && level > 0;
		ImagePlus imp = new ImagePlus(src.getName() + " " + array.path + (pyr ? " (pyramid)" : level > 0 ? " (level " + level + ")" : ""), stack);
		Calibration cal = imp.getCalibration();
		if(p.isSigned16())
			cal.setSigned16BitCalibration();
		Double size = p.getFile().getPixelScaleArcsec();
		if(size != null) {
			cal.pixelWidth = cal.pixelHeight = size * (1 << level); // every 2^k-th pixel
			cal.setUnit("arcsec");
		}
		if(array.unit != null && p.getBitDepth() >= 32)
			cal.setValueUnit(array.unit);
		if(p.getBitDepth() >= 32)
			robustDisplayRange(imp);
		else if(array.type.equals("bool8"))
			imp.setDisplayRange(0, 1);
		else
			imp.resetDisplayRange();
		imp.setProperty("Info", "ASDF: " + src.getLocation() + "\nArray: " + array + "\nOpened level: " + level + " (every " + (1 << level) + ". row and column)\n\n"
				+ p.getFile().getTree());
		if(!pyr) {
			p.close(); // all pixels are in memory
			return imp;
		}
		p.clearCache();
		PyramidView view = PyramidView.create(p, level, imp);
		imp.setViewportProvider(view);
		ImagePlus.addImageListener(new ImageListener() {

			@Override
			public void imageOpened(ImagePlus i) {

			}

			@Override
			public void imageUpdated(ImagePlus i) {

			}

			@Override
			public void imageClosed(ImagePlus i) {

				if(i == imp) {
					ImagePlus.removeImageListener(this);
					view.close();
					p.close();
				}
			}
		});
		return imp;
	}

	/* As for FITS: the display range from the 0.5 and 99.5 percentiles of the finite values (bright stars) */
	private static void robustDisplayRange(ImagePlus imp) {

		Object pixels = imp.getProcessor().getPixels();
		int length = java.lang.reflect.Array.getLength(pixels), step = Math.max(1, length / 2_000_000), n = 0;
		double[] s = new double[length / step + 1];
		for(int i = 0; i < length; i += step) {
			double v = pixels instanceof double[] d ? d[i] : ((float[])pixels)[i];
			if(Double.isFinite(v))
				s[n++] = v;
		}
		Arrays.sort(s, 0, n);
		double lo = n > 1 ? s[(int)(n * 0.005)] : 0, hi = n > 1 ? s[Math.min(n - 1, (int)(n * 0.995))] : 0;
		if(hi > lo)
			imp.setDisplayRange(lo, hi);
		else
			imp.resetDisplayRange();
	}
}
