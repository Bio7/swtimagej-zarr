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
package fitsswt;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import ij.IJ;
import ij.ImagePlus;
import ij.WindowManager;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.filter.Analyzer;
import ij.plugin.filter.ParticleAnalyzer;
import ij.process.ImageProcessor;
import ij.process.ImageStatistics;
import zarrswt.PyramidView;

/**
 * Real FITS images (e.g. Hubble mosaics) that also fit into memory: the FITS reader against
 * ImageJ's FITS reader (the whole full resolution), Measure (Pyramid) and Analyze Particles
 * (Pyramid) at full resolution against ImageJ on the whole image. Run inside ImageJ:
 * call("fitsswt.FitsRealCheck.start", "file1;file2", "log").
 */
public class FitsRealCheck {

	public static String start(String files, String log) {

		new Thread(() -> {
			List<String> out = new ArrayList<>();
			try {
				while(IJ.macroRunning())
					Thread.sleep(100);
				for(String f : files.split(";")) {
					try {
						check(f, out);
					} catch(Throwable e) {
						out.add(Path.of(f).getFileName() + ": ERROR " + e);
					}
					Files.write(Path.of(log), out);
				}
			} catch(Throwable e) {
				out.add("ERROR " + e);
			}
			try {
				Files.write(Path.of(log), out);
			} catch(Exception e) {
			}
			System.exit(0);
		}).start();
		return "";
	}

