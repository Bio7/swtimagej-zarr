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
import java.util.ArrayList;
import java.util.List;

import ij.CompositeImage;
import ij.IJ;
import ij.ImageListener;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Prefs;
import ij.gui.GenericDialog;
import ij.io.OpenDialog;
import ij.measure.Calibration;
import ij.plugin.PlugIn;
import ij.process.ImageProcessor;
import ij.process.LUT;

/**
 * Opens a Zarr image (OME-Zarr v0.4/v0.5, Zarr v2 and v3 arrays) from a folder, a zip
 * file or an http(s) URL: a resolution level as an image in memory or as a virtual
 * stack (planes read when shown).
 * <p>
 * Arguments: "folder", "zip", "url", or a location (path or URL) to open directly.
 * Macro: {@code run("Zarr (SWT)...", "open=/data/image.zarr level=0 virtual");}
 */
public class Zarr_Reader implements PlugIn {

	private static final String PREF = "zarrswt.";
	/* The macro key is the first word: "64-bit" */
	public static final String BITS64_LABEL = "64-bit (exact float64 and 32/64-bit integer values; twice the memory)";

	@Override
	public void run(String arg) {

		String location = location(arg);
		if(location == null)
			return;
		ZarrImage image;
		try {
			IJ.showStatus("Opening " + location);
			image = ZarrImage.open(location);
		} catch(Throwable e) {
			IJ.error("Zarr Reader", "Can't open\n" + location + "\n \n" + message(e));
			return;
		} finally {
			IJ.showStatus("");
		}
		Options options = options(image);
		if(options == null) {
			image.close();
			return;
		}
		try {
			ImagePlus imp = open(image, options.level, options.virtual, options.pyramid);
			if(imp != null)
				imp.show();
		} catch(Throwable e) {
			IJ.error("Zarr Reader", "Can't read\n" + location + "\n \n" + message(e));
		}
	}

	/* The location: an argument with a path or URL, the macro option "open", or a dialog */
	private String location(String arg) {

		String options = ij.Macro.getOptions();
		if(options != null) {
			String open = ij.Macro.getValue(options, "open", null);
			if(open != null)
				return open;
		}
		if(arg != null && !arg.isEmpty() && !arg.equals("folder") && !arg.equals("zip") && !arg.equals("url"))
			return arg;
		if("url".equals(arg)) {
			GenericDialog gd = new GenericDialog("Zarr URL");
			gd.addStringField("URL:", Prefs.get(PREF + "url", "https://"), 50);
			gd.addMessage("The address of an OME-Zarr image or a Zarr array (http, https)");
			gd.showDialog();
			if(gd.wasCanceled())
				return null;
			String url = gd.getNextString().trim();
			Prefs.set(PREF + "url", url);
			return url;
		}
		if("zip".equals(arg)) {
			OpenDialog od = new OpenDialog("Open Zarr Zip File");
			return od.getPath();
		}
		/* A .zarr folder (the default) */
		String dir = IJ.getDirectory("Choose a Zarr Folder (.zarr)");
		return dir;
	}

	static final class Options {

		int level;
		boolean virtual, pyramid, bits64;
	}

	private Options options(ZarrImage image) {

		/* Macro: "level=N" (a number) and "virtual" */
		String macro = ij.Macro.getOptions();
		if(macro != null) {
			Options o = new Options();
			o.level = (int)ij.util.Tools.parseDouble(ij.Macro.getValue(macro, "level", "0"), 0);
			o.level = Math.max(0, Math.min(image.getLevels().size() - 1, o.level));
			o.virtual = macro.contains("virtual");
			o.pyramid = macro.contains("pyramid");
			o.bits64 = macro.contains("64-bit");
			image.set64Bit(o.bits64);
			return o;
		}
		List<String> labels = new ArrayList<>(image.describeLevels().values());
		ZarrImage.Level base = image.getLevel(0);
		long baseBytes = base.planeBytes(image.getBytesPerPixel()) * base.size(ZarrImage.C) * base.size(ZarrImage.Z) * base.size(ZarrImage.T);
		boolean bigger = baseBytes > IJ.maxMemory() / 4;
		GenericDialog gd = new GenericDialog("Zarr Reader");
		gd.addMessage(image.getName() + "\n" + (image.isOme() ? "OME-Zarr" : "Zarr array") + ", " + image.getDataTypeName() + ", "
				+ labels.size() + (labels.size() == 1 ? " resolution level" : " resolution levels"));
		boolean pyramidPref = Prefs.get(PREF + "pyramid", true) && labels.size() > 1;
		int suggested = pyramidPref ? PyramidView.suggestOverview(image, 16) : 0;
		gd.addChoice("Level:", labels.toArray(new String[0]), labels.get(suggested));
		gd.addCheckbox("Virtual stack (planes read when shown)", Prefs.get(PREF + "virtual", bigger));
		if(labels.size() > 1)
			gd.addCheckbox("Pyramid view (finer levels when zoomed in)", pyramidPref);
		if(image.has64BitData())
			gd.addCheckbox(BITS64_LABEL, Prefs.get(PREF + "64bit", false));
		gd.addMessage("Level 0 is the full resolution. A virtual stack opens at once and\nneeds only the memory of the shown plane. The pyramid view shows\nthe detail of the finer levels when zoomed in (the image is the chosen level).");
		gd.showDialog();
		if(gd.wasCanceled())
			return null;
		Options o = new Options();
		o.level = gd.getNextChoiceIndex();
		o.virtual = gd.getNextBoolean();
		o.pyramid = labels.size() > 1 && gd.getNextBoolean();
		if(image.has64BitData()) {
			o.bits64 = gd.getNextBoolean();
			Prefs.set(PREF + "64bit", o.bits64);
		}
		image.set64Bit(o.bits64);
		Prefs.set(PREF + "virtual", o.virtual);
		if(labels.size() > 1)
			Prefs.set(PREF + "pyramid", o.pyramid);
		if(ij.plugin.frame.Recorder.record) {
			ij.plugin.frame.Recorder.setCommand(null);
			ij.plugin.frame.Recorder.recordString("call(\"zarrswt.Zarr_Reader.open\", \"" + image.getLocation().replace("\\", "/") + "\", \"" + o.level
					+ "\", \"" + o.virtual + "\", \"" + o.pyramid + "\"" + (o.bits64 ? ", \"64-bit\"" : "") + ");\n");
		}
		return o;
	}

