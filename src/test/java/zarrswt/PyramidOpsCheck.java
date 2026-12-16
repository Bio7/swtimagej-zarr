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

import java.nio.file.Files;
import java.nio.file.Path;

import ij.IJ;
import ij.ImagePlus;
import ij.gui.OvalRoi;
import ij.gui.PolygonRoi;
import ij.gui.Roi;
import ij.gui.ShapeRoi;
import ij.measure.Calibration;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.RoiScaler;
import ij.plugin.filter.Analyzer;
import ij.process.ImageProcessor;

/**
 * Checks Measure (Pyramid) and Process Pyramid with Macro against ImageJ on a whole level in
 * memory. Arguments: Zarr pyramid, level, overview level, scratch folder.
 */
public class PyramidOpsCheck {

	public static void main(String[] a) throws Exception {

		ZarrImage z = ZarrImage.open(a[0]);
		int level = Integer.parseInt(a[1]), overview = Integer.parseInt(a[2]);
		Path scratch = Path.of(a[3]);
		ImagePlus imp = Zarr_Reader.open(z, overview, false, true);
		Calibration cal = imp.getCalibration();
		double s = (double)z.getWidth(level) / z.getWidth(overview);
		ImageProcessor whole = PyramidView.readLevel(z, level, 0, 0, 0);
		ImagePlus wimp = new ImagePlus("whole", whole);
		Calibration wcal = cal.copy();
		wcal.pixelWidth /= s;
		wcal.pixelHeight /= s;
		wimp.setCalibration(wcal);
		/* 1. Measure */
		int all = Measurements.AREA | Measurements.MEAN | Measurements.STD_DEV | Measurements.MODE | Measurements.MIN_MAX | Measurements.CENTROID
				| Measurements.CENTER_OF_MASS | Measurements.PERIMETER | Measurements.RECT | Measurements.ELLIPSE | Measurements.SHAPE_DESCRIPTORS
				| Measurements.FERET | Measurements.INTEGRATED_DENSITY | Measurements.MEDIAN | Measurements.SKEWNESS | Measurements.KURTOSIS
				| Measurements.AREA_FRACTION;
		Analyzer.setMeasurements(all);
		Roi[] rois = {new Roi(30, 40, 60, 50), new OvalRoi(100, 120, 70, 45),
				new PolygonRoi(new float[]{150, 230, 210, 160}, new float[]{20, 40, 110, 90}, 4, Roi.POLYGON),
				new ShapeRoi(new OvalRoi(10, 150, 80, 80)).not(new ShapeRoi(new Roi(40, 180, 20, 20)))};
		String[] cols = {"Area", "Mean", "StdDev", "Mode", "Min", "Max", "X", "Y", "XM", "YM", "Perim.", "BX", "BY", "Width", "Height", "Major", "Minor", "Angle", "Circ.",
				"Feret", "MinFeret", "IntDen", "RawIntDen", "Median", "Skew", "Kurt", "%Area", "AR", "Round", "Solidity"};
		double worst = 0;
		for(Roi roi : rois) {
			ResultsTable pr = new ResultsTable();
			long t0 = System.nanoTime();
			Pyramid_Measure.measure(imp, level, roi, all, pr);
			double tp = (System.nanoTime() - t0) / 1e6;
			Roi lroi = PyramidTools.toLevel(roi, s, s);
			wimp.setRoi(lroi);
			ResultsTable ir = new ResultsTable();
			new Analyzer(wimp, all, ir).measure();
			StringBuilder diffs = new StringBuilder();
			double maxRel = 0;
			for(String c : cols) {
				if(!ir.columnExists(c) || !pr.columnExists(c))
					continue;
				double x = pr.getValue(c, 0), y = ir.getValue(c, 0);
				double rel = Math.abs(x - y) / Math.max(1e-9, Math.abs(y));
				if(Math.abs(x - y) < 1e-9)
					rel = 0;
				maxRel = Math.max(maxRel, rel);
				if(rel > 1e-6)
					diffs.append(String.format(" %s %.6g/%.6g", c, x, y));
			}
			worst = Math.max(worst, maxRel);
			System.out.printf("measure %-10s area %.1f: max rel. difference %.2g (%.0f ms)%s%n", roi.getTypeAsString(), pr.getValue("Area", 0), maxRel, tp, diffs);
		}
		System.out.println(worst < 1e-6 ? "MEASURE EQUAL" : "MEASURE DIFFERENCES: " + worst);
		System.exit(0);
	}

