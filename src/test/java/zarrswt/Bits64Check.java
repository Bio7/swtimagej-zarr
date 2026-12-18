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

import java.awt.geom.Rectangle2D;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import dev.zarr.conventions.ome.metadata.Axis;
import dev.zarr.conventions.ome.metadata.MultiscalesEntry;
import dev.zarr.conventions.ome.metadata.transform.ScaleCoordinateTransformation;
import dev.zarr.conventions.ome.v0_5.MultiscaleImage;
import dev.zarr.zarrjava.store.FilesystemStore;
import fitsswt.FitsPyramid;
import ij.ImagePlus;
import ij.gui.OvalRoi;
import ij.gui.PolygonRoi;
import ij.gui.Roi;
import ij.measure.Calibration;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.filter.Analyzer;
import ij.plugin.filter.ParticleAnalyzer;
import ij.process.ImageProcessor;
import tiffswt.TiffPyramid;

/**
 * 64-bit (double) pixels: float64, uint32 and int64 data as OME-Zarr (written here with
 * zarr-java), tiled TIFF and FITS (written by tifffile and astropy, see make64.py) with a
 * reference of level 0 (little-endian float64, top row first). Checks that all levels are exact
 * with set64Bit(true) and equal to float with set64Bit(false), and the tools on a 64-bit pyramid
 * image against ImageJ on the whole level: Measure, Analyze Particles, Extract Region, the status
 * value and Save As OME-Zarr (float64). Arguments: the data folder, a scratch folder.
 */
public class Bits64Check {

	static final int W = 1500, H = 1100;
	static int failures;

	public static void main(String[] a) throws Exception {

		Path data = Path.of(a[0]), scratch = Path.of(a[1]);
		Files.createDirectories(scratch);
		String[] types = {"f64", "u32", "i64"};
		for(String type : types) {
			double[] ref = ref(data.resolve(type + ".ref"));
			Path zarr = scratch.resolve(type + ".ome.zarr");
			if(!Files.exists(zarr))
				writeZarr(zarr, type, ref);
			ZarrImage z = ZarrImage.open(zarr.toString());
			check("zarr " + type + " (" + z.getDataTypeName() + ")", z, z.has64BitData(), z::set64Bit, ref);
			z.close();
			TiffPyramid t = TiffPyramid.open(data.resolve(type + ".tif"));
			check("tiff " + type, t, t.has64BitData(), t::set64Bit, ref);
			t.close();
			FitsPyramid f = FitsPyramid.open(data.resolve(type + ".fits").toString());
			check("fits " + type + " (BITPIX " + f.getBitpix() + ")", f, f.has64BitData(), f::set64Bit, ref);
			f.close();
		}
		tools(scratch, ref(data.resolve("f64.ref")));
		System.out.println(failures == 0 ? "ALL EQUAL" : failures + " FAILURES");
		System.exit(0);
	}

