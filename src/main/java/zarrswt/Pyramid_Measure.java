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

import ij.IJ;
import ij.ImagePlus;
import ij.gui.GenericDialog;
import ij.gui.Roi;
import ij.gui.ShapeRoi;
import ij.measure.Calibration;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.PlugIn;
import ij.plugin.filter.Analyzer;
import ij.plugin.frame.RoiManager;
import ij.process.ColorProcessor;
import ij.process.FloatPolygon;
import ij.process.ImageProcessor;
import ij.process.PolygonFiller;

/**
 * Analyze > Measure (Pyramid): measures selections of a pyramid image (the selection, or
 * all selections of the ROI Manager) at a finer level, e.g. the full resolution, block by
 * block. The selections drawn on the overview are scaled to the level. Measurements of
 * Analyze > Set Measurements: area, mean, standard deviation, mode, min/max, centroid,
 * center of mass, perimeter, bounding rectangle, fitted ellipse, shape descriptors,
 * Feret's diameter, integrated density, median, skewness, kurtosis, area fraction
 * (also limited to the threshold). Mode and median are exact for 8 and 16-bit and RGB,
 * for 32-bit within 1/65536 of the range. The results are added to the Results table.
 * <p>
 * Macro: {@code run("Measure (Pyramid)...", "level=0");} (with "all": all ROI Manager selections)
 */
public class Pyramid_Measure implements PlugIn {

	private static final int BLOCK = 4096;
	private static boolean allRois = true;

	@Override
	public void run(String arg) {

		ImagePlus imp = IJ.getImage();
		PyramidView view = PyramidTools.viewOf(imp, true);
		if(view == null)
			return;
		RoiManager rm = RoiManager.getInstance();
		boolean hasManager = rm != null && rm.getCount() > 0;
		int overview = view.getOverviewLevel();
		TiledPyramid p = view.getPyramid();
		List<String> labels = new ArrayList<>();
		for(int l = 0; l <= overview; l++)
			labels.add(String.format(Locale.ROOT, "%d: %d x %d", l, p.getWidth(l), p.getHeight(l)));
		PyramidTools.levelOption(labels);
		GenericDialog gd = new GenericDialog("Measure (Pyramid)");
		gd.addChoice("Level:", labels.toArray(new String[0]), labels.get(0));
		if(hasManager)
			gd.addCheckbox("All selections of the ROI Manager (" + rm.getCount() + ")", allRois || imp.getRoi() == null);
		gd.addMessage("Measurements: Analyze > Set Measurements.\nWithout a selection the whole image is measured.");
		gd.showDialog();
		if(gd.wasCanceled())
			return;
		int level = gd.getNextChoiceIndex();
		boolean all = hasManager && gd.getNextBoolean();
		if(hasManager)
			allRois = all;
		List<Roi> rois = new ArrayList<>();
		if(all)
			for(Roi r : rm.getRoisAsArray())
				rois.add(r);
		else if(imp.getRoi() != null && imp.getRoi().isArea())
			rois.add(imp.getRoi());
		else
			rois.add(null);
		try {
			ResultsTable rt = Analyzer.getResultsTable();
			for(int i = 0; i < rois.size(); i++) {
				IJ.showStatus("Measuring " + (i + 1) + "/" + rois.size() + " at level " + level);
				measure(imp, level, rois.get(i), Analyzer.getMeasurements(), rt);
			}
			rt.show("Results");
		} catch(Throwable e) {
			IJ.handleException(e);
		}
	}

	/** The statistics of one selection, collected block by block. */
	private static final class Stats {

