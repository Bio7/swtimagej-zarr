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
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import ij.IJ;
import ij.ImagePlus;
import ij.gui.DialogListener;
import ij.gui.GenericDialog;
import ij.gui.ImageRoi;
import ij.gui.Overlay;
import ij.gui.Roi;
import ij.measure.Calibration;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.PlugIn;
import ij.plugin.RoiScaler;
import ij.plugin.filter.Analyzer;
import ij.plugin.filter.ParticleAnalyzer;
import ij.process.AutoThresholder;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.ImageProcessor;
import ij.process.ImageStatistics;
import ij.util.Tools;

/**
 * Analyze > Analyze Particles (Pyramid): the particle analysis of a finer level of a
 * pyramid image (e.g. the full resolution), block by block, with the threshold set on
 * the image (the overview: the pixel values of all levels are the same). The blocks
 * overlap; a particle is counted in the block that contains its centroid, so particles
 * on block borders are counted once and whole. Particles that reach the end of the
 * overlap (larger than the overlap) are not counted, their number is reported. The blocks are analysed in parallel with ImageJ's particle analyzer
 * (measurements of Analyze > Set Measurements); the results are in one table, with
 * positions in the whole image, and the outlines are shown on the image.
 * <p>
 * <p>
 * RGB images: each block is converted to 8-bit (gray as Image > Type > 8-bit, a color channel
 * or hue, saturation or brightness) and thresholded with a fixed range: set by hand or computed
 * once with an automatic method from the converted overview, so all blocks use the same
 * threshold. Intensity measurements (mean etc.) are of the converted 8-bit values. The preview
 * shows the thresholded pixels of the overview in red.
 * <p>
 * Macro: {@code run("Analyze Particles (Pyramid)...", "level=0 size=0-Infinity circularity=0.00-1.00 block=4096 overlap=256 show display summarize");}
 * <br>
 * RGB: {@code run("Analyze Particles (Pyramid)...", "convert=Gray method=Otsu objects=Darker lower=0 upper=128 level=0 ...");}
 */
public class Pyramid_Particles implements PlugIn {

	private static String sizeRange = "0-Infinity", circRange = "0.00-1.00";
	private static int blockSize = 4096, overlap = 256;
	private static boolean exclude, holes, show = true, display = true, summarize = true;
	/* RGB: the conversion to 8-bit, the threshold method, darker objects, the manual range */
	public static final String[] CONVERSIONS = {"Gray", "Red", "Green", "Blue", "Hue", "Saturation", "Brightness"};
	public static final String MANUAL = "Manual";
	private static final String[] OBJECTS = {"Darker than background", "Brighter than background"};
	private static int convert, method;
	private static boolean darker = true;
	private static int manualLower = 0, manualUpper = 128;

	/** A particle that is kept: its values and outline (in pixels of the level). */
	private static final class Particle {

		final double[] values;
		final Roi roi;

		Particle(double[] values, Roi roi) {

			this.values = values;
			this.roi = roi;
		}
	}

