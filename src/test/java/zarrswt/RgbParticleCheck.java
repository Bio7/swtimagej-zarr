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

import java.nio.file.Paths;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.measure.Calibration;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.filter.ParticleAnalyzer;
import ij.process.ImageProcessor;
import tiffswt.TiffPyramid;
import tiffswt.Tiff_Pyramid_Reader;

/**
 * The particle analysis of an RGB pyramid (each block converted to 8-bit) compared with ImageJ's
 * particle analyzer on the whole level in memory, converted with ImageJ's commands (8-bit, RGB
 * Stack, HSB Stack): the counts, the total area and the centroids must be equal. Also checks that
 * an automatic threshold equals the method on ImageJ's conversion of the overview.
 * Arguments: RGB TIFF pyramid, level, overview level, block size, overlap.
 */
public class RgbParticleCheck {

	public static void main(String[] a) throws Exception {

		TiffPyramid tiff = TiffPyramid.open(Paths.get(a[0]));
		int level = Integer.parseInt(a[1]), overview = Integer.parseInt(a[2]);
		int block = Integer.parseInt(a[3]), overlap = Integer.parseInt(a[4]);
		double minPx = 20, maxPx = 2000;
		ImagePlus imp = Tiff_Pyramid_Reader.open(tiff, overview, true);
		imp.setCalibration(new Calibration());
		ImageProcessor whole = PyramidView.readLevel(tiff, level, 0, 0, 0);
		System.out.printf("%s level %d (%d x %d), overview %d (%d x %d), block %d, overlap %d%n", Paths.get(a[0]).getFileName(), level, whole.getWidth(), whole.getHeight(),
				overview, imp.getWidth(), imp.getHeight(), block, overlap);
		boolean all = true;
		/* conversion, method, darker */
		Object[][] cases = {{0, "Manual", true, 0, 150}, {0, "Otsu", true, 0, 0}, {2, "Default", true, 0, 0}, {5, "Otsu", false, 0, 0}, {6, "Manual", true, 0, 170}};
		for(Object[] c : cases) {
			int conv = (Integer)c[0];
			String method = (String)c[1];
			boolean darker = (Boolean)c[2];
			int[] t = Pyramid_Particles.rgbThreshold(imp, conv, method, darker, (Integer)c[3], (Integer)c[4]);
			/* The expected automatic threshold: the method on ImageJ's conversion of the overview */
			boolean thresholdOk = true;
			if(!"Manual".equals(method)) {
				ImageProcessor ov = imagejConvert(imp.getProcessor(), conv);
				int e = new ij.process.AutoThresholder().getThreshold(method, ov.getHistogram());
				int[] expected = darker ? new int[]{0, e} : new int[]{e + 1, 255};
				thresholdOk = expected[0] == t[0] && expected[1] == t[1];
			}
			long t0 = System.nanoTime();
			ResultsTable tiled = Pyramid_Particles.analyze(imp, level, conv, t[0], t[1], new double[]{minPx, maxPx}, new double[]{0, 1}, block, overlap, false, false, false,
					false, false);
			double tTiled = (System.nanoTime() - t0) / 1e9;
			ImageProcessor bp = imagejConvert(whole, conv);
			ImagePlus wimp = new ImagePlus("whole", bp);
			bp.setThreshold(t[0], t[1], ImageProcessor.NO_LUT_UPDATE);
			ResultsTable rt = new ResultsTable();
			new ParticleAnalyzer(ParticleAnalyzer.SHOW_NONE, Measurements.AREA | Measurements.CENTROID | Measurements.RECT | Measurements.MEAN, rt, minPx, maxPx).analyze(wimp, bp);
			double area = ParticleCheck.sum(tiled, "Area"), areaD = ParticleCheck.sum(rt, "Area");
			double x = ParticleCheck.sum(tiled, "X"), xD = ParticleCheck.sum(rt, "X");
			double m = ParticleCheck.sum(tiled, "Mean"), mD = ParticleCheck.sum(rt, "Mean");
			boolean ok = thresholdOk && tiled.size() == rt.size() && Math.abs(area - areaD) < 1e-6 && Math.abs(x - xD) < 1e-3 * Math.max(1, rt.size())
					&& Math.abs(m - mD) < 1e-3 * Math.max(1, rt.size());
			all &= ok;
			System.out.printf("%-10s %-8s %-8s threshold %3d-%3d%s: tiled %6d particles, area %.0f (%.1f s); ImageJ %6d, area %.0f; %s%n", Pyramid_Particles.CONVERSIONS[conv],
					method, darker ? "darker" : "brighter", t[0], t[1], thresholdOk ? "" : " (AUTO THRESHOLD DIFFERS)", tiled.size(), area, tTiled, rt.size(), areaD,
					ok ? "EQUAL" : "DIFFERENT");
		}
		System.out.println(all ? "ALL EQUAL" : "DIFFERENCES");
		System.exit(0);
	}

	/* The conversion with ImageJ's converter (Image > Type > 8-bit, RGB Stack, HSB Stack) */
	static ImageProcessor imagejConvert(ImageProcessor rgb, int conv) {

		ImagePlus i = new ImagePlus("c", rgb.duplicate());
		ij.process.ImageConverter ic = new ij.process.ImageConverter(i);
		if(conv == 0) {
			ic.convertToGray8();
			return i.getProcessor();
		}
		if(conv <= 3)
			ic.convertToRGBStack();
		else
			ic.convertToHSB();
		ImageStack st = i.getStack();
		return st.getProcessor(conv <= 3 ? conv : conv - 3);
	}
}