	/**
	 * For macros: {@code call("zarrswt.Zarr_Reader.open", location, level, virtual);}
	 * opens and shows a level of a Zarr image (location: a folder, zip file or URL;
	 * virtual: "true" or "false"). Returns the title of the image or an error message.
	 */
	public static String open(String location, String level, String virtual) {

		return open(location, level, virtual, "false");
	}

	/**
	 * For macros: {@code call("zarrswt.Zarr_Reader.open", location, level, virtual, pyramid);}
	 * as open(location, level, virtual); pyramid "true": the finer levels are shown when zoomed
	 * in. Level "auto": the overview level suggested for the pyramid view.
	 */
	public static String open(String location, String level, String virtual, String pyramid) {

		return open(location, level, virtual, pyramid, "");
	}

	/**
	 * For macros: {@code call("zarrswt.Zarr_Reader.open", location, level, virtual, pyramid, "64-bit");}
	 * as open(location, level, virtual, pyramid); "64-bit" (or "true"): float64 and 32/64-bit
	 * integer data as exact 64-bit (double) pixels instead of 32-bit float.
	 */
	public static String open(String location, String level, String virtual, String pyramid, String bits64) {

		try {
			ZarrImage image = ZarrImage.open(location);
			image.set64Bit("64-bit".equalsIgnoreCase(bits64) || "true".equalsIgnoreCase(bits64));
			int l = "auto".equals(level) ? PyramidView.suggestOverview(image, 16)
					: Math.max(0, Math.min(image.getLevels().size() - 1, (int)ij.util.Tools.parseDouble(level, 0)));
			ImagePlus imp = open(image, l, Boolean.parseBoolean(virtual), Boolean.parseBoolean(pyramid));
			if(imp == null) {
				image.close();
				return "";
			}
			imp.show();
			return imp.getTitle();
		} catch(Throwable e) {
			IJ.log("Zarr Reader: " + location + ": " + message(e));
			return "Error: " + message(e);
		}
	}

	/** Opens a level of a Zarr image as an ImagePlus (virtual or in memory), calibrated, with the channel colors. */
	public static ImagePlus open(ZarrImage image, int level, boolean virtual) throws Exception {

		return open(image, level, virtual, false);
	}