		long n;
		double sum, sum2, sum3, sum4, min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
		double sumX, sumY, sumXX, sumYY, sumXY; // of the pixel centres (mask)
		double sumXV, sumYV; // weighted by the value (center of mass)
		/* RGB: as ImageJ (ColorStatistics) the moments and the center of mass of the unrounded weighted value */
		double rgb1, rgb2, rgb3, rgb4, rgbXV, rgbYV;
		long inThreshold;
		long[] histogram;
		double histMin, histMax; // 32-bit: the range of the histogram
		/*
		 * 32 and 64-bit: the sums are of v - shift (shift: the first value), so that values with a
		 * large offset (e.g. 1e9 + small differences) keep their precision in the variance and the
		 * moments (the formula sum2 - sum^2 / n cancels otherwise). 0 for 8, 16 bit and RGB.
		 */
		double shift;
		boolean shifted;
	}

	/**
	 * Measures a selection drawn on the overview (null: the whole image) at a level; adds a
	 * row to rt.
	 */
	public static void measure(ImagePlus imp, int level, Roi roi, int measurements, ResultsTable rt) throws Exception {

		PyramidView view = PyramidTools.viewOf(imp, false);
		TiledPyramid p = view.getPyramid();
		double[] s = PyramidTools.scale(view, level);
		int lw = p.getWidth(level), lh = p.getHeight(level);
		/* The selection in pixels of the level */
		Roi lroi = roi == null ? new Roi(0, 0, lw, lh) : PyramidTools.toLevel(roi, s[0], s[1]);
		Calibration cal = PyramidTools.levelCalibration(imp, view, level, 0, 0);
		if(!imp.getCalibration().scaled()) {
			cal.pixelWidth = cal.pixelHeight = 1;
		}
		cal.xOrigin = imp.getCalibration().xOrigin * s[0];
		cal.yOrigin = imp.getCalibration().yOrigin * s[1];
		ImageProcessor ip = imp.getProcessor();
		boolean limit = (measurements & Measurements.LIMIT) != 0 && ip.getMinThreshold() != ImageProcessor.NO_THRESHOLD;
		double lower = ip.getMinThreshold(), upper = ip.getMaxThreshold();
		boolean thresholded = ip.getMinThreshold() != ImageProcessor.NO_THRESHOLD;
		int bits = p.getBitDepth();
		boolean needHistogram = (measurements & (Measurements.MODE | Measurements.MEDIAN)) != 0;
		Stats st = new Stats();
		boolean real = bits == 32 || bits == 64; // float or double: the histogram in the range of the values
		st.histogram = needHistogram && !real ? new long[bits == 16 ? 65536 : 256] : null;
		int[] plane = PyramidTools.plane(imp, view, level);
		double[] weights = ColorProcessor.getWeightingFactors();
		Rectangle b = lroi.getBounds().intersection(new Rectangle(0, 0, lw, lh));
		/* 32 or 64-bit with mode or median: a second pass for the histogram in the range of the first */
		int passes = real && needHistogram ? 2 : 1;
		for(int pass = 1; pass <= passes; pass++) {
			boolean stats = pass == 1;
			if(pass == 2) {
				st.histogram = new long[65536];
				st.histMin = st.min;
				st.histMax = st.max;
			}
			for(int by = b.y; by < b.y + b.height; by += BLOCK) {
				for(int bx = b.x; bx < b.x + b.width; bx += BLOCK) {
					int bw = Math.min(BLOCK, b.x + b.width - bx), bh = Math.min(BLOCK, b.y + b.height - by);
					byte[] mask = mask(lroi, bx, by, bw, bh);
					if(mask == null)
						continue;
					ImageProcessor bip = PyramidView.readRegion(p, level, plane[0], plane[1], plane[2], bx, by, bw, bh, true);
					accumulate(st, bip, mask, bx, by, bits, weights, limit, lower, upper, thresholded, stats, st.histogram != null && (pass == passes));
				}
			}
		}
		write(imp, level, roi, lroi, st, cal, measurements, rt, bits);
	}

