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

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import ij.IJ;
import ij.ImageListener;
import ij.ImagePlus;
import ij.Prefs;
import ij.gui.GenericDialog;
import ij.io.OpenDialog;
import ij.measure.Calibration;
import ij.plugin.PlugIn;
import ij.process.ImageProcessor;
import zarrswt.PyramidView;

/**
 * Opens a tiled or pyramidal TIFF (BigTIFF, OME-TIFF, Aperio SVS and other slide scanner
 * TIFFs with LZW, Deflate, PackBits or JPEG compression): a level as an image in memory,
 * with the pyramid view the finer levels are shown when zoomed in.
 * <p>
 * Macro: {@code call("tiffswt.Tiff_Pyramid_Reader.open", path, level, pyramid);} (level: a
 * number or "auto").
 */
public class Tiff_Pyramid_Reader implements PlugIn {

	private static final String PREF = "tiffswt.";

	@Override
	public void run(String arg) {

		String path = arg != null && !arg.isEmpty() ? arg : null;
		String macro = ij.Macro.getOptions();
		if(path == null && macro != null)
			path = ij.Macro.getValue(macro, "open", null);
		if(path == null) {
			OpenDialog od = new OpenDialog("Open Slide or Tiled TIFF");
			path = od.getPath();
		}
		if(path == null)
			return;
		TiffPyramid tiff;
		try {
			tiff = TiffPyramid.open(Paths.get(path));
		} catch(Throwable e) {
			IJ.error("Slide or Tiled TIFF", "Can't open\n" + path + "\n \n" + e.getMessage());
			return;
		}
		int level;
		boolean pyramid;
		if(macro != null) {
			String l = ij.Macro.getValue(macro, "level", "auto");
			level = "auto".equals(l) ? PyramidView.suggestOverview(tiff, 16) : (int)ij.util.Tools.parseDouble(l, 0);
			pyramid = macro.contains("pyramid");
		} else {
			List<String> labels = new ArrayList<>(tiff.describeLevels().values());
			boolean pyramidPref = Prefs.get(PREF + "pyramid", true) && labels.size() > 1;
			int suggested = pyramidPref ? PyramidView.suggestOverview(tiff, 16) : 0;
			GenericDialog gd = new GenericDialog("Slide or Tiled TIFF");
			TiffPyramid.Ifd f = tiff.getIfd(0);
			gd.addMessage(tiff.getPath().getFileName() + "\n" + (tiff.isBigTiff() ? "BigTIFF" : "TIFF") + ", " + f + "\n" + labels.size()
					+ (labels.size() == 1 ? " resolution level" : " resolution levels"));
			gd.addChoice("Level:", labels.toArray(new String[0]), labels.get(suggested));
			if(labels.size() > 1)
				gd.addCheckbox("Pyramid view (finer levels when zoomed in)", pyramidPref);
			gd.addMessage("Level 0 is the full resolution. The pyramid view shows the detail\nof the finer levels when zoomed in (the image is the chosen level).");
			gd.showDialog();
			if(gd.wasCanceled()) {
				tiff.close();
				return;
			}
			level = gd.getNextChoiceIndex();
			pyramid = labels.size() > 1 && gd.getNextBoolean();
			if(labels.size() > 1)
				Prefs.set(PREF + "pyramid", pyramid);
			if(ij.plugin.frame.Recorder.record) {
				ij.plugin.frame.Recorder.setCommand(null);
				ij.plugin.frame.Recorder.recordString("call(\"tiffswt.Tiff_Pyramid_Reader.open\", \"" + path.replace("\\", "/") + "\", \"" + level + "\", \""
						+ pyramid + "\");\n");
			}
		}
		try {
			ImagePlus imp = open(tiff, Math.max(0, Math.min(tiff.getLevelCount() - 1, level)), pyramid);
			if(imp != null)
				imp.show();
		} catch(Throwable e) {
			tiff.close();
			IJ.error("Slide or Tiled TIFF", "Can't read\n" + path + "\n \n" + e);
		}
	}