	@Override
	public void run(String arg) {

		ImagePlus imp = IJ.getImage();
		PyramidView view = PyramidTools.viewOf(imp, true);
		if(view == null)
			return;
		TiledPyramid p = view.getPyramid();
		boolean rgb = p.getBitDepth() == 24;
		ImageProcessor ip = imp.getProcessor();
		double lower = ip.getMinThreshold(), upper = ip.getMaxThreshold();
		if(!rgb && lower == ImageProcessor.NO_THRESHOLD) {
			IJ.error("Analyze Particles (Pyramid)", "Set a threshold on the image first (Image > Adjust > Threshold).\nIt is used for the finer levels.");
			return;
		}
		int overviewLevel = view.getOverviewLevel();
		java.awt.geom.Rectangle2D r = PyramidTools.region(imp);
		List<String> labels = new ArrayList<>();
		for(int l = 0; l <= overviewLevel; l++) {
			int[] lr = PyramidTools.levelRegion(view, l, r);
			labels.add(String.format(Locale.ROOT, "%d: %d x %d", l, lr[2], lr[3]));
		}
		String unit = imp.getCalibration().scaled() ? imp.getCalibration().getUnit() : "pixel";
		PyramidTools.levelOption(labels);
		GenericDialog gd = new GenericDialog("Analyze Particles (Pyramid)");
		String region = "Region: " + (imp.getRoi() != null && imp.getRoi().isArea() ? "the selection" : "the whole image");
		String[] methods = null;
		RgbPreview preview = null;
		if(rgb) {
			String[] auto = AutoThresholder.getMethods();
			methods = new String[auto.length + 1];
			methods[0] = MANUAL;
			System.arraycopy(auto, 0, methods, 1, auto.length);
			method = Math.max(0, Math.min(methods.length - 1, method));
			gd.addMessage("RGB: each block is converted to 8-bit and thresholded. " + region);
			gd.addChoice("Convert:", CONVERSIONS, CONVERSIONS[convert]);
			gd.addChoice("Method:", methods, methods[method]);
			gd.addChoice("Objects:", OBJECTS, OBJECTS[darker ? 0 : 1]);
			gd.addSlider("Lower:", 0, 255, manualLower);
			gd.addSlider("Upper:", 0, 255, manualUpper);
			gd.addCheckbox("Preview threshold (red)", true);
			preview = new RgbPreview(imp, methods);
			gd.addDialogListener(preview);
		} else
			gd.addMessage("Threshold: " + IJ.d2s(lower, 2) + " - " + IJ.d2s(upper, 2) + ". " + region);
		gd.addChoice("Level:", labels.toArray(new String[0]), labels.get(0));
		gd.addStringField("Size (" + unit + "^2):", sizeRange, 12);
		gd.addStringField("Circularity:", circRange, 12);
		gd.addNumericField("Block size:", blockSize, 0, 6, "pixels of the level");
		gd.addNumericField("Overlap:", overlap, 0, 6, "pixels (> particle diameter)");
		gd.addCheckbox("Exclude on image edges", exclude);
		gd.addCheckbox("Include holes", holes);
		gd.addCheckbox("Show outlines on the image", show);
		gd.addCheckbox("Display results", display);
		gd.addCheckbox("Summarize", summarize);
		if(!imp.getCalibration().scaled())
			gd.addMessage("Sizes in pixels of the level (the image is not calibrated).");
		if(preview != null)
			preview.update(convert, method, darker, manualLower, manualUpper, true);
		gd.showDialog();
		if(preview != null)
			preview.remove();
		if(gd.wasCanceled())
			return;
		if(rgb) {
			convert = gd.getNextChoiceIndex();
			method = gd.getNextChoiceIndex();
			darker = gd.getNextChoiceIndex() == 0;
			manualLower = (int)gd.getNextNumber();
			manualUpper = (int)gd.getNextNumber();
			gd.getNextBoolean();
			int[] t = rgbThreshold(imp, convert, methods[method], darker, manualLower, manualUpper);
			lower = t[0];
			upper = t[1];
			IJ.log("Analyze Particles (Pyramid): " + CONVERSIONS[convert] + ", " + methods[method] + ", threshold " + t[0] + "-" + t[1]);
		}
		int level = gd.getNextChoiceIndex();
		sizeRange = gd.getNextString();
		circRange = gd.getNextString();
		blockSize = Math.max(256, (int)gd.getNextNumber());
		overlap = Math.max(0, (int)gd.getNextNumber());
		exclude = gd.getNextBoolean();
		holes = gd.getNextBoolean();
		show = gd.getNextBoolean();
		display = gd.getNextBoolean();
		summarize = gd.getNextBoolean();
		double[] size = range(sizeRange, 0, Double.POSITIVE_INFINITY);
		double[] circ = range(circRange, 0, 1);
		try {
			analyze(imp, level, rgb ? convert : -1, lower, upper, size, circ, blockSize, overlap, exclude, holes, show, display, summarize);
		} catch(Throwable e) {
			IJ.handleException(e);
		}
	}

