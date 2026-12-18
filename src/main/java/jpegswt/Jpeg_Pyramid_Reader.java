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

import java.util.ArrayList;
import java.util.List;

import ij.IJ;
import ij.ImageListener;
import ij.ImagePlus;
import ij.Prefs;
import ij.gui.GenericDialog;
import ij.plugin.PlugIn;
import ij.process.ImageProcessor;
import zarrswt.PyramidView;

/**
 * Opens a large JPEG (a local file or an http(s) URL with range requests) as a pyramid: a
 * level as an image in memory, with the pyramid view of the finer levels when zoomed in. Level
 * 0 is decoded in strips when needed; the lower levels are computed from it.
 * <p>
 * Macro: {@code call("jpegswt.Jpeg_Pyramid_Reader.open", "/path/or/url.jpg", "auto", "true");}
 */
public class Jpeg_Pyramid_Reader implements PlugIn {

	private static final String PREF = "jpegswt.";
	private static final String TITLE = "Large JPEG";

	@Override
	public void run(String arg) {

		String location = arg != null && !arg.isEmpty() ? arg : null;
		String macro = ij.Macro.getOptions();
		if(location == null && macro != null)
			location = ij.Macro.getValue(macro, "open", null);
		if(location == null) {
			GenericDialog gd = new GenericDialog(TITLE);
			gd.addFileField("File or URL:", Prefs.get(PREF + "last", ""), 50);
			gd.addMessage("A local JPEG file or an http(s) URL (read with range requests).\nThe whole file is read once to index it.");
			gd.showDialog();
			if(gd.wasCanceled())
				return;
			location = gd.getNextString().trim();
			if(location.isEmpty())
				return;
			Prefs.set(PREF + "last", location);
		}
		JpegPyramid jpeg = openPyramid(location);
		if(jpeg == null)
			return;
		int level;
		boolean pyramid;
		if(macro != null) {
			String l = ij.Macro.getValue(macro, "level", "auto");
			level = "auto".equals(l) ? suggested(jpeg) : (int)ij.util.Tools.parseDouble(l, 0);
			pyramid = macro.contains("pyramid");
		} else {
			List<String> labels = new ArrayList<>(jpeg.describeLevels().values());
			GenericDialog gd = new GenericDialog(TITLE);
			gd.addMessage(jpeg.getName() + "\n" + jpeg.getDecoder().describe());
			gd.addChoice("Level:", labels.toArray(new String[0]), labels.get(suggested(jpeg)));
			if(labels.size() > 1) {
				gd.addCheckbox("Pyramid view (finer levels when zoomed in)", Prefs.get(PREF + "pyramid", true));
				gd.addMessage("Level 0 is the full resolution, the other levels are computed from it.");
			}
			gd.showDialog();
			if(gd.wasCanceled()) {
				jpeg.close();
				return;
			}
			level = gd.getNextChoiceIndex();
			pyramid = labels.size() > 1 && gd.getNextBoolean();
			if(labels.size() > 1)
				Prefs.set(PREF + "pyramid", pyramid);
			if(ij.plugin.frame.Recorder.record) {
				ij.plugin.frame.Recorder.setCommand(null);
				ij.plugin.frame.Recorder.recordString("call(\"jpegswt.Jpeg_Pyramid_Reader.open\", \"" + location.replace("\\", "/") + "\", \"" + level + "\", \"" + pyramid + "\");\n");
			}
		}
		try {
			ImagePlus imp = open(jpeg, Math.max(0, Math.min(jpeg.getLevelCount() - 1, level)), pyramid);
			if(imp != null)
				imp.show();
			else
				jpeg.close();
		} catch(Throwable e) {
			jpeg.close();
			IJ.error(TITLE, "Can't read\n" + location + "\n \n" + e);
		}
	}

	/* Opens the JPEG; a JPEG this reader can't decode (e.g. progressive) is opened by ImageJ if it is a local file */
	private static JpegPyramid openPyramid(String location) {

		try {
			IJ.showStatus("Indexing " + location);
			return JpegPyramid.open(location);
		} catch(JpegDecoder.Unsupported e) {
			boolean remote = location.toLowerCase(java.util.Locale.ROOT).startsWith("http");
			if(remote) {
				IJ.error(TITLE, e.getMessage() + " is not supported by this reader:\n" + location);
				return null;
			}
			IJ.showStatus(e.getMessage() + ": opened with ImageJ (the whole image in memory)");
			IJ.open(location);
			return null;
		} catch(Throwable e) {
			IJ.error(TITLE, "Can't open\n" + location + "\n \n" + e.getMessage());
			return null;
		}
	}

	/* Level 0 if it is not large, else at most 16 times smaller */
	private static int suggested(JpegPyramid jpeg) {

		if((long)jpeg.getWidth(0) * jpeg.getHeight(0) <= 64L << 20)
			return 0;
		return PyramidView.suggestOverview(jpeg, 16);
	}

	/** For macros: opens and shows a level (a number or "auto"), pyramid "true" or "false". Returns the title or an error. */
	public static String open(String location, String level, String pyramid) {

		try {
			JpegPyramid jpeg = JpegPyramid.open(location);
			int l = "auto".equals(level) ? suggested(jpeg) : Math.max(0, Math.min(jpeg.getLevelCount() - 1, (int)ij.util.Tools.parseDouble(level, 0)));
			ImagePlus imp = open(jpeg, l, Boolean.parseBoolean(pyramid));
			if(imp == null) {
				jpeg.close();
				return "";
			}
			imp.show();
			return imp.getTitle();
		} catch(Throwable e) {
			IJ.log(TITLE + ": " + location + ": " + e);
			return "Error: " + e;
		}
	}

	/** A level of the JPEG as an image (with the pyramid view if pyramid and level > 0); not shown. */
	public static ImagePlus open(JpegPyramid jpeg, int level, boolean pyramid) throws Exception {

		int w = jpeg.getWidth(level), h = jpeg.getHeight(level);
		long bytes = (long)w * h * (jpeg.getBitDepth() == 8 ? 1 : 4);
		if(bytes > IJ.maxMemory() - IJ.currentMemory() || (long)w * h > Integer.MAX_VALUE - 64) {
			IJ.error(TITLE, "Level " + level + " (" + w + " x " + h + ") is too large for the memory:\nchoose a lower level (with the pyramid view).");
			return null;
		}
		IJ.showStatus("Reading level " + level + " (" + w + " x " + h + ")");
		long t0 = System.currentTimeMillis();
		ImageProcessor ip = PyramidView.readLevel(jpeg, level, 0, 0, 0);
		IJ.showStatus("Level " + level + " read in " + (System.currentTimeMillis() - t0) + " ms");
		boolean pyr = pyramid && level > 0;
		String title = jpeg.getName() + (pyr ? " (pyramid)" : level > 0 ? " (level " + level + ")" : "");
		ImagePlus imp = new ImagePlus(title, ip);
		StringBuilder info = new StringBuilder(TITLE + ": " + jpeg.getLocation() + "\n" + jpeg.getDecoder().describe() + "\nOpened level: " + level + "\n");
		for(String l : jpeg.describeLevels().values())
			info.append("Level ").append(l).append('\n');
		imp.setProperty("Info", info.toString());
		PyramidView view = null;
		if(pyr) {
			view = PyramidView.create(jpeg, level, imp);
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
					jpeg.close();
				}
			}
		});
		return imp;
	}
}