	/**
	 * As open(image, level, virtual); pyramid: the window shows the finer levels when zoomed
	 * in (see PyramidView), the image is the given level.
	 */
	public static ImagePlus open(ZarrImage image, int level, boolean virtual, boolean pyramid) throws Exception {

		ZarrImage.Level l = image.getLevel(level);
		int w = l.size(ZarrImage.X), h = l.size(ZarrImage.Y);
		int nc = l.size(ZarrImage.C), nz = l.size(ZarrImage.Z), nt = l.size(ZarrImage.T);
		boolean pyr = pyramid && level > 0;
		String title = image.getName() + (pyr ? " (pyramid)" : image.getLevels().size() > 1 ? " (level " + level + ")" : "");
		ImageStack stack;
		/* A pyramid reduced in z (e.g. electron microscopy volumes), virtual: all planes of level 0 */
		int nz0 = image.getLevel(0).size(ZarrImage.Z);
		boolean allPlanes = virtual && pyr && nz0 > nz;
		if(allPlanes) {
			stack = new ZarrVirtualStack(image, level, nz0);
			nz = nz0;
		} else if(virtual)
			stack = new ZarrVirtualStack(image, level);
		else {
			long bytes = l.planeBytes(image.getBytesPerPixel()) * nc * nz * nt;
			if(bytes > IJ.maxMemory() - IJ.currentMemory()) {
				IJ.error("Zarr Reader", "Not enough memory for " + ZarrImage.bytes(bytes) + ": open it as a virtual stack or a lower level.");
				return null;
			}
			stack = new ImageStack(w, h);
			int n = nc * nz * nt, i = 0;
			for(int t = 0; t < nt; t++) {
				for(int z = 0; z < nz; z++) {
					for(int c = 0; c < nc; c++) {
						IJ.showProgress(i++, n);
						IJ.showStatus("Reading plane " + i + "/" + n);
						ImageProcessor ip = ZarrVirtualStack.processor(image.readPlane(level, t, c, z), w, h);
						String label = nc > 1 && c < image.getChannels().size() ? image.getChannels().get(c).label : null;
						stack.addSlice(label, ip);
					}
				}
			}
			IJ.showProgress(1.0);
			IJ.showStatus("");
		}
		ImagePlus imp = new ImagePlus(title, stack);
		imp.setDimensions(nc, nz, nt);
		if(nc > 1 || nt > 1)
			imp.setOpenAsHyperStack(true);
		Calibration cal = imp.getCalibration();
		if(image.isSigned16())
			cal.setSigned16BitCalibration();
		cal.pixelWidth = l.scale[0];
		cal.pixelHeight = l.scale[1];
		cal.pixelDepth = allPlanes ? image.getLevel(0).scale[2] : l.scale[2];
		cal.setXUnit(image.getUnitXY());
		cal.setYUnit(image.getUnitXY());
		cal.setZUnit(image.getUnitZ());
		if(nt > 1) {
			cal.frameInterval = image.getFrameInterval();
			cal.setTimeUnit(image.getUnitT());
		}
		double offset = image.isSigned16() ? 32768 : 0;
		if(nc > 1) {
			CompositeImage ci = new CompositeImage(imp, IJ.COMPOSITE);
			for(int c = 0; c < nc && c < image.getChannels().size(); c++) {
				ZarrImage.Channel ch = image.getChannels().get(c);
				LUT lut = ch.color >= 0 ? LUT.createLutFromColor(new Color(ch.color)) : ci.getChannelLut(c + 1);
				if(!Double.isNaN(ch.start) && !Double.isNaN(ch.end) && ch.end > ch.start)
					lut.min = ch.start + offset;
				if(!Double.isNaN(ch.start) && !Double.isNaN(ch.end) && ch.end > ch.start)
					lut.max = ch.end + offset;
				ci.setChannelLut(lut, c + 1);
			}
			imp = ci;
		} else if(!image.getChannels().isEmpty()) {
			ZarrImage.Channel ch = image.getChannels().get(0);
			if(!Double.isNaN(ch.start) && !Double.isNaN(ch.end) && ch.end > ch.start)
				imp.setDisplayRange(ch.start + offset, ch.end + offset);
			else
				imp.resetDisplayRange();
		}
		imp.setProperty("Info", info(image, level));
		/* The image with all its levels */
		imp.setProperty("ZarrImage", image);
		PyramidView view = null;
		if(pyr) {
			view = PyramidView.create(image, level, imp);
			imp.setViewportProvider(view);
		}
		closeWith(imp, image, view);
		return imp;
	}

	/* The store is closed when the image is closed */
	private static void closeWith(ImagePlus imp, ZarrImage image, PyramidView view) {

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
					if(view != null)
						view.close();
					image.close();
				}
			}
		});
	}

	static String info(ZarrImage image, int level) {

		StringBuilder sb = new StringBuilder();
		sb.append("Zarr location: ").append(image.getLocation()).append('\n');
		sb.append("Format: ").append(image.isOme() ? "OME-Zarr" : "Zarr array").append('\n');
		sb.append("Data type: ").append(image.getDataTypeName()).append('\n');
		sb.append("Opened level: ").append(level).append('\n');
		for(String s : image.describeLevels().values())
			sb.append("Level ").append(s).append('\n');
		for(int c = 0; c < image.getChannels().size(); c++)
			sb.append("Channel ").append(c + 1).append(": ").append(image.getChannels().get(c).label).append('\n');
		return sb.toString();
	}

	private static String message(Throwable e) {

		if(e instanceof NoClassDefFoundError || e instanceof ClassNotFoundException)
			return "A library is missing: " + e.getMessage() + "\nInstall Zarr_Reader_SWT.jar of the release again and restart.";
		String m = e.getMessage();
		return e.getClass().getSimpleName() + (m != null ? ": " + m : "");
	}
}
