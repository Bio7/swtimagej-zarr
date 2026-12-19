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

import java.util.Arrays;

import ij.IJ;
import ij.ImageListener;
import ij.ImagePlus;
import ij.Prefs;
import ij.gui.GenericDialog;
import ij.measure.Calibration;
import ij.plugin.PlugIn;
import ij.process.ImageProcessor;
import zarrswt.PyramidView;

/**
 * File > Import > Large FITS (local or URL): opens a FITS image of any size as a pyramid image
 * (see FitsPyramid): a coarser level in memory, with the pyramid view for the finer levels. A
 * URL is read with HTTP range requests (only the rows needed).
 * <p>
 * Macro: {@code call("fitsswt.Fits_Pyramid_Reader.open", "/path/or/url.fits", "auto", "true");}
 */
public class Fits_Pyramid_Reader implements PlugIn {

	private static final String PREF = "fitsswt.";

	@Override
	public void run(String arg) {

		String location = arg != null && !arg.isEmpty() ? arg : null;
		String macro = ij.Macro.getOptions();
		if(location == null && macro != null)
			location = ij.Macro.getValue(macro, "open", null);
		if(location == null) {
			GenericDialog gd = new GenericDialog("Large FITS");
			gd.addFileField("File or URL:", Prefs.get(PREF + "last", ""), 50);
			gd.addMessage("A local FITS file or an http(s) URL (read with range requests: only the rows needed).");
			gd.showDialog();
			if(gd.wasCanceled())
				return;
			location = gd.getNextString().trim();
			if(location.isEmpty())
				return;
			Prefs.set(PREF + "last", location);
		}
		FitsPyramid fits;
		try {
			IJ.showStatus("Reading the FITS header: " + location);
			fits = FitsPyramid.open(location);
		} catch(Throwable e) {
			IJ.error("Large FITS", "Can't open\n" + location + "\n \n" + e.getMessage());
			return;
		}
		int level;
		boolean pyramid;
		if(macro != null) {
			String l = ij.Macro.getValue(macro, "level", "auto");
			level = "auto".equals(l) ? suggested(fits) : (int)ij.util.Tools.parseDouble(l, 0);
			pyramid = macro.contains("pyramid");
			fits.set64Bit(macro.contains("64-bit"));
		} else {
			String[] labels = new String[fits.getLevelCount()];
			for(int i = 0; i < labels.length; i++)
				labels[i] = fits.describeLevel(i) + " " + megabytes(fits, i);
			GenericDialog gd = new GenericDialog("Large FITS");
			gd.addMessage(fits.getSource().getName() + "\nBITPIX " + fits.getBitpix() + ", " + fits.getWidth(0) + " x " + fits.getHeight(0)
					+ (fits.getPlaneCount() > 1 ? ", " + fits.getPlaneCount() + " planes (the first is read)" : "")
					+ (fits.getSource().isRemote() ? "\nRemote: a coarse level reads less (every n-th row)." : ""));
			gd.addChoice("Level:", labels, labels[suggested(fits)]);
			gd.addCheckbox("Pyramid view (finer levels when zoomed in)", Prefs.get(PREF + "pyramid", true));
			if(fits.has64BitData())
				gd.addCheckbox(zarrswt.Zarr_Reader.BITS64_LABEL, Prefs.get(PREF + "64bit", false));
			gd.showDialog();
			if(gd.wasCanceled()) {
				fits.close();
				return;
			}
			level = gd.getNextChoiceIndex();
			pyramid = gd.getNextBoolean();
			Prefs.set(PREF + "pyramid", pyramid);
			boolean bits64 = false;
			if(fits.has64BitData()) {
				bits64 = gd.getNextBoolean();
				Prefs.set(PREF + "64bit", bits64);
			}
			fits.set64Bit(bits64);
			if(ij.plugin.frame.Recorder.record) {
				ij.plugin.frame.Recorder.setCommand(null);
				ij.plugin.frame.Recorder.recordString("call(\"fitsswt.Fits_Pyramid_Reader.open\", \"" + location.replace("\\", "/") + "\", \"" + level + "\", \"" + pyramid + "\""
						+ (bits64 ? ", \"64-bit\"" : "") + ");\n");
			}
		}
		try {
			ImagePlus imp = open(fits, Math.max(0, Math.min(fits.getLevelCount() - 1, level)), pyramid);
			if(imp != null)
				imp.show();
		} catch(java.util.concurrent.CancellationException e) {
			fits.close();
		} catch(Throwable e) {
			fits.close();
			IJ.error("Large FITS", "Can't read\n" + location + "\n \n" + e);
		}
	}

	/* Local: at most 16 times smaller than level 0; remote: the coarsest level that is at least 512 pixels wide */
	private static int suggested(FitsPyramid fits) {

		if(!fits.getSource().isRemote())
			return PyramidView.suggestOverview(fits, 16);
		return fits.getLevelCount() - 1;
	}

	private static long readBytes(FitsPyramid fits, int level) {

		long row = (long)fits.getWidth(0) * Math.abs(fits.getBitpix()) / 8;
		return fits.getSource().getReadBytes(fits.getHeight(level), row, row << level);
	}