	/* The mask of the selection in the block (bx, by, bw, bh), or null if it does not cover it */
	private static byte[] mask(Roi lroi, int bx, int by, int bw, int bh) {

		byte[] m;
		java.awt.geom.Rectangle2D fb = lroi.getFloatBounds();
		if(lroi.getType() == Roi.RECTANGLE && lroi.getCornerDiameter() == 0) {
			/* The pixels with the centre inside (fractional bounds: sub-pixel selections) */
			int x0 = (int)Math.ceil(fb.getX() - 0.5 - 1e-9), x1 = (int)Math.ceil(fb.getMaxX() - 0.5 - 1e-9);
			int y0 = (int)Math.ceil(fb.getY() - 0.5 - 1e-9), y1 = (int)Math.ceil(fb.getMaxY() - 0.5 - 1e-9);
			Rectangle r = new Rectangle(x0, y0, x1 - x0, y1 - y0).intersection(new Rectangle(bx, by, bw, bh));
			if(r.isEmpty())
				return null;
			m = new byte[bw * bh];
			for(int y = r.y; y < r.y + r.height; y++)
				java.util.Arrays.fill(m, (y - by) * bw + (r.x - bx), (y - by) * bw + (r.x - bx) + r.width, (byte)255);
			return m;
		}
		if(lroi instanceof ij.gui.OvalRoi) {
			/* As OvalRoi.getMask(): the pixels with the centre inside the ellipse (also with fractional bounds) */
			double a = fb.getWidth() / 2, b2 = fb.getHeight() / 2, cx = fb.getX() + a, cy = fb.getY() + b2;
			Rectangle r = lroi.getBounds().intersection(new Rectangle(bx, by, bw, bh));
			if(r.isEmpty() || a <= 0 || b2 <= 0)
				return null;
			m = new byte[bw * bh];
			boolean any = false;
			for(int y = r.y; y < r.y + r.height; y++) {
				double yy = (y + 0.5 - cy) / b2;
				for(int x = r.x; x < r.x + r.width; x++) {
					double xx = (x + 0.5 - cx) / a;
					if(xx * xx + yy * yy <= 1.0) {
						m[(y - by) * bw + (x - bx)] = (byte)255;
						any = true;
					}
				}
			}
			return any ? m : null;
		}
		if(lroi instanceof ShapeRoi) {
			ShapeRoi part = new ShapeRoi(lroi).and(new ShapeRoi(new Roi(bx, by, bw, bh)));
			Rectangle r = part.getBounds();
			if(r.isEmpty())
				return null;
			ImageProcessor pm = part.getMask();
			m = new byte[bw * bh];
			if(pm == null) {
				for(int y = r.y; y < r.y + r.height; y++)
					for(int x = r.x; x < r.x + r.width; x++)
						if(x >= bx && y >= by && x < bx + bw && y < by + bh)
							m[(y - by) * bw + (x - bx)] = (byte)255;
				return m;
			}
			byte[] src = (byte[])pm.getPixels();
			for(int y = 0; y < r.height; y++)
				for(int x = 0; x < r.width; x++) {
					int ax = r.x + x - bx, ay = r.y + y - by;
					if(ax >= 0 && ay >= 0 && ax < bw && ay < bh && src[y * r.width + x] != 0)
						m[ay * bw + ax] = (byte)255;
				}
			return m;
		}
		FloatPolygon fp = lroi.getFloatPolygon();
		Rectangle r = lroi.getBounds();
		if(!r.intersects(new Rectangle(bx, by, bw, bh)))
			return null;
		ImageProcessor pm = new PolygonFiller(fp.xpoints, fp.ypoints, fp.npoints, -bx, -by).getMask(bw, bh);
		return (byte[])pm.getPixels();
	}

