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

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.gui.GenericDialog;
import ij.gui.Roi;
import ij.plugin.PlugIn;
import ij.process.ImageProcessor;

/**
 * Image > Extract Region from Pyramid: reads the region of the selection (or the whole
 * image) from a finer level of a pyramid image, e.g. the full resolution, as a normal
 * image. The calibration is that of the level, with the origin of the region: measured
 * positions are those in the whole image. The selection is transferred.
 * <p>
 * Macro: {@code run("Extract Region from Pyramid...", "level=0 all");}
 */
public class Pyramid_Extract implements PlugIn {

	/* Default limit of the suggested level: pixels of one plane */
	private static final long SUGGESTED_PIXELS = 100_000_000L;

	@Override
	public void run(String arg) {

		ImagePlus imp = IJ.getImage();
		PyramidView view = PyramidTools.viewOf(imp, true);
		if(view == null)
			return;
		TiledPyramid p = view.getPyramid();
		java.awt.geom.Rectangle2D r = PyramidTools.region(imp);
		int overview = view.getOverviewLevel();
		int bytesPerPixel = p.getBitDepth() == 24 ? 4 : p.getBitDepth() / 8;
		int nc = PyramidTools.channels(imp);
		List<String> labels = new ArrayList<>();
		int suggested = overview;
		for(int l = 0; l <= overview; l++) {
			int[] lr = PyramidTools.levelRegion(view, l, r);
			long px = (long)lr[2] * lr[3];
			labels.add(String.format(Locale.ROOT, "%d: %d x %d (%s)%s", l, lr[2], lr[3], PyramidTools.megabytes(px * bytesPerPixel * nc),
					px > Integer.MAX_VALUE ? " too large" : ""));
		}
		for(int l = overview; l >= 0; l--) {
			int[] lr = PyramidTools.levelRegion(view, l, r);
			if((long)lr[2] * lr[3] <= SUGGESTED_PIXELS)
				suggested = l;
		}
		PyramidTools.levelOption(labels);
		GenericDialog gd = new GenericDialog("Extract Region from Pyramid");
		gd.addMessage("Region: " + (imp.getRoi() != null && imp.getRoi().isArea() ? "the bounds of the selection" : "the whole image")
				+ "\nLevel 0 is the full resolution.");
		gd.addChoice("Level:", labels.toArray(new String[0]), labels.get(suggested));
		if(nc > 1)
			gd.addCheckbox("All channels", true);
		gd.showDialog();
		if(gd.wasCanceled())
			return;
		int level = gd.getNextChoiceIndex();
		boolean all = nc > 1 && gd.getNextBoolean();
		try {
			ImagePlus out = extract(imp, view, level, r, all);
			if(out != null)
				out.show();
		} catch(Throwable e) {
			IJ.error("Extract Region from Pyramid", e.toString());
		}
	}

	/** The region r (in pixels of the image) read from a level, as an image (all channels or the current one). */
	public static ImagePlus extract(ImagePlus imp, PyramidView view, int level, java.awt.geom.Rectangle2D r, boolean allChannels) throws Exception {

		TiledPyramid p = view.getPyramid();
		int[] lr = PyramidTools.levelRegion(view, level, r);
		long px = (long)lr[2] * lr[3];
		int nc = allChannels ? PyramidTools.channels(imp) : 1;
		int bytesPerPixel = p.getBitDepth() == 24 ? 4 : p.getBitDepth() / 8;
		if(px > Integer.MAX_VALUE || px * bytesPerPixel * nc > IJ.maxMemory() - IJ.currentMemory()) {
			IJ.error("Extract Region from Pyramid", "The region at level " + level + " (" + lr[2] + " x " + lr[3]
					+ ") is too large:\nchoose a smaller selection or a coarser level (or use \"Analyze Particles (Pyramid)\").");
			return null;
		}
		int[] plane = PyramidTools.plane(imp, view, level);
		long t0 = System.currentTimeMillis();
		ImageStack stack = new ImageStack(lr[2], lr[3]);
		for(int i = 0; i < nc; i++) {
			int c = allChannels ? i : plane[1];
			IJ.showStatus("Reading level " + level + (nc > 1 ? ", channel " + (c + 1) : ""));
			ImageProcessor ip = PyramidView.readRegion(p, level, plane[0], c, plane[2], lr[0], lr[1], lr[2], lr[3], true);
			stack.addSlice(nc > 1 ? imp.getStack().getShortSliceLabel(imp.getStackIndex(c + 1, imp.getSlice(), imp.getFrame())) : null, ip);
		}
		IJ.showStatus("Region read in " + (System.currentTimeMillis() - t0) + " ms");
		String title = PyramidTools.shortTitle(imp) + " level " + level + " " + lr[0] + "," + lr[1];
		ImagePlus out = new ImagePlus(title, stack);
		out.setCalibration(PyramidTools.levelCalibration(imp, view, level, lr[0], lr[1]));
		if(nc > 1) {
			out.setDimensions(nc, 1, 1);
			CompositeImage ci = new CompositeImage(out, ((CompositeImage)imp).getMode());
			for(int c = 0; c < nc; c++)
				ci.setChannelLut(((CompositeImage)imp).getChannelLut(c + 1), c + 1);
			out = ci;
		} else if(p.getBitDepth() != 24) {
			ImageProcessor ip = out.getProcessor();
			ImageProcessor src = imp.getProcessor();
			ip.setColorModel(src.getColorModel());
			ip.setMinAndMax(src.getMin(), src.getMax());
		}
		/* The selection, in the pixels of the region */
		Roi roi = imp.getRoi();
		if(roi != null && roi.isArea() && roi.getType() != Roi.RECTANGLE) {
			double[] s = PyramidTools.scale(view, level);
			Roi r2 = PyramidTools.toLevel(roi, s[0], s[1]);
			r2.setLocation(r2.getXBase() - lr[0], r2.getYBase() - lr[1]);
			out.setRoi(r2);
		}
		out.setProperty("Info", "Region of " + imp.getTitle() + "\nLevel: " + level + "\nRegion (pixels of the level): " + lr[0] + ", " + lr[1] + ", " + lr[2] + " x "
				+ lr[3] + "\n");
		return out;
	}
}