	static double[] ref(Path p) throws Exception {

		ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(p)).order(ByteOrder.LITTLE_ENDIAN);
		double[] d = new double[b.remaining() / 8];
		b.asDoubleBuffer().get(d);
		return d;
	}

	/* The reference of a level: every 2^l-th pixel of level 0 */
	static double refAt(double[] ref, int level, int x, int y) {

		return ref[(y << level) * W + (x << level)];
	}

	interface Setter {

		void set(boolean b);
	}

	static void check(String name, TiledPyramid p, boolean has64, Setter set64, double[] ref) throws Exception {

		set64.set(true);
		StringBuilder s = new StringBuilder(String.format("%-28s has64BitData %s, bit depth %d:", name, has64, p.getBitDepth()));
		boolean ok = has64 && p.getBitDepth() == 64;
		for(int l = 0; l < Math.min(3, p.getLevelCount()); l++) {
			ImageProcessor ip = PyramidView.readLevel(p, l, 0, 0, 0);
			double[] px = (double[])ip.getPixels();
			long bad = 0;
			for(int y = 0; y < ip.getHeight(); y++)
				for(int x = 0; x < ip.getWidth(); x++)
					if(px[y * ip.getWidth() + x] != refAt(ref, l, x, y))
						bad++;
			s.append(String.format(" level %d %s", l, bad == 0 ? "exact" : bad + " DIFFERENT"));
			ok &= bad == 0;
		}
		/* 32-bit (the default): float of the values */
		set64.set(false);
		ImageProcessor ip = PyramidView.readLevel(p, 0, 0, 0, 0);
		float[] f = (float[])ip.getPixels();
		long bad = 0, inexact = 0;
		for(int i = 0; i < f.length; i++) {
			if(f[i] != (float)ref[i])
				bad++;
			if(f[i] != ref[i])
				inexact++;
		}
		s.append(String.format("; 32-bit: bit depth %d, %s, %d%% not exact in float", p.getBitDepth(), bad == 0 ? "= float" : bad + " DIFFERENT", 100 * inexact / f.length));
		ok &= bad == 0 && p.getBitDepth() == 32;
		System.out.println(s + (ok ? "" : "  <-- FAIL"));
		if(!ok)
			failures++;
	}

	static void writeZarr(Path out, String type, double[] ref) throws Exception {

		dev.zarr.zarrjava.v3.DataType dt = type.equals("f64") ? dev.zarr.zarrjava.v3.DataType.FLOAT64
				: type.equals("u32") ? dev.zarr.zarrjava.v3.DataType.UINT32 : dev.zarr.zarrjava.v3.DataType.INT64;
		List<Axis> axes = List.of(new Axis("y", "space", null), new Axis("x", "space", null));
		MultiscaleImage image = MultiscaleImage.create(new FilesystemStore(out).resolve(), new MultiscalesEntry(new ArrayList<>(axes), new ArrayList<>()));
		for(int l = 0; l < 3; l++) {
			int w = (W + (1 << l) - 1) >> l, h = (H + (1 << l) - 1) >> l;
			var b = dev.zarr.zarrjava.v3.Array.metadataBuilder().withDataType(dt).withCodecs(c -> c.withZstd(3)).withFillValue(0).withShape(h, w).withChunkShape(256, 256)
					.withDimensionNames("y", "x");
			double s = 1 << l;
			image.createScaleLevel(String.valueOf(l), b.build(), List.of(new ScaleCoordinateTransformation(List.of(s, s), null)));
			dev.zarr.zarrjava.core.Array arr = image.openScaleLevel(l);
			Object px;
			ucar.ma2.DataType mt;
			if(type.equals("f64")) {
				double[] d = new double[w * h];
				for(int y = 0; y < h; y++)
					for(int x = 0; x < w; x++)
						d[y * w + x] = refAt(ref, l, x, y);
				px = d;
				mt = ucar.ma2.DataType.DOUBLE;
			} else if(type.equals("u32")) {
				int[] d = new int[w * h];
				for(int y = 0; y < h; y++)
					for(int x = 0; x < w; x++)
						d[y * w + x] = (int)(long)refAt(ref, l, x, y);
				px = d;
				mt = ucar.ma2.DataType.UINT;
			} else {
				long[] d = new long[w * h];
				for(int y = 0; y < h; y++)
					for(int x = 0; x < w; x++)
						d[y * w + x] = (long)refAt(ref, l, x, y);
				px = d;
				mt = ucar.ma2.DataType.LONG;
			}
			arr.write(new long[]{0, 0}, ucar.ma2.Array.factory(mt, new int[]{h, w}, px), true);
		}
	}

	/* The tools on the 64-bit float64 Zarr pyramid (the image: level 2, the pyramid view) against ImageJ on the whole level 0 */
	static void tools(Path scratch, double[] ref) throws Exception {

		ZarrImage z = ZarrImage.open(scratch.resolve("f64.ome.zarr").toString());
		z.set64Bit(true);
		ImagePlus imp = Zarr_Reader.open(z, 2, false, true);
		Calibration cal = imp.getCalibration();
		cal.setUnit("pixel");
		cal.pixelWidth = cal.pixelHeight = 4;
		PyramidView view = (PyramidView)imp.getViewportProvider();
		System.out.printf("pyramid image: type %d (GRAY64 = %d), bit depth %d, %d x %d%n", imp.getType(), ImagePlus.GRAY64, imp.getBitDepth(), imp.getWidth(), imp.getHeight());
		if(imp.getBitDepth() != 64)
			failures++;
		ImageProcessor whole = PyramidView.readLevel(z, 0, 0, 0, 0);
		ImagePlus wimp = new ImagePlus("whole", whole);
		Calibration wcal = new Calibration();
		wcal.setUnit("pixel");
		wimp.setCalibration(wcal);
		/* Measure */
		int all = Measurements.AREA | Measurements.MEAN | Measurements.STD_DEV | Measurements.MIN_MAX | Measurements.CENTROID | Measurements.CENTER_OF_MASS
				| Measurements.INTEGRATED_DENSITY | Measurements.SKEWNESS | Measurements.KURTOSIS | Measurements.MEDIAN | Measurements.MODE;
		Roi[] rois = {new Roi(30, 40, 160, 120), new OvalRoi(100, 80, 120, 90), new PolygonRoi(new float[]{150, 330, 310, 160}, new float[]{20, 40, 210, 190}, 4, Roi.POLYGON)};
		/* Against ImageJ: the geometry; against an exact two-pass computation: the moments (ImageJ's sum2 - sum^2/n loses the precision with values of 1e9) */
		String[] cols = {"Area", "Min", "Max", "X", "Y", "XM", "YM"};
		for(Roi roi : rois) {
			ResultsTable pr = new ResultsTable();
			Pyramid_Measure.measure(imp, 0, roi, all, pr);
			wimp.setRoi(PyramidTools.toLevel(roi, 4, 4));
			ResultsTable ir = new ResultsTable();
			new Analyzer(wimp, all, ir).measure();
			double worst = 0;
			StringBuilder d = new StringBuilder();
			for(String c : cols) {
				double x = pr.getValue(c, 0), y = ir.getValue(c, 0);
				double rel = x == y ? 0 : Math.abs(x - y) / Math.max(1e-300, Math.abs(y));
				worst = Math.max(worst, rel);
				if(rel > 1e-9)
					d.append(String.format(" %s %.17g/%.17g", c, x, y));
			}
			double[] e = exact(whole, wimp.getRoi());
			String[] mcols = {"Mean", "StdDev", "Skew", "Kurt", "RawIntDen"};
			for(int k = 0; k < mcols.length; k++) {
				double x = pr.getValue(mcols[k], 0);
				double rel = x == e[k] ? 0 : Math.abs(x - e[k]) / Math.max(1e-300, Math.abs(e[k]));
				/* Skewness and kurtosis: one pass (as ImageJ) of the 3rd and 4th moments, about 1e-7 */
				if(mcols[k].equals("Skew") || mcols[k].equals("Kurt"))
					rel /= 1000;
				worst = Math.max(worst, rel);
				if(rel > 1e-9)
					d.append(String.format(" %s %.17g/exact %.17g", mcols[k], x, e[k]));
			}
			System.out.printf("measure %-9s mean %.6f, SD %.6f (exact %.6f, ImageJ %.6f), median %.4f (ImageJ %.4f): max rel. difference %.1g%s%n", roi.getTypeAsString(),
					pr.getValue("Mean", 0), pr.getValue("StdDev", 0), e[1], ir.getValue("StdDev", 0), pr.getValue("Median", 0), ir.getValue("Median", 0), worst, d);
			if(worst > 1e-9)
				failures++;
		}
		wimp.deleteRoi();
		/* Analyze Particles: the blobs (1000 above the background) */
		double lower = 1e9 + 500, upper = 1e9 + 2000;
		ResultsTable tiled = Pyramid_Particles.analyze(imp, 0, lower, upper, new double[]{0, Double.POSITIVE_INFINITY}, new double[]{0, 1}, 512, 64, false, false, false, false, false);
		whole.setThreshold(lower, upper, ImageProcessor.NO_LUT_UPDATE);
		ResultsTable direct = new ResultsTable();
		new ParticleAnalyzer(ParticleAnalyzer.SHOW_NONE, Measurements.AREA | Measurements.CENTROID | Measurements.MEAN, direct, 0, Double.POSITIVE_INFINITY).analyze(wimp, whole);
		double at = sum(tiled, "Area"), ad = sum(direct, "Area"), xt = sum(tiled, "X"), xd = sum(direct, "X"), mt = sum(tiled, "Mean"), md = sum(direct, "Mean");
		boolean pEq = tiled.size() == direct.size() && Math.abs(at - ad) < 1e-6 && Math.abs(xt - xd) < 1e-6 * Math.max(1, xd);
		System.out.printf("particles level 0: tiled %d, area %.0f, sum X %.3f, sum mean %.6f; ImageJ %d, area %.0f, sum X %.3f, sum mean %.6f -> %s%n", tiled.size(), at, xt, mt,
				direct.size(), ad, xd, md, pEq ? "EQUAL" : "DIFFERENT");
		if(!pEq || tiled.size() == 0)
			failures++;
		/* Extract Region (level 0) */
		ImagePlus ex = Pyramid_Extract.extract(imp, view, 0, new Rectangle2D.Double(50, 60, 100, 70), false);
		ImageProcessor eip = ex.getProcessor();
		long bad = 0;
		for(int y = 0; y < eip.getHeight(); y++)
			for(int x = 0; x < eip.getWidth(); x++)
				if(((double[])eip.getPixels())[y * eip.getWidth() + x] != ref[(240 + y) * W + 200 + x]) // the region at 4 x (50, 60)
					bad++;
		System.out.printf("extract level 0 (%d x %d, bit depth %d): %s%n", eip.getWidth(), eip.getHeight(), ex.getBitDepth(), bad == 0 ? "exact" : bad + " DIFFERENT");
		if(bad != 0 || ex.getBitDepth() != 64)
			failures++;
		/* The status value: from a loaded tile of level 0 */
		z.readTile(0, 0, 0, 0, 1, 1);
		double[] v = view.getPixelValue(0, 0, 0, 70.3, 80.6);
		double want = ref[(int)v[2] * W + (int)v[1]];
		System.out.printf("status value at level 0 (%d, %d): %.17g, reference %.17g -> %s%n", (long)v[1], (long)v[2], v[0], want, v[0] == want ? "exact" : "DIFFERENT");
		if(v[0] != want)
			failures++;
		/* Save As OME-Zarr (full resolution): float64, read back exactly */
		Path out = scratch.resolve("saved64.ome.zarr");
		if(Files.exists(out))
			try(var st = Files.walk(out)) {
				st.sorted(java.util.Comparator.reverseOrder()).forEach(q -> q.toFile().delete());
			}
		Zarr_Writer.save(imp, out.toString(), "full", "256", "false");
		ZarrImage back = ZarrImage.open(out.toString());
		back.set64Bit(true);
		double[] b0 = (double[])PyramidView.readLevel(back, 0, 0, 0, 0).getPixels();
		bad = 0;
		for(int i = 0; i < b0.length; i++)
			if(b0[i] != ref[i])
				bad++;
		System.out.printf("save as OME-Zarr: data type %s, %d levels, level 0 %s%n", back.getDataTypeName(), back.getLevelCount(), bad == 0 ? "exact" : bad + " DIFFERENT");
		if(bad != 0 || !back.getDataTypeName().equals("float64"))
			failures++;
		back.close();
		view.close();
		z.close();
	}

	/* Mean, SD, skewness, kurtosis (as ImageJ: population moments, kurtosis - 3) and the sum of the pixels in the selection: two passes in double */
	static double[] exact(ImageProcessor ip, Roi roi) {

		java.awt.Rectangle r = roi.getBounds();
		ImageProcessor mask = roi.getMask();
		double sum = 0;
		long n = 0;
		for(int y = 0; y < r.height; y++)
			for(int x = 0; x < r.width; x++)
				if(mask == null || mask.get(x, y) != 0) {
					sum += ((double[])ip.getPixels())[(r.y + y) * ip.getWidth() + r.x + x];
					n++;
				}
		double mean = sum / n, m2 = 0, m3 = 0, m4 = 0;
		for(int y = 0; y < r.height; y++)
			for(int x = 0; x < r.width; x++)
				if(mask == null || mask.get(x, y) != 0) {
					double d = ((double[])ip.getPixels())[(r.y + y) * ip.getWidth() + r.x + x] - mean;
					m2 += d * d;
					m3 += d * d * d;
					m4 += d * d * d * d;
				}
		double sd = Math.sqrt(m2 / (n - 1)), var0 = m2 / n;
		return new double[]{mean, sd, m3 / n / Math.pow(var0, 1.5), m4 / n / (var0 * var0) - 3, sum};
	}

	static double sum(ResultsTable rt, String col) {

		int c = rt.getColumnIndex(col);
		double s = 0;
		for(int i = 0; i < rt.size(); i++)
			s += rt.getValueAsDouble(c, i);
		return s;
	}
}
