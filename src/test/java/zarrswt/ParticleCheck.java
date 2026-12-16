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

import ij.ImagePlus;
import ij.measure.Calibration;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.filter.ParticleAnalyzer;
import ij.process.ImageProcessor;

/**
 * Compares the tiled particle analysis of a pyramid level with ImageJ's particle analyzer
 * on the whole level in memory (the same threshold and size range): the counts and the
 * total area must be equal. Arguments: Zarr pyramid, level, overview level, threshold, block size, overlap.
 */
public class ParticleCheck {

	public static void main(String[] a) throws Exception {

		ZarrImage z = ZarrImage.open(a[0]);
		int level = Integer.parseInt(a[1]), overview = Integer.parseInt(a[2]);
		double lower = Double.parseDouble(a[3]);
		int block = Integer.parseInt(a[4]), overlap = Integer.parseInt(a[5]);
		double minPx = 20, maxPx = 20000; // excludes the grid lines
		/* The pyramid image: the overview with the pyramid view */
		ImagePlus imp = Zarr_Reader.open(z, overview, false, true);
		imp.getCalibration().setUnit("pixel");
		imp.getCalibration().pixelWidth = imp.getCalibration().pixelHeight = 1;
		double f = (double)z.getWidth(0) / z.getWidth(overview);
		double s = (double)z.getWidth(level) / z.getWidth(overview);
		long t0 = System.nanoTime();
		ResultsTable tiled = Pyramid_Particles.analyze(imp, level, lower, 255, new double[]{minPx, maxPx}, new double[]{0, 1}, block, overlap, false, false, true, false, false);
		double tTiled = (System.nanoTime() - t0) / 1e9;
		if((long)z.getWidth(level) * z.getHeight(level) > Integer.MAX_VALUE) {
			System.out.printf("level %d (%d x %d): tiled %d particles, area %.0f, %.1f s (too large for a direct analysis)%n", level, z.getWidth(level), z.getHeight(level),
					tiled.size(), sum(tiled, "Area"), tTiled);
			System.exit(0);
		}
		/* Direct: the whole level */
		t0 = System.nanoTime();
		ImageProcessor ip = PyramidView.readLevel(z, level, 0, 0, 0);
		double tRead = (System.nanoTime() - t0) / 1e9;
		ImagePlus whole = new ImagePlus("whole", ip);
		whole.setCalibration(new Calibration());
		ip.setThreshold(lower, 255, ImageProcessor.NO_LUT_UPDATE);
		ResultsTable rt = new ResultsTable();
		t0 = System.nanoTime();
		new ParticleAnalyzer(ParticleAnalyzer.SHOW_NONE, Measurements.AREA | Measurements.CENTROID | Measurements.RECT, rt, minPx, maxPx).analyze(whole, ip);
		double tDirect = (System.nanoTime() - t0) / 1e9;
		double areaTiled = sum(tiled, "Area"), areaDirect = sum(rt, "Area");
		/* Centroid sums (positions in pixels of the level) */
		double xTiled = sum(tiled, "X"), xDirect = sum(rt, "X");
		System.out.printf("level %d (%d x %d), blocks %d, overlap %d, overview %d (factor %.0f, scale %.0f)%n", level, z.getWidth(level), z.getHeight(level), block, overlap, overview, f, s);
		System.out.printf("tiled : %d particles, area %.0f, sum X %.1f, %.1f s%n", tiled.size(), areaTiled, xTiled, tTiled);
		System.out.printf("direct: %d particles, area %.0f, sum X %.1f, %.1f s (+ %.1f s to read the level)%n", rt.size(), areaDirect, xDirect, tDirect, tRead);
		System.out.println(tiled.size() == rt.size() && Math.abs(areaTiled - areaDirect) < 1e-6 && Math.abs(xTiled - xDirect) < 1e-3 * rt.size() ? "EQUAL" : "DIFFERENT");
		System.out.println("overlay on the overview: " + (imp.getOverlay() == null ? 0 : imp.getOverlay().size()) + " outlines");
		System.exit(0);
	}

	static double sum(ResultsTable rt, String col) {

		int c = rt.getColumnIndex(col);
		double s = 0;
		for(int i = 0; i < rt.size(); i++)
			s += rt.getValueAsDouble(c, i);
		return s;
	}
}