	static void check(String file, List<String> out) throws Exception {

		String name = Path.of(file).getFileName().toString();
		long t0 = System.nanoTime();
		String title = Fits_Pyramid_Reader.open(file, "auto", "true");
		ImagePlus imp = WindowManager.getImage(title);
		double tOpen = (System.nanoTime() - t0) / 1e9;
		FitsPyramid fits = FitsPyramid.open(file);
		int level = 0;
		while(fits.getWidth(level) != imp.getWidth())
			level++;
		int f = 1 << level; // every 2^k-th pixel
		out.add(String.format("%s: %d x %d, BITPIX %d, %s; opened level %d (%d x %d) with pyramid view in %.2f s, pixel %.4f %s, display %.4f-%.4f", name, fits.getWidth(0),
				fits.getHeight(0), fits.getBitpix(), fits.getKey("BUNIT"), level, imp.getWidth(), imp.getHeight(), tOpen,
				imp.getCalibration().pixelWidth, imp.getCalibration().getUnit(), imp.getDisplayRangeMin(), imp.getDisplayRangeMax()));
		/* ImageJ's FITS reader: the whole image */
		t0 = System.nanoTime();
		ij.plugin.FITS_Reader r = new ij.plugin.FITS_Reader();
		r.run(file);
		ImageProcessor ref = r.getProcessor();
		double tRef = (System.nanoTime() - t0) / 1e9;
		t0 = System.nanoTime();
		ImageProcessor mine = PyramidView.readLevel(fits, 0, 0, 0, 0);
		double tMine = (System.nanoTime() - t0) / 1e9;
		float[] a = (float[])mine.getPixels(), b = (float[])ref.getPixels();
		double md = a.length == b.length ? 0 : Double.NaN;
		long nan = 0;
		for(int i = 0; i < a.length && !Double.isNaN(md); i++) {
			if(Float.isNaN(a[i]) || Float.isNaN(b[i])) {
				if(Float.isNaN(a[i]) != Float.isNaN(b[i]))
					md = Double.POSITIVE_INFINITY;
				nan++;
				continue;
			}
			md = Math.max(md, Math.abs(a[i] - b[i]));
		}
		out.add(String.format("  full resolution vs ImageJ's FITS reader: max diff %s (%d NaN), FITS reader %.1f s, ImageJ %.1f s", md, nan, tMine, tRef));
		/* Measure (Pyramid) at level 0 of a rectangle in the middle (aligned to the overview pixels) */
		int rw = imp.getWidth() / 3, rh = imp.getHeight() / 3, rx = imp.getWidth() / 3, ry = imp.getHeight() / 3;
		imp.setRoi(rx, ry, rw, rh);
		Analyzer.setMeasurements(Measurements.AREA | Measurements.MEAN | Measurements.STD_DEV | Measurements.MIN_MAX | Measurements.MEDIAN | Measurements.INTEGRATED_DENSITY);
		ResultsTable rt = ResultsTable.getResultsTable();
		rt.reset();
		t0 = System.nanoTime();
		IJ.run(imp, "Measure (Pyramid)...", "level=0");
		double tMeasure = (System.nanoTime() - t0) / 1e9;
		rt = ResultsTable.getResultsTable();
		ref.setRoi(rx * f, ry * f, rw * f, rh * f);
		ImageStatistics st = ImageStatistics.getStatistics(ref, Measurements.MEAN | Measurements.STD_DEV | Measurements.MIN_MAX | Measurements.MEDIAN, null);
		ref.resetRoi();
		int row = rt.size() - 1;
		double[] p = {rt.getValue("Mean", row), rt.getValue("StdDev", row), rt.getValue("Min", row), rt.getValue("Max", row), rt.getValue("Median", row)};
		double[] e = {st.mean, st.stdDev, st.min, st.max, st.median};
		boolean same = true;
		for(int i = 0; i < p.length; i++)
			same &= Math.abs(p[i] - e[i]) <= 1e-9 * Math.max(1, Math.abs(e[i])) || (i == 4 && Math.abs(p[i] - e[i]) <= (st.max - st.min) / 65536);
		out.add(String.format("  Measure (Pyramid) level 0 (%d x %d): mean %.6g sd %.6g min %.6g max %.6g median %.6g (%.2f s); ImageJ: %.6g %.6g %.6g %.6g %.6g -> %s", rw * f,
				rh * f, p[0], p[1], p[2], p[3], p[4], tMeasure, e[0], e[1], e[2], e[3], e[4], same ? "EQUAL" : "DIFFERENT"));
		/* Particles: bright sources (threshold: the 99.9 percentile of the overview), whole image at level 0 */
		imp.deleteRoi();
		float[] ov = ((float[])imp.getProcessor().getPixels()).clone();
		java.util.Arrays.sort(ov);
		double thr = ov[(int)(ov.length * 0.999)];
		imp.getProcessor().setThreshold(thr, Float.MAX_VALUE, ImageProcessor.NO_LUT_UPDATE);
		t0 = System.nanoTime();
		IJ.run(imp, "Analyze Particles (Pyramid)...", "level=0 size=0-Infinity circularity=0.00-1.00 block=4096 overlap=256 summarize");
		double tPart = (System.nanoTime() - t0) / 1e9;
		ResultsTable sum = ResultsTable.getResultsTable("Pyramid Summary");
		int nPyr = (int)sum.getValue("Count", sum.size() - 1);
		double aPyr = sum.getValue("Total Area", sum.size() - 1);
		ImagePlus whole = new ImagePlus("whole", ref);
		whole.setCalibration(imp.getCalibration().copy());
		whole.getCalibration().pixelWidth = imp.getCalibration().pixelWidth / f;
		whole.getCalibration().pixelHeight = imp.getCalibration().pixelHeight / f;
		ref.setThreshold(thr, Float.MAX_VALUE, ImageProcessor.NO_LUT_UPDATE);
		ResultsTable prt = new ResultsTable();
		t0 = System.nanoTime();
		new ParticleAnalyzer(ParticleAnalyzer.SHOW_NONE, Measurements.AREA, prt, 0, Double.POSITIVE_INFINITY).analyze(whole, ref);
		double tIJ = (System.nanoTime() - t0) / 1e9;
		double aIJ = 0;
		for(int i = 0; i < prt.size(); i++)
			aIJ += prt.getValue("Area", i);
		out.add(String.format("  Analyze Particles (Pyramid) level 0, threshold %.4g: %d particles, area %.4f (%.1f s); ImageJ on the whole image: %d, area %.4f (%.1f s) -> %s", thr,
				nPyr, aPyr, tPart, prt.size(), aIJ, tIJ, nPyr == prt.size() && Math.abs(aPyr - aIJ) < 1e-6 * Math.max(1, aIJ) ? "EQUAL" : "DIFFERENT"));
		imp.changes = false;
		imp.close();
		fits.close();
	}
}
