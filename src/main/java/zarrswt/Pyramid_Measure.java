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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import ij.IJ;
import ij.ImagePlus;
import ij.gui.GenericDialog;
import ij.gui.Line;
import ij.gui.PlotWindow;
import ij.gui.Roi;
import ij.gui.ShapeRoi;
import ij.measure.Calibration;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.PlugIn;
import ij.plugin.filter.Analyzer;
import ij.plugin.frame.RoiManager;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.DoubleProcessor;
import ij.process.FloatPolygon;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.ImageStatistics;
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
 * Line selections (straight, segmented, freehand): the length, the angle and the statistics of
 * the pixels of the level along the line (or under a line wider than 1), as ImageJ's Measure;
 * only the tiles under the line are read. The blocks are measured in parallel (all cores).
 * <p>
 * Macro: {@code run("Measure (Pyramid)...", "level=0");} (with "all": all ROI Manager selections)
 */
public class Pyramid_Measure implements PlugIn {

	/* The blocks: at least BLOCK_WIDTH x BLOCK_HEIGHT pixels, whole tiles (each tile is read by one block) */
	private static final int BLOCK_WIDTH = 4096, BLOCK_HEIGHT = 1024;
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
		gd.addMessage("Measurements: Analyze > Set Measurements.\nLine selections: the length and the pixels along the line.\nWithout a selection the whole image is measured.");
		gd.showDialog();
		if(gd.wasCanceled())
			return;
		int level = gd.getNextChoiceIndex();
		boolean all = hasManager && gd.getNextBoolean();
		if(hasManager)
			allRois = all;
		List<Roi> rois = new ArrayList<>();
		int skipped = 0;
		if(all) {
			for(Roi r : rm.getRoisAsArray())
				if(r.isArea() || r.isLine())
					rois.add(r);
				else
					skipped++;
		} else {
			Roi roi = imp.getRoi();
			if(roi != null && !roi.isArea() && !roi.isLine()) {
				IJ.error("Measure (Pyramid)", "Area or line selection required (or no selection: the whole image).");
				return;
			}
			rois.add(roi);
		}
		if(skipped > 0)
			IJ.log("Measure (Pyramid): " + skipped + " selections of the ROI Manager are neither areas nor lines (not measured).");
		try {
			ResultsTable rt = Analyzer.getResultsTable();
			IJ.showStatus("Measuring at level " + level + "... (Esc: cancel)");
			long t0 = System.currentTimeMillis();
			measureAll(imp, level, rois, Analyzer.getMeasurements(), rt);
			rt.show("Results");
			IJ.showStatus(String.format(Locale.ROOT, "Measured at level %d: %.1f s", level, (System.currentTimeMillis() - t0) / 1000.0));
		} catch(CanceledException e) {
			IJ.showStatus("Measure (Pyramid) canceled");
		} catch(Throwable e) {
			IJ.handleException(e);
		} finally {
			IJ.showProgress(1.0);
		}
	}

	private static final class CanceledException extends Exception {

		private static final long serialVersionUID = 1L;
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

		/** Adds the statistics of another part of the selection (with the same shift; the histogram is added separately). */
		void add(Stats o) {

			n += o.n;
			sum += o.sum;
			sum2 += o.sum2;
			sum3 += o.sum3;
			sum4 += o.sum4;
			min = Math.min(min, o.min);
			max = Math.max(max, o.max);
			sumX += o.sumX;
			sumY += o.sumY;
			sumXX += o.sumXX;
			sumYY += o.sumYY;
			sumXY += o.sumXY;
			sumXV += o.sumXV;
			sumYV += o.sumYV;
			rgb1 += o.rgb1;
			rgb2 += o.rgb2;
			rgb3 += o.rgb3;
			rgb4 += o.rgb4;
			rgbXV += o.rgbXV;
			rgbYV += o.rgbYV;
			inThreshold += o.inThreshold;
		}
	}

	/** The pixels of a block that belong to the selection (not 0), or null if there are none. */
	private interface Mask {

		byte[] get(int bx, int by, int bw, int bh);
	}

	/** The image, the level and the settings (read once, used by all threads). */
	private static final class Source {

		final ImagePlus imp;
		final TiledPyramid p;
		final int level, width, height, bits, measurements;
		final int[] plane;
		final double[] scale, weights;
		final Calibration cal;
		final ImageProcessor overview;
		final double lower, upper;
		final boolean thresholded, limit;

		Source(ImagePlus imp, int level, int measurements) {

			this.imp = imp;
			this.level = level;
			this.measurements = measurements;
			PyramidView view = PyramidTools.viewOf(imp, false);
			p = view.getPyramid();
			scale = PyramidTools.scale(view, level);
			width = p.getWidth(level);
			height = p.getHeight(level);
			bits = p.getBitDepth();
			cal = PyramidTools.levelCalibration(imp, view, level, 0, 0);
			if(!imp.getCalibration().scaled())
				cal.pixelWidth = cal.pixelHeight = 1;
			cal.xOrigin = imp.getCalibration().xOrigin * scale[0];
			cal.yOrigin = imp.getCalibration().yOrigin * scale[1];
			plane = PyramidTools.plane(imp, view, level);
			weights = ColorProcessor.getWeightingFactors();
			overview = imp.getProcessor();
			lower = overview.getMinThreshold();
			upper = overview.getMaxThreshold();
			thresholded = lower != ImageProcessor.NO_THRESHOLD;
			limit = (measurements & Measurements.LIMIT) != 0 && thresholded;
		}
	}

	/**
	 * Measures a selection drawn on the overview (null: the whole image) at a level; adds a
	 * row to rt. Area and line selections.
	 */
	public static void measure(ImagePlus imp, int level, Roi roi, int measurements, ResultsTable rt) throws Exception {

		measureAll(imp, level, Arrays.asList(roi), measurements, rt);
	}

	/** Measures selections drawn on the overview (null: the whole image) at a level; adds a row to rt for each. */
	public static void measureAll(ImagePlus imp, int level, List<Roi> rois, int measurements, ResultsTable rt) throws Exception {

		for(Roi roi : rois)
			if(roi != null && !roi.isArea() && !roi.isLine())
				throw new IllegalArgumentException("Area or line selection required: " + roi.getTypeAsString());
		Source src = new Source(imp, level, measurements);
		IJ.resetEscape();
		long blockBytes = (long)blockWidth(src) * blockHeight(src) * (2 * Math.max(1, src.bits / 8) + 1);
		long free = IJ.maxMemory() - IJ.currentMemory();
		int threads = (int)Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), free / blockBytes / 2));
		/* Tiles larger than a block (e.g. an image in one chunk) are read by several blocks: not at the same time */
		if((long)src.p.getTileWidth(level) * src.p.getTileHeight(level) > 4L * BLOCK_WIDTH * BLOCK_WIDTH)
			threads = 1;
		ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
			Thread t = new Thread(r, "Measure (Pyramid)");
			t.setDaemon(true);
			return t;
		});
		try {
			for(int i = 0; i < rois.size(); i++) {
				Roi roi = rois.get(i);
				if(rois.size() > 1)
					IJ.showStatus("Measuring " + (i + 1) + "/" + rois.size() + " at level " + level);
				double p0 = (double)i / rois.size(), p1 = (i + 1.0) / rois.size();
				if(roi != null && roi.isLine())
					measureLine(src, roi, rt, pool, p0, p1);
				else
					measureArea(src, roi, rt, pool, p0, p1);
			}
		} finally {
			pool.shutdownNow();
		}
	}

	private static void measureArea(Source src, Roi roi, ResultsTable rt, ExecutorService pool, double p0, double p1) throws Exception {

		/* The selection in pixels of the level */
		Roi lroi = roi == null ? new Roi(0, 0, src.width, src.height) : PyramidTools.toLevel(roi, src.scale[0], src.scale[1]);
		Stats st = collect(src, lroi.getBounds(), (bx, by, bw, bh) -> mask(lroi, bx, by, bw, bh), pool, p0, p1);
		write(src.imp, src.level, roi, lroi, st, src.cal, src.measurements, rt, src.bits);
	}

	private static int blockWidth(Source src) {

		return blockSize(src.p.getTileWidth(src.level), BLOCK_WIDTH);
	}

	private static int blockHeight(Source src) {

		return blockSize(src.p.getTileHeight(src.level), BLOCK_HEIGHT);
	}

	/* A multiple of the tile size */
	private static int blockSize(int tile, int min) {

		return tile > BLOCK_WIDTH ? BLOCK_WIDTH : (min + tile - 1) / tile * tile;
	}

	/** Waits for the results in order, with the progress from p0 to p1; Esc cancels. */
	private static <T> List<T> results(List<Future<T>> futures, double p0, double p1) throws Exception {

		List<T> list = new ArrayList<>();
		try {
			for(int i = 0; i < futures.size(); i++) {
				list.add(futures.get(i).get());
				if(IJ.escapePressed())
					throw new CanceledException();
				IJ.showProgress(Math.min(0.999, p0 + (p1 - p0) * (i + 1) / futures.size()));
			}
		} catch(ExecutionException e) {
			throw e.getCause() instanceof Exception ex ? ex : e;
		} finally {
			for(Future<T> f : futures)
				f.cancel(true);
		}
		return list;
	}

	/** The statistics of the pixels of a mask within bounds (in pixels of the level): blocks in parallel. */
	private static Stats collect(Source src, Rectangle bounds, Mask mask, ExecutorService pool, double p0, double p1) throws Exception {

		int bits = src.bits;
		boolean needHistogram = (src.measurements & (Measurements.MODE | Measurements.MEDIAN)) != 0;
		boolean real = bits == 32 || bits == 64; // float or double: the histogram in the range of the values
		Rectangle b = bounds.intersection(new Rectangle(0, 0, src.width, src.height));
		Stats st = new Stats();
		st.histogram = needHistogram ? new long[real || bits == 16 ? 65536 : 256] : null;
		if(b.isEmpty())
			return st;
		st.shift = real ? shift(src, b) : 0;
		/* The blocks, aligned to the tiles */
		int blockW = blockWidth(src), blockH = blockHeight(src);
		List<Rectangle> blocks = new ArrayList<>();
		for(int y = b.y / blockH * blockH; y < b.y + b.height; y += blockH)
			for(int x = b.x / blockW * blockW; x < b.x + b.width; x += blockW)
				blocks.add(new Rectangle(x, y, blockW, blockH).intersection(b));
		/* 32 or 64-bit with mode or median: a second pass for the histogram in the range of the first */
		int passes = real && needHistogram ? 2 : 1;
		for(int pass = 1; pass <= passes; pass++) {
			boolean stats = pass == 1, histogram = needHistogram && pass == passes;
			if(pass == 2) {
				st.histMin = st.min;
				st.histMax = st.max;
			}
			List<Future<Stats>> futures = new ArrayList<>();
			for(Rectangle r : blocks)
				futures.add(pool.submit(() -> {
					byte[] m = mask.get(r.x, r.y, r.width, r.height);
					if(m == null)
						return null;
					ImageProcessor bip = PyramidView.readRegion(src.p, src.level, src.plane[0], src.plane[1], src.plane[2], r.x, r.y, r.width, r.height, false);
					Stats part = new Stats();
					part.shift = st.shift;
					part.histMin = st.histMin;
					part.histMax = st.histMax;
					part.histogram = histogram ? new long[st.histogram.length] : null;
					if(bits == 8 || bits == 16)
						accumulateInt(part, bip.getPixels(), r, m, src);
					else
						accumulate(part, bip, m, r.x, r.y, src, stats);
					if(part.histogram != null) {
						/* Counts: added in any order */
						synchronized(st.histogram) {
							for(int i = 0; i < part.histogram.length; i++)
								st.histogram[i] += part.histogram[i];
						}
						part.histogram = null;
					}
					return part;
				}));
			double d = (p1 - p0) / passes;
			List<Stats> parts = results(futures, p0 + (pass - 1) * d, p0 + pass * d);
			/* In the order of the blocks: the same rounding in each run */
			if(stats)
				for(Stats part : parts)
					if(part != null)
						st.add(part);
		}
		return st;
	}

	/* 32 and 64-bit: a value near those of the selection (the mean of the overview, see Stats.shift) */
	private static double shift(Source src, Rectangle b) {

		int w = src.overview.getWidth(), h = src.overview.getHeight();
		int x0 = (int)Math.min(w - 1, b.x / src.scale[0]), y0 = (int)Math.min(h - 1, b.y / src.scale[1]);
		int x1 = (int)Math.min(w, Math.max(x0 + 1, Math.ceil((b.x + b.width) / src.scale[0])));
		int y1 = (int)Math.min(h, Math.max(y0 + 1, Math.ceil((b.y + b.height) / src.scale[1])));
		int sx = Math.max(1, (x1 - x0) / 256), sy = Math.max(1, (y1 - y0) / 256);
		Object px = src.overview.getPixels();
		double sum = 0;
		long n = 0;
		for(int y = y0; y < y1; y += sy)
			for(int x = x0; x < x1; x += sx) {
				double v = px instanceof double[] a ? a[y * w + x] : src.overview.getf(x, y);
				if(Double.isFinite(v)) {
					sum += v;
					n++;
				}
			}
		return n > 0 && Double.isFinite(sum) ? sum / n : 0;
	}

	/**
	 * A line selection, as ImageJ's Measure (Analyzer.measureLength()): the statistics of the pixels
	 * along the line, or under a line wider than 1 pixel (of the overview), the length and the angle.
	 */
	private static void measureLine(Source src, Roi roi, ResultsTable rt, ExecutorService pool, double p0, double p1) throws Exception {

		/* The line in pixels of the level. The coordinates of lines are those of the pixel centres (integer: the centre). */
		FloatPolygon fp = null;
		double[] x, y;
		if(roi instanceof Line l) {
			x = new double[]{l.x1d, l.x2d};
			y = new double[]{l.y1d, l.y2d};
		} else {
			fp = roi.getFloatPolygon();
			x = new double[fp.npoints];
			y = new double[fp.npoints];
			for(int i = 0; i < x.length; i++) {
				x[i] = fp.xpoints[i];
				y[i] = fp.ypoints[i];
			}
		}
		for(int i = 0; i < x.length; i++) {
			x[i] = (x[i] + 0.5) * src.scale[0] - 0.5;
			y[i] = (y[i] + 0.5) * src.scale[1] - 0.5;
		}
		int m = src.measurements;
		ImageStatistics stats;
		if((m & (Measurements.AREA | Measurements.MEAN | Measurements.STD_DEV | Measurements.MODE | Measurements.MIN_MAX | Measurements.MEDIAN
				| Measurements.INTEGRATED_DENSITY | Measurements.CENTER_OF_MASS | Measurements.SKEWNESS | Measurements.KURTOSIS | Measurements.AREA_FRACTION)) == 0)
			stats = new ImageStatistics(); // only the length: no pixels are read
		else if(Math.round(roi.getStrokeWidth()) > 1) {
			double half = roi.getStrokeWidth() * Math.sqrt(src.scale[0] * src.scale[1]) / 2;
			List<double[][]> pieces = wideLine(x, y, half);
			double bx0 = Double.MAX_VALUE, by0 = Double.MAX_VALUE, bx1 = -Double.MAX_VALUE, by1 = -Double.MAX_VALUE;
			for(double[][] q : pieces)
				for(int i = 0; i < q[0].length; i++) {
					bx0 = Math.min(bx0, q[0][i]);
					bx1 = Math.max(bx1, q[0][i]);
					by0 = Math.min(by0, q[1][i]);
					by1 = Math.max(by1, q[1][i]);
				}
			Rectangle b = new Rectangle();
			if(!pieces.isEmpty())
				b.setFrameFromDiagonal(Math.floor(bx0), Math.floor(by0), Math.ceil(bx1), Math.ceil(by1));
			Stats st = collect(src, b, (bx, by, bw, bh) -> {
				byte[] mask = null;
				for(double[][] q : pieces)
					mask = fillConvex(q[0], q[1], mask, bx, by, bw, bh);
				return mask;
			}, pool, p0, p1);
			stats = statistics(st, src);
		} else {
			double[] values = profile(src, x, y, pool, p0, p1);
			if(values.length == 0) {
				stats = new ImageStatistics(); // all pixels outside of the threshold
				stats.mean = stats.umean = stats.stdDev = stats.dmode = stats.min = stats.max = stats.median = Double.NaN;
			} else {
				ImageProcessor vp = src.bits == 64 ? new DoubleProcessor(values.length, 1, values) : new FloatProcessor(values.length, 1, values);
				stats = ImageStatistics.getStatistics(vp,
						Measurements.AREA + Measurements.MEAN + Measurements.STD_DEV + Measurements.MODE + Measurements.MIN_MAX + Measurements.MEDIAN, src.cal);
			}
		}
		if(src.limit) {
			stats.lowerThreshold = src.lower;
			stats.upperThreshold = src.upper;
		}
		/* The length and the positions: the line on the overview with the pixel size of the level (the same length as at the overview) */
		Calibration cal = src.cal.copy();
		cal.pixelWidth *= src.scale[0];
		cal.pixelHeight *= src.scale[1];
		cal.xOrigin /= src.scale[0];
		cal.yOrigin /= src.scale[1];
		ImagePlus dummy = new ImagePlus(PyramidTools.shortTitle(src.imp), new ByteProcessor(1, 1));
		dummy.setCalibration(cal);
		Roi line = (Roi)roi.clone();
		line.setImage(dummy);
		if(line instanceof Line l && (m & Measurements.CENTROID) != 0) {
			stats.xCentroid = cal.getX((l.x1d + l.x2d) / 2);
			stats.yCentroid = cal.getY((l.y1d + l.y2d) / 2, 0);
		}
		new Analyzer(dummy, m & ~(Measurements.LABELS | Measurements.STACK_POSITION), rt).saveResults(stats, line);
		if((m & Measurements.LABELS) != 0)
			rt.setLabel(label(src.imp, roi), rt.size() - 1);
		/* The calibrated length is the same at all levels: also the length in pixels of the level */
		Calibration pixels = new Calibration();
		pixels.pixelWidth = src.scale[0];
		pixels.pixelHeight = src.scale[1];
		ImagePlus uncalibrated = new ImagePlus("", new ByteProcessor(1, 1));
		uncalibrated.setCalibration(pixels);
		line.setImage(uncalibrated);
		rt.addValue("Length (px)", line.getLength());
		rt.addValue("Level", src.level);
	}

	/**
	 * The values along a line at the level: the positions of ImageJ's ProfilePlot (a straight line:
	 * ImageProcessor.getLine(), a segmented or freehand line: steps of one pixel), interpolated as set in
	 * Edit > Options > Plots. Only the tiles under the line are read, in parallel. Positions outside of the
	 * image, and with "Limit to threshold" values outside of the threshold, are left out.
	 */
	private static double[] profile(Source src, double[] x, double[] y, ExecutorService pool, double p0, double p1) throws Exception {

		double[][] pos = x.length == 2 ? linePositions(x, y) : polylinePositions(x, y);
		int n = pos[0].length, w = src.width, h = src.height;
		boolean interpolate = PlotWindow.interpolate;
		int k = interpolate ? 4 : 1;
		/* The pixels needed (4 neighbours of a position, or the nearest one), by tile */
		int tw = src.p.getTileWidth(src.level), th = src.p.getTileHeight(src.level);
		double[] v = new double[n * k];
		boolean[] outside = new boolean[n];
		Map<Long, int[]> count = new LinkedHashMap<>();
		int[] xs = new int[n * k], ys = new int[n * k];
		for(int i = 0; i < n; i++) {
			double px = pos[0][i], py = pos[1][i];
			int ix = (int)(interpolate ? Math.floor(px) : Math.round(px)), iy = (int)(interpolate ? Math.floor(py) : Math.round(py));
			outside[i] = interpolate ? px < -1 || py < -1 || px >= w || py >= h : ix < 0 || iy < 0 || ix >= w || iy >= h;
			if(outside[i])
				continue;
			for(int j = 0; j < k; j++) {
				int q = i * k + j;
				xs[q] = Math.max(0, Math.min(w - 1, ix + (j & 1)));
				ys[q] = Math.max(0, Math.min(h - 1, iy + (j >> 1)));
				count.computeIfAbsent((long)(ys[q] / th) << 32 | xs[q] / tw, t -> new int[1])[0]++;
			}
		}
		Map<Long, int[]> pixels = new LinkedHashMap<>();
		for(var e : count.entrySet()) {
			pixels.put(e.getKey(), new int[e.getValue()[0]]);
			e.getValue()[0] = 0;
		}
		for(int q = 0; q < v.length; q++) {
			if(outside[q / k])
				continue;
			long t = (long)(ys[q] / th) << 32 | xs[q] / tw;
			pixels.get(t)[count.get(t)[0]++] = q;
		}
		float[] table = src.bits == 8 || src.bits == 16 ? src.imp.getCalibration().getCTable() : null;
		boolean[] in = new boolean[v.length]; // the raw value is within the threshold
		List<Future<Void>> futures = new ArrayList<>();
		for(var e : pixels.entrySet())
			futures.add(pool.submit(() -> {
				Tile tile = src.p.readTile(src.level, src.plane[0], src.plane[1], src.plane[2], (int)(long)e.getKey(), (int)(e.getKey() >> 32));
				for(int q : e.getValue()) {
					int i = (ys[q] - tile.y) * tile.width + xs[q] - tile.x;
					double raw = value(tile.pixels, i, src.weights);
					in[q] = raw >= src.lower && raw <= src.upper;
					v[q] = table != null && raw < table.length ? table[(int)raw] : raw;
				}
				return null;
			}));
		results(futures, p0, p1);
		double[] values = new double[n];
		int c = 0;
		for(int i = 0; i < n; i++) {
			if(outside[i])
				continue;
			if(!interpolate) {
				if(!src.limit || src.bits == 24 || in[i])
					values[c++] = v[i];
				continue;
			}
			double fx = pos[0][i] - Math.floor(pos[0][i]), fy = pos[1][i] - Math.floor(pos[1][i]);
			int q = i * 4;
			if(src.limit && src.bits != 24 && !in[q + (fx >= 0.5 ? 1 : 0) + (fy >= 0.5 ? 2 : 0)])
				continue; // the nearest pixel
			double a = v[q] + fx * (v[q + 1] - v[q]), b = v[q + 2] + fx * (v[q + 3] - v[q + 2]);
			values[c++] = a + fy * (b - a);
		}
		return Arrays.copyOf(values, c);
	}

	private static double value(Object px, int i, double[] w) {

		if(px instanceof byte[] a)
			return a[i] & 255;
		if(px instanceof short[] a)
			return a[i] & 0xffff;
		if(px instanceof int[] a)
			return (float)(((a[i] >> 16) & 255) * w[0] + ((a[i] >> 8) & 255) * w[1] + (a[i] & 255) * w[2]);
		if(px instanceof double[] a)
			return a[i];
		return ((float[])px)[i];
	}

	/* As ImageProcessor.getLine() */
	private static double[][] linePositions(double[] x, double[] y) {

		double dx = x[1] - x[0], dy = y[1] - y[0];
		int n = (int)Math.round(Math.sqrt(dx * dx + dy * dy));
		double[][] p = new double[2][n + 1];
		double xinc = n > 0 ? dx / n : 0, yinc = n > 0 ? dy / n : 0, rx = x[0], ry = y[0];
		for(int i = 0; i <= n; i++) {
			p[0][i] = rx;
			p[1][i] = ry;
			/* Added up as in ImageJ: the same pixel if a position is halfway between two */
			rx += xinc;
			ry += yinc;
		}
		return p;
	}

	/* As ProfilePlot.getIrregularProfile(): steps of 0.01 pixel, a position when the distance to the last one is 1 */
	private static double[][] polylinePositions(double[] px, double[] py) {

		double inc = 0.01, lastx = 0, lasty = 0;
		double[][] p = new double[2][1024];
		int n = 0;
		for(int i = 1; i < px.length; i++) {
			double dx = px[i] - px[i - 1], dy = py[i] - py[i - 1];
			double distance = Math.sqrt(dx * dx + dy * dy);
			if(distance == 0)
				continue;
			double xinc = dx * inc / distance, yinc = dy * inc / distance;
			int steps = Math.max(1, (int)(distance / inc));
			for(int k = 0; k < steps; k++) {
				double x = px[i - 1] + k * xinc, y = py[i - 1] + k * yinc;
				double ex = x - lastx, ey = y - lasty;
				if(n == 0 || Math.sqrt(ex * ex + ey * ey) >= 1.0 - inc / 2.0) {
					if(n == p[0].length) {
						p[0] = Arrays.copyOf(p[0], 2 * n);
						p[1] = Arrays.copyOf(p[1], 2 * n);
					}
					p[0][n] = lastx = x;
					p[1][n++] = lasty = y;
				}
			}
		}
		return new double[][]{Arrays.copyOf(p[0], n), Arrays.copyOf(p[1], n)};
	}

	/* The area of a wide line: a rectangle for each segment and triangles at the bends (pixel areas: the centre of pixel 0 is 0.5) */
	private static List<double[][]> wideLine(double[] x, double[] y, double half) {

		List<double[][]> pieces = new ArrayList<>();
		double nx0 = 0, ny0 = 0;
		for(int i = 1; i < x.length; i++) {
			double ax = x[i - 1] + 0.5, ay = y[i - 1] + 0.5, bx = x[i] + 0.5, by = y[i] + 0.5;
			double l = Math.hypot(bx - ax, by - ay);
			if(l == 0)
				continue;
			double nx = -(by - ay) / l * half, ny = (bx - ax) / l * half;
			if(!pieces.isEmpty()) {
				pieces.add(new double[][]{{ax, ax + nx0, ax + nx}, {ay, ay + ny0, ay + ny}});
				pieces.add(new double[][]{{ax, ax - nx0, ax - nx}, {ay, ay - ny0, ay - ny}});
			}
			pieces.add(new double[][]{{ax + nx, bx + nx, bx - nx, ax - nx}, {ay + ny, by + ny, by - ny, ay - ny}});
			nx0 = nx;
			ny0 = ny;
		}
		return pieces;
	}

	/* Adds the pixels of the block with the centre in a convex polygon to the mask (null: no pixels yet) */
	private static byte[] fillConvex(double[] px, double[] py, byte[] mask, int bx, int by, int bw, int bh) {

		double y0 = Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
		for(double v : py) {
			y0 = Math.min(y0, v);
			y1 = Math.max(y1, v);
		}
		int r0 = Math.max(by, (int)Math.ceil(y0 - 0.5)), r1 = Math.min(by + bh, (int)Math.ceil(y1 - 0.5));
		for(int r = r0; r < r1; r++) {
			double yc = r + 0.5, xl = Double.MAX_VALUE, xr = -Double.MAX_VALUE;
			for(int i = 0, j = px.length - 1; i < px.length; j = i++) {
				if(py[i] <= yc == py[j] <= yc)
					continue;
				double xc = px[i] + (yc - py[i]) * (px[j] - px[i]) / (py[j] - py[i]);
				xl = Math.min(xl, xc);
				xr = Math.max(xr, xc);
			}
			int c0 = Math.max(bx, (int)Math.ceil(xl - 0.5)), c1 = Math.min(bx + bw, (int)Math.ceil(xr - 0.5));
			if(c1 <= c0)
				continue;
			if(mask == null)
				mask = new byte[bw * bh];
			Arrays.fill(mask, (r - by) * bw + c0 - bx, (r - by) * bw + c1 - bx, (byte)255);
		}
		return mask;
	}

	/* The statistics in the form of ImageJ */
	private static ImageStatistics statistics(Stats st, Source src) {

		ImageStatistics s = new ImageStatistics();
		double offset = src.cal.isSigned16Bit() ? -32768 : 0;
		long n = st.n;
		double[] hist = histogramValues(st, src.bits), moments = moments(st, src.bits);
		s.longPixelCount = n;
		s.pixelCount = (int)Math.min(Integer.MAX_VALUE, n);
		s.area = n * src.cal.pixelWidth * src.cal.pixelHeight;
		s.mean = s.umean = n > 0 ? st.shift + st.sum / n + offset : Double.NaN;
		s.stdDev = Math.sqrt(Math.max(0, n > 1 ? (st.sum2 - st.sum * st.sum / n) / (n - 1) : 0));
		s.min = n > 0 ? st.min + offset : Double.NaN;
		s.max = n > 0 ? st.max + offset : Double.NaN;
		s.dmode = hist[0] + offset;
		s.median = hist[1] + offset;
		s.skewness = moments[0];
		s.kurtosis = moments[1];
		s.areaFraction = n > 0 ? 100.0 * st.inThreshold / n : 0;
		s.xCentroid = n > 0 ? src.cal.getX(st.sumX / n) : Double.NaN;
		s.yCentroid = n > 0 ? src.cal.getY(st.sumY / n, 0) : Double.NaN;
		double[] c = centerOfMass(st, src.bits);
		s.xCenterOfMass = src.cal.getX(c[0]);
		s.yCenterOfMass = src.cal.getY(c[1], 0);
		return s;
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
		m = (byte[])pm.getPixels();
		for(byte v : m)
			if(v != 0)
				return m;
		return null; // the block is not read
	}

	/**
	 * 8 and 16-bit: the sums of the values from a histogram, those of the positions by rows (much
	 * faster than accumulate(); the sums are exact integers, so the results are the same).
	 */
	private static void accumulateInt(Stats st, Object px, Rectangle r, byte[] mask, Source src) {

		byte[] px8 = px instanceof byte[] a ? a : null;
		short[] px16 = px8 == null ? (short[])px : null;
		int[] h = new int[px8 != null ? 256 : 65536];
		/* The range counted: all values, or those of the threshold */
		int lo = 0, hi = h.length - 1;
		if(src.limit) {
			lo = (int)Math.max(lo, Math.ceil(src.lower));
			hi = (int)Math.min(hi, Math.floor(src.upper));
		}
		int min = Integer.MAX_VALUE, max = -1;
		for(int y = 0; y < r.height; y++) {
			int row = y * r.width;
			long n = 0, sx = 0, sxx = 0, sv = 0, sxv = 0; // x: in the block
			for(int x = 0; x < r.width; x++) {
				if(mask[row + x] == 0)
					continue;
				int v = px8 != null ? px8[row + x] & 255 : px16[row + x] & 0xffff;
				if(v < lo || v > hi)
					continue;
				h[v]++;
				if(v < min)
					min = v;
				if(v > max)
					max = v;
				n++;
				sx += x;
				sxx += (long)x * x;
				sv += v;
				sxv += (long)x * v;
			}
			if(n == 0)
				continue;
			double x0 = r.x + 0.5, cy = r.y + y + 0.5;
			double rowX = sx + n * x0;
			st.n += n;
			st.sumX += rowX;
			st.sumY += n * cy;
			st.sumXX += sxx + 2 * x0 * sx + n * x0 * x0;
			st.sumYY += n * cy * cy;
			st.sumXY += rowX * cy;
			st.sumXV += sxv + x0 * sv;
			st.sumYV += cy * sv;
		}
		if(st.n == 0)
			return;
		st.min = min;
		st.max = max;
		for(int v = min; v <= max; v++) {
			if(h[v] == 0)
				continue;
			double c = h[v], d = v, d2 = d * d;
			st.sum += c * d;
			st.sum2 += c * d2;
			st.sum3 += c * (d2 * d);
			st.sum4 += c * (d2 * d2);
			if(src.thresholded ? v >= src.lower && v <= src.upper : v != 0)
				st.inThreshold += h[v];
			if(st.histogram != null)
				st.histogram[v] += h[v];
		}
	}

	/* RGB, 32 and 64-bit */
	private static void accumulate(Stats st, ImageProcessor bip, byte[] mask, int bx, int by, Source src, boolean stats) {

		int bits = src.bits;
		double[] w = src.weights;
		double lower = src.lower, upper = src.upper;
		boolean limit = src.limit, thresholded = src.thresholded, histogram = st.histogram != null;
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
				if(px instanceof int[] a) {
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
		if((m & Measurements.LABELS) != 0)
			rt.setLabel(label(imp, roi), rt.size() - 1);
		long n = st.n;
		double area = n * pw * ph;
		double mean = n > 0 ? st.shift + st.sum / n : Double.NaN;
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
			double[] c = centerOfMass(st, bits);
			rt.addValue("XM", cal.getX(c[0]));
			rt.addValue("YM", cal.getY(c[1], 0));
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
			if(angle > 180 - 1e-9)
				angle = 0; // the same direction (rounding)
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
			double[] moments = moments(st, bits);
			if((m & Measurements.SKEWNESS) != 0)
				rt.addValue("Skew", moments[0]);
			if((m & Measurements.KURTOSIS) != 0)
				rt.addValue("Kurt", moments[1]);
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

	private static String label(ImagePlus imp, Roi roi) {

		return PyramidTools.shortTitle(imp) + (roi != null && roi.getName() != null ? ":" + roi.getName() : "");
	}

	/* In pixels of the level */
	private static double[] centerOfMass(Stats st, int bits) {

		/* The sums of v: those of v - shift plus shift times the sums of the positions */
		double s1 = bits == 24 ? st.rgb1 : st.sum + st.n * st.shift, sx = bits == 24 ? st.rgbXV : st.sumXV + st.shift * st.sumX,
				sy = bits == 24 ? st.rgbYV : st.sumYV + st.shift * st.sumY;
		if(s1 != 0)
			return new double[]{sx / s1, sy / s1};
		return new double[]{st.n > 0 ? st.sumX / st.n : 0, st.n > 0 ? st.sumY / st.n : 0};
	}

	/* Skewness and kurtosis */
	private static double[] moments(Stats st, int bits) {

		long n = st.n;
		/* RGB: the sums of the unrounded value with the mean of the histogram, as ImageJ */
		double q2 = bits == 24 ? st.rgb2 : st.sum2, q3 = bits == 24 ? st.rgb3 : st.sum3, q4 = bits == 24 ? st.rgb4 : st.sum4;
		/* The central moments do not depend on the shift: the mean of v - shift with the sums of v - shift */
		double mean = n > 0 ? st.sum / n : Double.NaN;
		double mean2 = mean * mean, var0 = q2 / n - mean2, sd0 = Math.sqrt(var0);
		double skew = ((q3 - 3.0 * mean * q2) / n + 2.0 * mean * mean2) / (var0 * sd0);
		double kurt = (((q4 - 4.0 * mean * q3 + 6.0 * mean2 * q2) / n - 3.0 * mean2 * mean2) / (var0 * var0)) - 3.0;
		return new double[]{skew, kurt};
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