	private static double[] range(String s, double min, double max) {

		String[] parts = s.replace(" ", "").split("-", 2);
		double a = Tools.parseDouble(parts[0], min);
		double b = parts.length > 1 ? Tools.parseDouble(parts[1], max) : max;
		if(parts.length > 1 && parts[1].toLowerCase(Locale.ROOT).startsWith("inf"))
			b = Double.POSITIVE_INFINITY;
		return new double[]{a, b};
	}

	/** The conversion of an RGB image (block or overview) to 8-bit: an index of CONVERSIONS. */
	public static ByteProcessor toByte(ImageProcessor ip, int conversion) {

		ColorProcessor cp = (ColorProcessor)ip;
		int w = cp.getWidth(), h = cp.getHeight();
		switch(conversion) {
			case 1:
			case 2:
			case 3:
				return cp.getChannel(conversion, null);
			case 4:
			case 5:
			case 6: {
				byte[][] hsb = {new byte[w * h], new byte[w * h], new byte[w * h]};
				cp.getHSB(hsb[0], hsb[1], hsb[2]);
				return new ByteProcessor(w, h, hsb[conversion - 4]);
			}
			default:
				/* As Image > Type > 8-bit (with the weighting of Edit > Options > Conversions) */
				return cp.convertToByteProcessor(false);
		}
	}

	/**
	 * The threshold range of an RGB pyramid: the manual range, or an automatic method on the
	 * histogram of the converted overview (in the selection, if any). Darker objects: 0..t, else t+1..255.
	 */
	public static int[] rgbThreshold(ImagePlus imp, int conversion, String method, boolean darker, int lower, int upper) {

		if(MANUAL.equals(method))
			return new int[]{Math.min(lower, upper), Math.max(lower, upper)};
		ByteProcessor bp = toByte(imp.getProcessor(), conversion);
		return autoRange(bp, imp.getRoi(), method, darker);
	}

	private static int[] autoRange(ByteProcessor bp, Roi roi, String method, boolean darker) {

		if(roi != null && roi.isArea())
			bp.setRoi(roi);
		int[] hist = bp.getHistogram();
		bp.resetRoi();
		int t = new AutoThresholder().getThreshold(method, hist);
		return darker ? new int[]{0, t} : new int[]{Math.min(255, t + 1), 255};
	}

	/* The preview of an RGB threshold: the thresholded pixels of the overview in red (an image overlay) */
	private static final class RgbPreview implements DialogListener {

		private final ImagePlus imp;
		private final String[] methods;
		private final Overlay previous;
		private ByteProcessor converted;
		private int convertedMode = -1;

		RgbPreview(ImagePlus imp, String[] methods) {

			this.imp = imp;
			this.methods = methods;
			this.previous = imp.getOverlay();
		}

		@Override
		public boolean dialogItemChanged(GenericDialog gd, org.eclipse.swt.events.TypedEvent e) {

			int c = gd.getNextChoiceIndex(), m = gd.getNextChoiceIndex();
			boolean dark = gd.getNextChoiceIndex() == 0;
			int lo = (int)gd.getNextNumber(), hi = (int)gd.getNextNumber();
			boolean on = gd.getNextBoolean();
			update(c, m, dark, lo, hi, on);
			return true;
		}

