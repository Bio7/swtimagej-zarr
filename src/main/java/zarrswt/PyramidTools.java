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
import java.awt.geom.Rectangle2D;
import java.util.Locale;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.gui.Roi;
import ij.measure.Calibration;

/** Helpers for commands on pyramid images (an ImagePlus with a PyramidView, see Zarr and Tiled TIFF readers). */
public final class PyramidTools {

	private PyramidTools() {

	}

	/** The pyramid view of an image, or null (with an error message if showError). */
	public static PyramidView viewOf(ImagePlus imp, boolean showError) {

		if(imp != null && imp.getViewportProvider() instanceof PyramidView v)
			return v;
		if(showError)
			IJ.error("Pyramid", "This command needs a pyramid image: open a Zarr or tiled TIFF\nimage with \"Pyramid view\" (File > Import).\n \nThe pyramid view is turned off when the image (the overview) is\nchanged, e.g. by a filter: then reopen the image.");
		return null;
	}

	/** Pixels of level 'level' per pixel of the overview (the image), along x and y. */
	public static double[] scale(PyramidView view, int level) {

		TiledPyramid p = view.getPyramid();
		int o = view.getOverviewLevel();
		return new double[]{ratio(p, level, o, true), ratio(p, level, o, false)};
	}

	/**
	 * Pixels of level l per pixel of level o along x (or y): from getDownsample() if the pyramid
	 * gives it, else the ratio of the widths (heights).
	 */
	public static double ratio(TiledPyramid p, int l, int o, boolean x) {

		double[] dl = p.getDownsample(l), d0 = p.getDownsample(o);
		if(dl == null || d0 == null)
			return x ? (double)p.getWidth(l) / p.getWidth(o) : (double)p.getHeight(l) / p.getHeight(o);
		return x ? d0[0] / dl[0] : d0[1] / dl[1];
	}

	/** A coordinate v of level o in pixels of level l (along x or y), see ratio(). */
	public static double toLevel(TiledPyramid p, int l, int o, double v, boolean x) {

		double[] dl = p.getDownsample(l), d0 = p.getDownsample(o);
		if(dl == null || d0 == null)
			return x ? v * p.getWidth(l) / p.getWidth(o) : v * p.getHeight(l) / p.getHeight(o);
		return x ? v * d0[0] / dl[0] : v * d0[1] / dl[1];
	}

	/** The calibration of a level: that of the image with the pixel size of the level, the origin at (x, y) of the level. */
	public static Calibration levelCalibration(ImagePlus imp, PyramidView view, int level, int x, int y) {

		double[] s = scale(view, level);
		Calibration cal = imp.getCalibration().copy();
		if(cal.scaled()) {
			cal.pixelWidth /= s[0];
			cal.pixelHeight /= s[1];
		}
		/* Pyramids reduced in z: the plane spacing of the level */
		int d = view.getPyramid().getDepth(level), n = imp.getNSlices();
		if(d > 1 && n > 0 && d != n)
			cal.pixelDepth = cal.pixelDepth * n / d;
		cal.xOrigin = -x;
		cal.yOrigin = -y;
		return cal;
	}

	/**
	 * The analysed region of the image: the bounds of an area selection (fractional with
	 * sub-pixel resolution, e.g. drawn zoomed in), else the whole image.
	 */
	public static Rectangle2D region(ImagePlus imp) {

		Rectangle2D whole = new Rectangle2D.Double(0, 0, imp.getWidth(), imp.getHeight());
		Roi roi = imp.getRoi();
		if(roi != null && roi.isArea())
			return roi.getFloatBounds().createIntersection(whole);
		return whole;
	}

	/**
	 * A selection of the image in pixels of a level (scaled by sx, sy). Rectangles and ovals
	 * stay exact rectangles and ellipses (with fractional bounds); other selections are
	 * scaled as polygons (RoiScaler).
	 */
	public static Roi toLevel(Roi roi, double sx, double sy) {

		Rectangle2D b = roi.getFloatBounds();
		if(roi.getType() == Roi.RECTANGLE && roi.getCornerDiameter() == 0 && roi.getClass() == Roi.class)
			return new Roi(b.getX() * sx, b.getY() * sy, b.getWidth() * sx, b.getHeight() * sy);
		if(roi instanceof ij.gui.OvalRoi)
			return new ij.gui.OvalRoi(b.getX() * sx, b.getY() * sy, b.getWidth() * sx, b.getHeight() * sy);
		return ij.plugin.RoiScaler.scale(roi, sx, sy, false);
	}