	private static void accumulate(Stats st, ImageProcessor bip, byte[] mask, int bx, int by, int bits, double[] w, boolean limit, double lower, double upper,
			boolean thresholded, boolean stats, boolean histogram) {

		int bw = bip.getWidth(), bh = bip.getHeight();
		Object px = bip.getPixels();
		double histScale = st.histMax > st.histMin ? 65536.0 / (st.histMax - st.histMin) : 0;
		for(int y = 0; y < bh; y++) {
			for(int x = 0; x < bw; x++) {
				int i = y * bw + x;
				if(mask[i] == 0)
					continue;
				double v;
				int bin = -1;
				if(px instanceof byte[] a) {
					bin = a[i] & 255;
					v = bin;
				} else if(px instanceof short[] a) {
					bin = a[i] & 0xffff;
					v = bin;
				} else if(px instanceof int[] a) {
					int c = a[i];
					bin = (int)(((c >> 16) & 255) * w[0] + ((c >> 8) & 255) * w[1] + (c & 255) * w[2] + 0.5);
					v = bin;
				} else if(px instanceof double[] a)
					v = a[i];
				else
					v = ((float[])px)[i];
				boolean inside = thresholded && bits != 24 && v >= lower && v <= upper;
				if(limit && !inside)
					continue;
				if(stats) {
					if(thresholded ? inside : v != 0)
						st.inThreshold++;
					if(!st.shifted && (bits == 32 || bits == 64) && Double.isFinite(v)) {
						st.shift = v;
						st.shifted = true;
					}
					double d = v - st.shift;
					st.n++;
					st.sum += d;
					double d2 = d * d;
					st.sum2 += d2;
					st.sum3 += d2 * d;
					st.sum4 += d2 * d2;
					if(v < st.min)
						st.min = v;
					if(v > st.max)
						st.max = v;
					double cx = bx + x + 0.5, cy = by + y + 0.5;
					st.sumX += cx;
					st.sumY += cy;
					st.sumXX += cx * cx;
					st.sumYY += cy * cy;
					st.sumXY += cx * cy;
					st.sumXV += cx * d;
					st.sumYV += cy * d;
					if(bits == 24) {
						int c = ((int[])px)[i];
						double f = (float)(((c >> 16) & 255) * w[0] + ((c >> 8) & 255) * w[1] + (c & 255) * w[2]);
						double f2 = f * f;
						st.rgb1 += f;
						st.rgb2 += f2;
						st.rgb3 += f2 * f;
						st.rgb4 += f2 * f2;
						st.rgbXV += cx * f;
						st.rgbYV += cy * f;
					}
				}
				if(histogram) {
					if(bin < 0)
						bin = Math.min(65535, Math.max(0, (int)((v - st.histMin) * histScale)));
					st.histogram[bin]++;
				}
			}
		}
	}