	/**
	 * In a running SWTImageJ: a macro in blocks (Process Pyramid with Macro) compared with the
	 * same macro on the whole level in memory; logs the largest difference and the times.
	 * call("zarrswt.PyramidOpsCheck.compare", zarr, level, overview, scratch, macro, overlap)
	 */
	public static String compare(String zarr, String levelS, String overviewS, String scratchS, String macro, String overlapS) {

		try {
			ZarrImage z = ZarrImage.open(zarr);
			int level = Integer.parseInt(levelS), overview = Integer.parseInt(overviewS), overlap = Integer.parseInt(overlapS);
			ImagePlus imp = Zarr_Reader.open(z, overview, false, true);
			Path out = Path.of(scratchS).resolve("cmp" + System.nanoTime() + ".ome.zarr");
			long t0 = System.nanoTime();
			Pyramid_Process.process(imp, level, macro, overlap, 4096, out.toString(), false);
			double tBlocks = (System.nanoTime() - t0) / 1e9;
			ImageProcessor whole = PyramidView.readLevel(z, level, 0, 0, 0);
			ImagePlus wimp = new ImagePlus("whole", whole);
			wimp.getProcessor().setMinAndMax(imp.getProcessor().getMin(), imp.getProcessor().getMax());
			t0 = System.nanoTime();
			ImagePlus ref = new ij.macro.Interpreter().runBatchMacro(macro, wimp);
			double tWhole = (System.nanoTime() - t0) / 1e9;
			if(ref == null)
				ref = wimp;
			try(ZarrImage res = ZarrImage.open(out.toString())) {
				ImageProcessor got = PyramidView.readLevel(res, 0, 0, 0, 0);
				ImageProcessor r = ref.getProcessor();
				double diff = 0;
				long differing = 0;
				for(int i = 0; i < got.getPixelCount(); i++) {
					double d = Math.abs(got.getf(i) - r.getf(i));
					if(d > 0)
						differing++;
					diff = Math.max(diff, d);
				}
				IJ.log(String.format("%s | overlap %d: max difference %.4g, %d of %d pixels differ; blocks %.1f s, whole level %.1f s", macro, overlap, diff, differing,
						got.getPixelCount(), tBlocks, tWhole));
			}
			MakeTestData.deleteTree(out);
			return "done";
		} catch(Throwable e) {
			IJ.log("compare: " + macro + ": " + e);
			return "error";
		}
	}

	/**
	 * In a running SWTImageJ (the macro commands): Process Pyramid with Macro compared with
	 * the whole level. call("zarrswt.PyramidOpsCheck.processCheck", zarr, level, overview, scratch)
	 */
	public static String processCheck(String zarr, String levelS, String overviewS, String scratchS) {

		try {
			ZarrImage z = ZarrImage.open(zarr);
			int level = Integer.parseInt(levelS), overview = Integer.parseInt(overviewS);
			Path scratch = Path.of(scratchS);
			ImagePlus imp = Zarr_Reader.open(z, overview, false, true);
			ImageProcessor whole = PyramidView.readLevel(z, level, 0, 0, 0);
		/* 2. Process: Gaussian blur, compared with the blur of the whole level */
		Path out = scratch.resolve("gauss.ome.zarr");
		MakeTestData.deleteTree(out);
		long t0 = System.nanoTime();
		Pyramid_Process.process(imp, level, "run(\"Gaussian Blur...\", \"sigma=4\");", 32, 2048, out.toString(), false);
		double tProc = (System.nanoTime() - t0) / 1e9;
		ImageProcessor ref = whole.duplicate();
		ImagePlus rimp = new ImagePlus("ref", ref);
		t0 = System.nanoTime();
		IJ.run(rimp, "Gaussian Blur...", "sigma=4");
		double tRef = (System.nanoTime() - t0) / 1e9;
		try(ZarrImage res = ZarrImage.open(out.toString())) {
			ImageProcessor got = PyramidView.readLevel(res, 0, 0, 0, 0);
			int diff = 0;
			byte[] g = (byte[])got.getPixels(), r = (byte[])rimp.getProcessor().getPixels();
			for(int i = 0; i < g.length; i++)
				diff = Math.max(diff, Math.abs((g[i] & 255) - (r[i] & 255)));
			IJ.log(String.format("process Gaussian: %d levels, %d x %d, max difference to the whole-level blur %d; %.1f s (whole level in memory %.1f s)%n", res.getLevelCount(),
					got.getWidth(), got.getHeight(), diff, tProc, tRef));
		}
		/* 3. Process with a change of type */
		Path out2 = scratch.resolve("sqrt.ome.zarr");
		MakeTestData.deleteTree(out2);
		Pyramid_Process.process(imp, level, "run(\"32-bit\"); run(\"Square Root\");", 0, 2048, out2.toString(), false);
		try(ZarrImage res = ZarrImage.open(out2.toString())) {
			Object px = res.readRegion(0, 0, 0, 0, 1000, 1000, 1, 1);
			float v = ((float[])px)[0];
			int src = ((byte[])whole.getPixels())[1000 * whole.getWidth() + 1000] & 255;
			IJ.log(String.format("process 32-bit + sqrt: %s, pixel %.4f, expected %.4f; json omero: %b%n", res.getDataTypeName(), v, Math.sqrt(src),
					Files.readString(out2.resolve("zarr.json")).contains("omero")));
		}
			return "done";
		} catch(Throwable e) {
			IJ.log("processCheck: " + e);
			java.io.StringWriter sw = new java.io.StringWriter();
			e.printStackTrace(new java.io.PrintWriter(sw));
			IJ.log(sw.toString());
			return "error";
		}
	}

	/** The status bar text of the current image at (x, y) (image pixels), for tests: call("zarrswt.PyramidOpsCheck.status", x, y) */
	public static String status(String x, String y) {

		try {
			java.lang.reflect.Method m = ImagePlus.class.getDeclaredMethod("getProviderStatus", int.class, int.class);
			m.setAccessible(true);
			Object s = m.invoke(IJ.getImage(), Integer.parseInt(x), Integer.parseInt(y));
			return s == null ? "null (no provider)" : s.toString();
		} catch(Throwable e) {
			return "error: " + e;
		}
	}

	/** Whether the current image has a viewport provider. */
	public static String hasProvider() {

		return String.valueOf(IJ.getImage().getViewportProvider() != null);
	}
}