	/**
	 * Opens a slide or tiled TIFF without showing it: the suggested level with the pyramid view
	 * (used by ImageJ's Opener for File > Open, drag and drop and IJ.openImage()). Null if it can't be read.
	 */
	public static ImagePlus openImage(String path) {

		try {
			TiffPyramid tiff = TiffPyramid.open(Paths.get(path));
			ImagePlus imp = open(tiff, PyramidView.suggestOverview(tiff, 16), true);
			if(imp == null)
				tiff.close();
			return imp;
		} catch(Throwable e) {
			IJ.log("Slide or Tiled TIFF: " + path + ": " + e);
			return null;
		}
	}

	/** For macros: opens and shows a level (a number or "auto"), pyramid "true" or "false". Returns the title or an error. */
	public static String open(String path, String level, String pyramid) {

		try {
			TiffPyramid tiff = TiffPyramid.open(Paths.get(path));
			int l = "auto".equals(level) ? PyramidView.suggestOverview(tiff, 16)
					: Math.max(0, Math.min(tiff.getLevelCount() - 1, (int)ij.util.Tools.parseDouble(level, 0)));
			ImagePlus imp = open(tiff, l, Boolean.parseBoolean(pyramid));
			if(imp == null) {
				tiff.close();
				return "";
			}
			imp.show();
			return imp.getTitle();
		} catch(Throwable e) {
			IJ.log("Slide or Tiled TIFF: " + path + ": " + e);
			return "Error: " + e;
		}
	}

	/** Opens a level of a tiled TIFF as an ImagePlus, with the pyramid view of the finer levels. */
	public static ImagePlus open(TiffPyramid tiff, int level, boolean pyramid) throws Exception {

		int w = tiff.getWidth(level), h = tiff.getHeight(level);
		long bytes = (long)w * h * (tiff.getBitDepth() == 24 ? 4 : tiff.getBitDepth() / 8);
		if(bytes > IJ.maxMemory() - IJ.currentMemory() || (long)w * h > Integer.MAX_VALUE - 64) {
			IJ.error("Slide or Tiled TIFF", "Level " + level + " (" + w + " x " + h + ") is too large for the memory:\nchoose a lower level (with the pyramid view).");
			return null;
		}
		IJ.showStatus("Reading level " + level + " (" + w + " x " + h + ")");
		long t0 = System.currentTimeMillis();
		ImageProcessor ip = PyramidView.readLevel(tiff, level, 0, 0, 0);
		IJ.showStatus("Level " + level + " read in " + (System.currentTimeMillis() - t0) + " ms");
		boolean pyr = pyramid && level > 0;
		String title = tiff.getPath().getFileName().toString() + (pyr ? " (pyramid)" : tiff.getLevelCount() > 1 ? " (level " + level + ")" : "");
		ImagePlus imp = new ImagePlus(title, ip);
		Calibration cal = imp.getCalibration();
		if(tiff.isSigned16())
			cal.setSigned16BitCalibration();
		double[] size = tiff.getPixelSize();
		if(size != null) {
			double f = (double)tiff.getWidth(0) / w, fy = (double)tiff.getHeight(0) / h;
			cal.pixelWidth = size[0] * f;
			cal.pixelHeight = size[1] * fy;
			cal.setUnit(tiff.getUnit());
		}
		if(tiff.getBitDepth() != 24)
			imp.resetDisplayRange();
		StringBuilder info = new StringBuilder("Tiled TIFF: " + tiff.getPath() + "\n" + (tiff.isBigTiff() ? "BigTIFF" : "TIFF") + "\nOpened level: " + level + "\n");
		for(int i = 0; i < tiff.getLevelCount(); i++)
			info.append("Level ").append(i).append(": ").append(tiff.getIfd(i)).append('\n');
		imp.setProperty("Info", info.toString());
		PyramidView view = null;
		if(pyr) {
			view = new PyramidView(tiff, level, imp);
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
					tiff.close();
				}
			}
		});
		return imp;
	}
}