	/* The row of the results */
	private static void write(ImagePlus imp, int level, Roi roi, Roi lroi, Stats st, Calibration cal, int m, ResultsTable rt, int bits) {

		double pw = cal.pixelWidth, ph = cal.pixelHeight;
		rt.incrementCounter();
		String label = PyramidTools.shortTitle(imp) + (roi != null && roi.getName() != null ? ":" + roi.getName() : "");
		if((m & Measurements.LABELS) != 0)
			rt.setLabel(label, rt.size() - 1);
		long n = st.n;
		double area = n * pw * ph;
		double mean = n > 0 ? st.shift + st.sum / n : Double.NaN;
		double meanShifted = n > 0 ? st.sum / n : Double.NaN; // of v - shift (the moments)
		double var = n > 1 ? (st.sum2 - st.sum * st.sum / n) / (n - 1) : 0;
		double sd = Math.sqrt(Math.max(0, var));
		boolean signed16 = cal.isSigned16Bit();
		double offset = signed16 ? -32768 : 0;
		if((m & Measurements.AREA) != 0)
			rt.addValue("Area", area);
		if((m & Measurements.MEAN) != 0)
			rt.addValue("Mean", mean + offset);
		if((m & Measurements.STD_DEV) != 0)
			rt.addValue("StdDev", sd);
		double[] hist = histogramValues(st, bits);
		if((m & Measurements.MODE) != 0)
			rt.addValue("Mode", hist[0] + offset);
		if((m & Measurements.MIN_MAX) != 0) {
			rt.addValue("Min", st.min + offset);
			rt.addValue("Max", st.max + offset);
		}
		double xc = n > 0 ? st.sumX / n : 0, yc = n > 0 ? st.sumY / n : 0;
		if((m & Measurements.CENTROID) != 0) {
			rt.addValue("X", cal.getX(xc));
			rt.addValue("Y", cal.getY(yc, 0));
		}
		if((m & Measurements.CENTER_OF_MASS) != 0) {
			/* The sums of v: those of v - shift plus shift times the sums of the positions */
			double s1 = bits == 24 ? st.rgb1 : st.sum + n * st.shift, sx = bits == 24 ? st.rgbXV : st.sumXV + st.shift * st.sumX,
					sy = bits == 24 ? st.rgbYV : st.sumYV + st.shift * st.sumY;
			rt.addValue("XM", s1 != 0 ? cal.getX(sx / s1) : cal.getX(xc));
			rt.addValue("YM", s1 != 0 ? cal.getY(sy / s1, 0) : cal.getY(yc, 0));
		}
		double perimeter = lroi.getLength() * Math.sqrt(pw * ph);
		if(lroi.getType() == Roi.RECTANGLE)
			perimeter = 2 * (lroi.getFloatWidth() * pw + lroi.getFloatHeight() * ph);
		if((m & Measurements.PERIMETER) != 0)
			rt.addValue("Perim.", perimeter);
		if((m & Measurements.RECT) != 0) {
			java.awt.geom.Rectangle2D r = lroi.getFloatBounds();
			rt.addValue("BX", cal.getX(r.getX()));
			rt.addValue("BY", cal.getY(r.getY(), 0));
			rt.addValue("Width", r.getWidth() * pw);
			rt.addValue("Height", r.getHeight() * ph);
		}
		/* The ellipse of the same second moments and area (in pixels, as ImageJ's EllipseFitter) */
		double major = 0, minor = 0, angle = 0;
		if(n > 0) {
			double u20 = st.sumXX / n - xc * xc + 1.0 / 12, u02 = st.sumYY / n - yc * yc + 1.0 / 12, u11 = st.sumXY / n - xc * yc;
			double common = Math.sqrt((u20 - u02) * (u20 - u02) + 4 * u11 * u11);
			double l1 = (u20 + u02 + common) / 2, l2 = Math.max(0, (u20 + u02 - common) / 2);
			major = 4 * Math.sqrt(l1);
			minor = 4 * Math.sqrt(l2);
			double f = major * minor > 0 ? Math.sqrt(n / (Math.PI / 4 * major * minor)) : 1;
			major *= f;
			minor *= f;
			angle = Math.toDegrees(0.5 * Math.atan2(-2 * u11, u20 - u02));
			if(angle < 0)
				angle += 180;
		}
		double scale = Math.sqrt(pw * ph);
		if((m & Measurements.ELLIPSE) != 0) {
			rt.addValue("Major", major * scale);
			rt.addValue("Minor", minor * scale);
			rt.addValue("Angle", angle);
		}
		if((m & Measurements.SHAPE_DESCRIPTORS) != 0) {
			double circ = perimeter > 0 ? Math.min(1, 4 * Math.PI * area / (perimeter * perimeter)) : 0;
			rt.addValue("Circ.", circ);
		}
		double[] feret = lroi.getFeretValues();
		if((m & Measurements.FERET) != 0) {
			rt.addValue("Feret", feret[0] * scale);
			rt.addValue("FeretX", cal.getX(feret[3]));
			rt.addValue("FeretY", cal.getY(feret[4], 0));
			rt.addValue("FeretAngle", feret[1]);
			rt.addValue("MinFeret", feret[2] * scale);
		}
		if((m & Measurements.INTEGRATED_DENSITY) != 0) {
			rt.addValue("IntDen", area * (mean + offset));
			rt.addValue("RawIntDen", st.sum + n * st.shift + n * offset);
		}
		if((m & Measurements.MEDIAN) != 0)
			rt.addValue("Median", hist[1] + offset);
		if((m & Measurements.SKEWNESS) != 0 || (m & Measurements.KURTOSIS) != 0) {
			/* RGB: the sums of the unrounded value with the mean of the histogram, as ImageJ */
			double q2 = bits == 24 ? st.rgb2 : st.sum2, q3 = bits == 24 ? st.rgb3 : st.sum3, q4 = bits == 24 ? st.rgb4 : st.sum4;
			/* The central moments do not depend on the shift: the mean of v - shift with the sums of v - shift */
			if(bits != 24)
				mean = meanShifted;
			double mean2 = mean * mean, var0 = q2 / n - mean2, sd0 = Math.sqrt(var0);
			double skew = ((q3 - 3.0 * mean * q2) / n + 2.0 * mean * mean2) / (var0 * sd0);
			double kurt = (((q4 - 4.0 * mean * q3 + 6.0 * mean2 * q2) / n - 3.0 * mean2 * mean2) / (var0 * var0)) - 3.0;
			if((m & Measurements.SKEWNESS) != 0)
				rt.addValue("Skew", skew);
			if((m & Measurements.KURTOSIS) != 0)
				rt.addValue("Kurt", kurt);
		}
		if((m & Measurements.AREA_FRACTION) != 0)
			rt.addValue("%Area", n > 0 ? 100.0 * st.inThreshold / n : 0);
		if((m & Measurements.SHAPE_DESCRIPTORS) != 0) {
			rt.addValue("AR", minor > 0 ? major / minor : 0);
			rt.addValue("Round", major > 0 ? 4.0 * n / (Math.PI * major * major) : 0);
			/* As ImageJ: the pixel count / the area of the (integer) convex hull */
			java.awt.Polygon hull = lroi.getConvexHull();
			double hullArea = hull != null ? intPolygonArea(hull) : 0;
			rt.addValue("Solidity", hullArea > 0 ? n / hullArea : Double.NaN);
		}
		rt.addValue("Level", level);
	}