		void update(int c, int m, boolean dark, int lo, int hi, boolean on) {

			if(!on) {
				imp.setOverlay(previous);
				return;
			}
			if(c != convertedMode) {
				converted = toByte(imp.getProcessor(), c);
				convertedMode = c;
			}
			int[] t = MANUAL.equals(methods[m]) ? new int[]{Math.min(lo, hi), Math.max(lo, hi)} : autoRange(converted, imp.getRoi(), methods[m], dark);
			byte[] src = (byte[])converted.getPixels();
			int[] mask = new int[src.length];
			for(int i = 0; i < src.length; i++) {
				int v = src[i] & 0xff;
				if(v >= t[0] && v <= t[1])
					mask[i] = 0xff0000;
			}
			ImageRoi roi = new ImageRoi(0, 0, new ColorProcessor(converted.getWidth(), converted.getHeight(), mask));
			roi.setZeroTransparent(true);
			roi.setOpacity(0.5);
			Overlay ov = new Overlay(roi);
			imp.setOverlay(ov);
			IJ.showStatus("Threshold " + t[0] + "-" + t[1]);
		}

		void remove() {

			imp.setOverlay(previous);
		}
	}

	/**
	 * The analysis (see the class description); returns the results (also shown if display).
	 * Sizes in calibrated units (pixels of the level if the image is not calibrated).
	 */
	public static ResultsTable analyze(ImagePlus imp, int level, double lower, double upper, double[] size, double[] circ, int blockSize, int overlap, boolean exclude,
			boolean holes, boolean show, boolean display, boolean summarize) throws Exception {

		return analyze(imp, level, -1, lower, upper, size, circ, blockSize, overlap, exclude, holes, show, display, summarize);
	}