	/* The bytes read for a level (all rows of the level, each from its first to its last column) */
	private static String megabytes(FitsPyramid fits, int level) {

		double b = readBytes(fits, level);
		return b > 1e9 ? String.format(java.util.Locale.ROOT, "(reads %.1f GB)", b / 1e9) : String.format(java.util.Locale.ROOT, "(reads %.0f MB)", b / 1e6);
	}

	/** For macros: opens and shows a level (a number or "auto"), pyramid "true" or "false". Returns the title or an error. */
	public static String open(String location, String level, String pyramid) {

		return open(location, level, pyramid, "");
	}

	/**
	 * For macros: as open(location, level, pyramid); bits64 "64-bit" (or "true"): BITPIX -64,
	 * 32 and 64 as exact 64-bit (double) pixels instead of 32-bit float.
	 */
	public static String open(String location, String level, String pyramid, String bits64) {

		try {
			FitsPyramid fits = FitsPyramid.open(location);
			fits.set64Bit("64-bit".equalsIgnoreCase(bits64) || "true".equalsIgnoreCase(bits64));
			int l = "auto".equals(level) ? suggested(fits) : Math.max(0, Math.min(fits.getLevelCount() - 1, (int)ij.util.Tools.parseDouble(level, 0)));
			ImagePlus imp = open(fits, l, Boolean.parseBoolean(pyramid));
			if(imp == null) {
				fits.close();
				return "";
			}
			imp.show();
			return imp.getTitle();
		} catch(Throwable e) {
			IJ.log("Large FITS: " + location + ": " + e);
			return "Error: " + e;
		}
	}

	/** A level of the FITS image as an image (with the pyramid view if pyramid and level > 0); not shown. */
	public static ImagePlus open(FitsPyramid fits, int level, boolean pyramid) throws Exception {

		int w = fits.getWidth(level), h = fits.getHeight(level);
		long bytes = (long)w * h * (fits.getBitDepth() / 8);
		if(bytes > IJ.maxMemory() - IJ.currentMemory() || (long)w * h > Integer.MAX_VALUE - 64) {
			IJ.error("Large FITS", "Level " + level + " (" + w + " x " + h + ") is too large for the memory:\nchoose a coarser level (with the pyramid view).");
			return null;
		}
		long t0 = System.currentTimeMillis();
		ImageProcessor ip = ReadProgress.run("Large FITS", "Reading level " + level + " (" + w + " x " + h + ")", fits.getSource(),
				readBytes(fits, level), () -> PyramidView.readLevel(fits, level, 0, 0, 0));
		IJ.showStatus("Level " + level + " read in " + (System.currentTimeMillis() - t0) + " ms");
		boolean pyr = pyramid && level > 0;
		String title = fits.getSource().getName() + (pyr ? " (pyramid)" : level > 0 ? " (level " + level + ")" : "");
		ImagePlus imp = new ImagePlus(title, ip);
		Calibration cal = imp.getCalibration();
		if(fits.isSigned16())
			cal.setSigned16BitCalibration();
		double[] size = fits.getPixelSizeArcsec();
		if(size != null) {
			double f = 1 << level, fy = 1 << level; // every 2^k-th pixel
			cal.pixelWidth = size[0] * f;
			cal.pixelHeight = size[1] * fy;
			cal.setUnit("arcsec");
		}
		String bunit = fits.getKey("BUNIT");
		if(bunit != null && !bunit.isEmpty() && fits.getBitDepth() >= 32)
			cal.setValueUnit(bunit);
		if(fits.getBitDepth() >= 32)
			robustDisplayRange(imp);
		else
			imp.resetDisplayRange();
		imp.setProperty("Info", "Large FITS: " + fits.getSource().getLocation() + "\nOpened level: " + level + " (every " + (1 << level)
				+ ". row and column)\n\n" + fits.getHeader());
		PyramidView view = null;
		if(pyr) {
			view = PyramidView.create(fits, level, imp);
			imp.setViewportProvider(view);
		}
		PyramidView v = view;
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
					if(v != null)
						v.close();
					fits.close();
				}
			}
		});
		return imp;
	}

	/*
	 * Astronomical images: a few bright stars would make the rest black. The display range is set
	 * from the 0.5 and 99.5 percentiles of the finite values (the data are not changed).
	 */
	private static void robustDisplayRange(ImagePlus imp) {

		Object pixels = imp.getProcessor().getPixels();
		int length = java.lang.reflect.Array.getLength(pixels);
		int step = Math.max(1, length / 2_000_000);
		double[] s = new double[length / step + 1];
		int n = 0;
		for(int i = 0; i < length; i += step) {
			double v = pixels instanceof double[] d ? d[i] : ((float[])pixels)[i];
			if(Double.isFinite(v))
				s[n++] = v;
		}
		if(n < 2) {
			imp.resetDisplayRange();
			return;
		}
		Arrays.sort(s, 0, n);
		double lo = s[(int)(n * 0.005)], hi = s[Math.min(n - 1, (int)(n * 0.995))];
		if(hi > lo)
			imp.setDisplayRange(lo, hi);
		else
			imp.resetDisplayRange();
	}
}
