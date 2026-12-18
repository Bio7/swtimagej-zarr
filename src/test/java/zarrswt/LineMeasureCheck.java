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
import ij.gui.Line;
import ij.gui.PlotWindow;
import ij.gui.PolygonRoi;
import ij.gui.Roi;
import ij.measure.Calibration;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.filter.Analyzer;
import ij.process.ImageProcessor;

/**
 * Checks Measure (Pyramid) of line selections against ImageJ's Measure on a whole level in
 * memory. Arguments: Zarr pyramid, level, overview level.
 */
public class LineMeasureCheck {

	public static void main(String[] a) throws Exception {

		ZarrImage z = ZarrImage.open(a[0]);
		int level = Integer.parseInt(a[1]), overview = Integer.parseInt(a[2]);
		ImagePlus imp = Zarr_Reader.open(z, overview, false, true);
		PyramidView view = PyramidTools.viewOf(imp, false);
		double s = PyramidTools.scale(view, level)[0], sy = PyramidTools.scale(view, level)[1];
		int[] plane = PyramidTools.plane(imp, view, level);
		ImageProcessor whole = PyramidView.readLevel(z, level, plane[0], plane[1], plane[2]);
		ImagePlus wimp = new ImagePlus("whole", whole);
		Calibration cal = imp.getCalibration().copy();
		cal.pixelWidth /= s;
		cal.pixelHeight /= sy;
		wimp.setCalibration(cal);
		int all = Measurements.AREA | Measurements.MEAN | Measurements.STD_DEV | Measurements.MODE | Measurements.MIN_MAX | Measurements.MEDIAN
				| Measurements.INTEGRATED_DENSITY | Measurements.PERIMETER;
		Analyzer.setMeasurements(all);
		int w = imp.getWidth(), h = imp.getHeight();
		float[] px = {w * 0.1f, w * 0.5f, w * 0.7f, w * 0.65f}, py = {h * 0.2f, h * 0.3f, h * 0.8f, h * 0.9f};
		float[] fx = new float[200], fy = new float[200];
		for(int i = 0; i < 200; i++) {
			fx[i] = (float)(w * (0.1 + 0.004 * i));
			fy[i] = (float)(h * (0.5 + 0.3 * Math.sin(i / 20.0)));
		}
		Roi[] rois = {new Line(w * 0.1, h * 0.15, w * 0.9, h * 0.8), new Line(w * 0.2, h * 0.5, w * 0.8, h * 0.5), new Line(0.0, 0.0, w - 1, h - 1),
				new PolygonRoi(px, py, 4, Roi.POLYLINE), new PolygonRoi(fx, fy, 200, Roi.FREELINE)};
		String[] names = {"diagonal", "horizontal", "corner to corner", "segmented", "freehand"};
		String[] cols = {"Area", "Mean", "StdDev", "Mode", "Min", "Max", "Median", "IntDen", "RawIntDen", "Perim.", "Length", "Angle"};
		double worst = 0;
		for(int width = 1; width <= 5; width += 4)
			for(boolean interpolate : new boolean[]{true, false})
				for(int i = 0; i < rois.length; i++) {
					if(width > 1 && !interpolate)
						continue;
					PlotWindow.interpolate = interpolate;
					Roi roi = (Roi)rois[i].clone();
					roi.setStrokeWidth(width);
					ResultsTable pr = new ResultsTable(), ir = new ResultsTable();
					long t0 = System.nanoTime();
					Pyramid_Measure.measure(imp, level, roi, all, pr);
					double ms = (System.nanoTime() - t0) / 1e6;
					/* The same line on the level (the coordinates are those of the pixel centres) */
					Roi lroi;
					if(roi instanceof Line l)
						lroi = new Line((l.x1d + 0.5) * s - 0.5, (l.y1d + 0.5) * sy - 0.5, (l.x2d + 0.5) * s - 0.5, (l.y2d + 0.5) * sy - 0.5);
					else {
						var p = roi.getFloatPolygon();
						for(int k = 0; k < p.npoints; k++) {
							p.xpoints[k] = (float)((p.xpoints[k] + 0.5) * s - 0.5);
							p.ypoints[k] = (float)((p.ypoints[k] + 0.5) * sy - 0.5);
						}
						lroi = new PolygonRoi(p.xpoints, p.ypoints, p.npoints, roi.getType());
					}
					lroi.setStrokeWidth(width == 1 ? 1 : width * s);
					wimp.setRoi(lroi);
					new Analyzer(wimp, all, ir).measure();
					double max = 0;
					StringBuilder diffs = new StringBuilder();
					for(String c : cols) {
						if(!ir.columnExists(c) && !pr.columnExists(c))
							continue;
						double x = pr.getValue(c, 0), y = ir.getValue(c, 0);
						double rel = Math.abs(x - y) / Math.max(1e-9, Math.abs(y));
						max = Math.max(max, Math.abs(x - y) < 1e-9 ? 0 : rel);
						if(rel > 1e-5)
							diffs.append(String.format(" %s %.6g/%.6g", c, x, y));
					}
					/* The length in pixels of the level */
					wimp.setCalibration(null);
					lroi.setImage(wimp);
					double lp = lroi.getLength(), pp = pr.getValue("Length (px)", 0);
					wimp.setCalibration(cal);
					max = Math.max(max, Math.abs(lp - pp) / lp);
					if(Math.abs(lp - pp) / lp > 1e-5)
						diffs.append(String.format(" Length (px) %.6g/%.6g", pp, lp));
					/* ImageJ's area of a wide line is not centred on the pixel centres and has other ends: compared loosely */
					if(width == 1)
						worst = Math.max(worst, max);
					System.out.printf("width %d %-12s %-16s length %.4f (overview: %.4f): max rel. difference %.2g (%.0f ms)%s%n", width, interpolate ? "interpolated" : "nearest",
							names[i], pr.getValue("Length", 0), length(roi, imp), max, ms, diffs);
				}
		System.out.println(worst < 1e-5 ? "LINES EQUAL" : "LINE DIFFERENCES: " + worst);
		System.exit(0);
	}

	private static double length(Roi roi, ImagePlus imp) {

		roi.setImage(imp);
		return roi.getLength();
	}
}