	private static double intPolygonArea(java.awt.Polygon p) {

		double a = 0;
		for(int i = 0; i < p.npoints; i++) {
			int j = i == 0 ? p.npoints - 1 : i - 1;
			a += (double)(p.xpoints[i] + p.xpoints[j]) * (p.ypoints[i] - p.ypoints[j]);
		}
		return Math.abs(a / 2.0);
	}

	private static double polygonArea(FloatPolygon p) {

		double a = 0;
		for(int i = 0; i < p.npoints; i++) {
			int j = (i + 1) % p.npoints;
			a += (double)p.xpoints[i] * p.ypoints[j] - (double)p.xpoints[j] * p.ypoints[i];
		}
		return Math.abs(a / 2);
	}

	/* Mode and median from the histogram (32-bit: the centre of the bin) */
	private static double[] histogramValues(Stats st, int bits) {

		if(st.histogram == null || st.n == 0)
			return new double[]{Double.NaN, Double.NaN};
		long[] h = st.histogram;
		int mode = 0;
		for(int i = 1; i < h.length; i++)
			if(h[i] > h[mode])
				mode = i;
		long half = (st.n + 1) / 2, c = 0;
		int median = 0;
		for(int i = 0; i < h.length; i++) {
			c += h[i];
			if(c >= half) {
				median = i;
				break;
			}
		}
		if(bits == 32 || bits == 64) {
			double binWidth = (st.histMax - st.histMin) / 65536.0;
			return new double[]{st.histMin + (mode + 0.5) * binWidth, st.histMin + (median + 0.5) * binWidth};
		}
		return new double[]{mode, median};
	}
}