	/** A region of the image in pixels of a level: x, y, w, h (clipped to the level). */
	public static int[] levelRegion(PyramidView view, int level, Rectangle2D r) {

		double[] s = scale(view, level);
		TiledPyramid p = view.getPyramid();
		int x0 = Math.max(0, (int)Math.floor(r.getX() * s[0] + 1e-9)), y0 = Math.max(0, (int)Math.floor(r.getY() * s[1] + 1e-9));
		int x1 = Math.min(p.getWidth(level), (int)Math.ceil(r.getMaxX() * s[0] - 1e-9));
		int y1 = Math.min(p.getHeight(level), (int)Math.ceil(r.getMaxY() * s[1] - 1e-9));
		return new int[]{x0, y0, Math.max(0, x1 - x0), Math.max(0, y1 - y0)};
	}

	/** The plane shown: t, c, z (0-based) of the image. */
	public static int[] plane(ImagePlus imp) {

		return new int[]{imp.getFrame() - 1, imp.getChannel() - 1, imp.getSlice() - 1};
	}

	/** The plane shown, z as the plane of the level (pyramids reduced in z, see PyramidView.levelZ()). */
	public static int[] plane(ImagePlus imp, PyramidView view, int level) {

		int[] p = plane(imp);
		if(view != null)
			p[2] = view.levelZ(level, p[2]);
		return p;
	}

	/** The number of channels read for the image (Zarr: the channels; TIFF: 1). */
	public static int channels(ImagePlus imp) {

		return imp instanceof CompositeImage || imp.getNChannels() > 1 ? imp.getNChannels() : 1;
	}

	/** The title of the image without " (pyramid)" etc. */
	public static String shortTitle(ImagePlus imp) {

		String t = imp.getTitle();
		int i = t.indexOf(" (");
		return i > 0 ? t.substring(0, i) : t;
	}

	static String megabytes(long bytes) {

		return bytes >= 1L << 30 ? String.format(Locale.ROOT, "%.1f GB", bytes / (double)(1L << 30)) : String.format(Locale.ROOT, "%.0f MB", bytes / (double)(1L << 20));
	}

	/**
	 * Macros: the level may be given as its number ("level=0") instead of the whole label of the
	 * choice ("level=[0: 4096 x 4096 (48 MB)]", which depends on the region). Replaces the number
	 * by the label in the macro options of this thread.
	 */
	public static void levelOption(java.util.List<String> labels) {

		String options = ij.Macro.getOptions();
		if(options == null)
			return;
		String v = ij.Macro.getValue(options, "level", null);
		if(v == null || labels.contains(v))
			return;
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d+)(:.*)?$").matcher(v.trim());
		if(!m.matches())
			return;
		int l = Integer.parseInt(m.group(1));
		if(l < 0 || l >= labels.size())
			return;
		String key = options.contains("level=[") ? "level=[" + v + "]" : "level=" + v;
		ij.Macro.setOptions(options.replaceFirst("(^|\\s)" + java.util.regex.Pattern.quote(key) + "(?=\\s|$)",
				"$1" + java.util.regex.Matcher.quoteReplacement("level=[" + labels.get(l) + "]")));
	}

	/**
	 * Macros: a choice may be given by the beginning of its label (e.g. "source=[Full resolution]"
	 * for "Full resolution (pyramid level 0)"). Replaces it by the whole label in the macro options of
	 * this thread, if exactly one label starts with it. Call before creating the dialog.
	 */
	public static void choiceOption(String key, String[] labels) {

		String options = ij.Macro.getOptions();
		if(options == null)
			return;
		String v = ij.Macro.getValue(options, key, null);
		if(v == null || java.util.Arrays.asList(labels).contains(v))
			return;
		String match = null;
		for(String l : labels)
			if(l.toLowerCase(java.util.Locale.ROOT).startsWith(v.toLowerCase(java.util.Locale.ROOT))) {
				if(match != null)
					return; // ambiguous
				match = l;
			}
		if(match == null)
			return;
		String old = options.contains(key + "=[") ? key + "=[" + v + "]" : key + "=" + v;
		ij.Macro.setOptions(options.replaceFirst("(^|\\s)" + java.util.regex.Pattern.quote(old) + "(?=\\s|$)",
				"$1" + java.util.regex.Matcher.quoteReplacement(key + "=[" + match + "]")));
	}
}