	/**
	 * As above; for an RGB pyramid, conversion (an index of CONVERSIONS) converts each block to
	 * 8-bit before the threshold (-1: none, the image is not RGB).
	 */
	public static ResultsTable analyze(ImagePlus imp, int level, int conversion, double lower, double upper, double[] size, double[] circ, int blockSize, int overlap,
			boolean exclude, boolean holes, boolean show, boolean display, boolean summarize) throws Exception {

		PyramidView view = PyramidTools.viewOf(imp, false);
		if(view == null)
			throw new IllegalArgumentException("Not a pyramid image");
		long t0 = System.currentTimeMillis();
		TiledPyramid p = view.getPyramid();
		if(p.getBitDepth() == 24 && conversion < 0)
			conversion = 0;
		int toByte = p.getBitDepth() == 24 ? conversion : -1;
		int lw = p.getWidth(level), lh = p.getHeight(level);
		java.awt.geom.Rectangle2D r = PyramidTools.region(imp);
		int[] lr = PyramidTools.levelRegion(view, level, r);
		double[] s = PyramidTools.scale(view, level);
		Calibration base = PyramidTools.levelCalibration(imp, view, level, 0, 0);
		boolean calibrated = imp.getCalibration().scaled();
		if(!calibrated) {
			base.pixelWidth = base.pixelHeight = 1;
			base.setUnit("pixel");
		}
		double pw = base.pixelWidth, ph = base.pixelHeight;
		double pixelArea = pw * ph;
		double minPx = size[0] / pixelArea, maxPx = size[1] / pixelArea;
		Roi selection = imp.getRoi() != null && imp.getRoi().isArea() && imp.getRoi().getType() != Roi.RECTANGLE ? imp.getRoi() : null;
		int[] plane = PyramidTools.plane(imp, view, level);
		int measurements = (Analyzer.getMeasurements() | Measurements.AREA | Measurements.CENTROID | Measurements.RECT) & ~Measurements.LIMIT
				& ~Measurements.ADD_TO_OVERLAY;
		int options = ParticleAnalyzer.SHOW_NONE | (show ? ParticleAnalyzer.OVERLAY : 0) | (holes ? ParticleAnalyzer.INCLUDE_HOLES : 0);
		/* The blocks (their cores) in the region of the level */
		List<int[]> blocks = new ArrayList<>();
		for(int by = lr[1]; by < lr[1] + lr[3]; by += blockSize)
			for(int bx = lr[0]; bx < lr[0] + lr[2]; bx += blockSize)
				blocks.add(new int[]{bx, by, Math.min(blockSize, lr[0] + lr[2] - bx), Math.min(blockSize, lr[1] + lr[3] - by)});
		int bytesPerPixel = p.getBitDepth() / 8;
		long blockBytes = (long)(blockSize + 2 * overlap) * (blockSize + 2 * overlap) * Math.max(1, bytesPerPixel) * 4;
		long free = IJ.maxMemory() - IJ.currentMemory();
		int threads = (int)Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), free / Math.max(1, blockBytes) / 2));
		AtomicInteger done = new AtomicInteger(), cut = new AtomicInteger(), found = new AtomicInteger();
		String[][] headings = new String[1][];
		List<List<Particle>> perBlock = new ArrayList<>();
		for(int i = 0; i < blocks.size(); i++)
			perBlock.add(null);
		IJ.showStatus("Analyzing " + blocks.size() + " blocks of level " + level + " (" + threads + " threads)...");
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			List<Future<?>> futures = new ArrayList<>();
			for(int i = 0; i < blocks.size(); i++) {
				int index = i;
				futures.add(pool.submit(() -> {
					int[] b = blocks.get(index);
					/* The block with its overlap, within the level */
					int rx = Math.max(0, b[0] - overlap), ry = Math.max(0, b[1] - overlap);
					int rw = Math.min(lw, b[0] + b[2] + overlap) - rx, rh = Math.min(lh, b[1] + b[3] + overlap) - ry;
					ImageProcessor bip = PyramidView.readRegion(p, level, plane[0], plane[1], plane[2], rx, ry, rw, rh, false);
					if(toByte >= 0)
						bip = toByte(bip, toByte);
					ImagePlus bimp = new ImagePlus("block", bip);
					Calibration cal = base.copy();
					cal.xOrigin = -rx;
					cal.yOrigin = -ry;
					bimp.setCalibration(cal);
					bip.setThreshold(lower, upper, ImageProcessor.NO_LUT_UPDATE);
					ResultsTable rt = new ResultsTable();
					ParticleAnalyzer pa = new ParticleAnalyzer(options, measurements, rt, minPx, maxPx, circ[0], circ[1]);
					pa.setHideOutputImage(true);
					pa.analyze(bimp, bip);
					Overlay ov = bimp.getOverlay();
					List<Particle> kept = new ArrayList<>();
					String[] h = rt.getHeadings();
					synchronized(headings) {
						if(headings[0] == null && rt.size() > 0)
							headings[0] = h;
					}
					int cx = rt.getColumnIndex("X"), cy = rt.getColumnIndex("Y");
					int cbx = rt.getColumnIndex("BX"), cby = rt.getColumnIndex("BY"), cbw = rt.getColumnIndex("Width"), cbh = rt.getColumnIndex("Height");
					for(int row = 0; row < rt.size(); row++) {
						/* Positions in pixels of the level */
						double x = rt.getValueAsDouble(cx, row) / pw, y = rt.getValueAsDouble(cy, row) / ph;
						if(x < b[0] || x >= b[0] + b[2] || y < b[1] || y >= b[1] + b[3])
							continue; // counted in another block
						double bx0 = rt.getValueAsDouble(cbx, row) / pw, by0 = rt.getValueAsDouble(cby, row) / ph;
						double bx1 = bx0 + rt.getValueAsDouble(cbw, row) / pw, by1 = by0 + rt.getValueAsDouble(cbh, row) / ph;
						boolean imageEdge = bx0 <= 0.5 || by0 <= 0.5 || bx1 >= lw - 0.5 || by1 >= lh - 0.5;
						if(exclude && imageEdge)
							continue;
						/* Cut at the border of the block with its overlap (not at the image edge): the overlap is too small */
						if((bx0 <= rx + 0.5 && rx > 0) || (by0 <= ry + 0.5 && ry > 0) || (bx1 >= rx + rw - 0.5 && rx + rw < lw) || (by1 >= ry + rh - 0.5 && ry + rh < lh)) {
							/* Its measurements would be wrong: not counted (reported) */
							cut.incrementAndGet();
							continue;
						}
						if(selection != null && !selection.containsPoint(x / s[0], y / s[1]))
							continue;
						double[] values = new double[h.length];
						for(int k = 0; k < h.length; k++) {
							int col = rt.getColumnIndex(h[k]);
							values[k] = col >= 0 ? rt.getValueAsDouble(col, row) : Double.NaN;
						}
						Roi roi = null;
						if(ov != null && row < ov.size()) {
							roi = ov.get(row);
							roi.setLocation(roi.getXBase() + rx, roi.getYBase() + ry);
						}
						kept.add(new Particle(values, roi));
					}
					perBlock.set(index, kept);
					found.addAndGet(kept.size());
					int n = done.incrementAndGet();
					IJ.showProgress(n, blocks.size());
					IJ.showStatus("Block " + n + "/" + blocks.size() + ": " + found.get() + " particles");
					return null;
				}));
			}
			for(Future<?> f : futures)
				f.get();
		} finally {
			pool.shutdownNow();
			IJ.showProgress(1.0);
		}
		/* The results of all blocks */
		ResultsTable results = new ResultsTable();
		double totalArea = 0;
		int areaColumn = -1;
		if(headings[0] != null)
			for(int k = 0; k < headings[0].length; k++)
				if(headings[0][k].equals("Area"))
					areaColumn = k;
		Overlay overlay = show ? new Overlay() : null;
		for(List<Particle> list : perBlock) {
			for(Particle pt : list) {
				results.incrementCounter();
				for(int k = 0; k < headings[0].length; k++) {
					String hd = headings[0][k];
					if(hd.equals(" ") || hd.equals("Label"))
						continue;
					results.addValue(hd, pt.values[k]);
				}
				if(areaColumn >= 0)
					totalArea += pt.values[areaColumn];
				if(overlay != null && pt.roi != null) {
					Roi o = RoiScaler.scale(pt.roi, 1 / s[0], 1 / s[1], false);
					o.setStrokeColor(Color.cyan);
					overlay.add(o);
				}
			}
		}
		int count = results.size();
		double seconds = (System.currentTimeMillis() - t0) / 1000.0;
		if(display)
			results.show("Pyramid Results");
		if(overlay != null) {
			overlay.drawLabels(false);
			imp.setOverlay(overlay);
		}
		/* The analysed area: the selection or the region, in calibrated units */
		double regionArea;
		if(selection != null) {
			ImageStatistics st = imp.getStatistics(Measurements.AREA);
			regionArea = st.pixelCount / (s[0] * s[1]) * pixelArea;
		} else
			regionArea = (double)lr[2] * lr[3] * pixelArea;
		if(summarize) {
			ResultsTable summary = ResultsTable.getResultsTable("Pyramid Summary");
			if(summary == null)
				summary = new ResultsTable();
			summary.incrementCounter();
			summary.addValue("Image", PyramidTools.shortTitle(imp));
			summary.addValue("Level", level);
			if(toByte >= 0) {
				summary.addValue("Convert", CONVERSIONS[toByte]);
				summary.addValue("Lower", lower);
				summary.addValue("Upper", upper);
			}
			summary.addValue("Count", count);
			summary.addValue("Total Area", totalArea);
			summary.addValue("Average Size", count > 0 ? totalArea / count : 0);
			summary.addValue("%Area", regionArea > 0 ? 100 * totalArea / regionArea : 0);
			summary.addValue("Blocks", blocks.size());
			summary.addValue("Seconds", seconds);
			summary.show("Pyramid Summary");
		}
		String msg = count + " particles at level " + level + " in " + blocks.size() + " blocks, " + IJ.d2s(seconds, 1) + " s";
		IJ.showStatus(msg);
		if(cut.get() > 0)
			IJ.log("Analyze Particles (Pyramid): " + cut.get() + " particles are larger than the overlap (" + overlap
					+ " pixels) and were not counted. Increase the overlap above the largest particle diameter to include them.");
		return results;
	}
}
