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
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import ij.IJ;
import ij.ImagePlus;
import ij.gui.OvalRoi;
import ij.gui.Roi;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.Zoom;
import ij.plugin.filter.Analyzer;
import ij.process.ColorProcessor;
import ij.process.ImageProcessor;
import tiffswt.TiffPyramid;
import tiffswt.Tiff_Pyramid_Reader;

/**
 * Real slides (TIFF/SVS): pyramid view, Measure (level 0) versus ImageJ, Process Pyramid with Macro on RGB,
 * Save As OME-Zarr Pyramid from the full resolution (regions equal), the result opened again.
 * call("zarrswt.RealSlideCheck.start", "file1;file2", scratch, logFile)
 */
public class RealSlideCheck {

	static final List<String> log = new ArrayList<>();
	static final int M = Measurements.AREA | Measurements.MEAN | Measurements.STD_DEV | Measurements.MODE | Measurements.MIN_MAX | Measurements.CENTROID
			| Measurements.CENTER_OF_MASS | Measurements.RECT | Measurements.INTEGRATED_DENSITY | Measurements.MEDIAN | Measurements.SKEWNESS | Measurements.KURTOSIS;

	public static String start(String files, String scratch, String logFile) {

		new Thread(() -> {
			try {
				while(IJ.macroRunning())
					Thread.sleep(100);
				for(String f : files.split(";"))
					try {
						run(Path.of(f), Path.of(scratch));
					} catch(Throwable e) {
						log.add("ERROR " + f + ": " + e);
						for(StackTraceElement s : e.getStackTrace())
							if(s.getClassName().contains("swt") && !s.getClassName().startsWith("org.eclipse"))
								log.add("  " + s);
					}
			} catch(Throwable e) {
				log.add("ERROR " + e);
			}
			try {
				Files.write(Path.of(logFile), log);
			} catch(Exception e) {
			}
			System.exit(0);
		}).start();
		return "started";
	}

	static String cmp(ResultsTable a, ResultsTable b, double ox, double oy) {

		StringBuilder s = new StringBuilder();
		int same = 0, n = 0;
		for(String c : b.getHeadings()) {
			if(!b.columnExists(c) || !a.columnExists(c) || c.equals(" ") || c.equals("Label"))
				continue;
			n++;
			double x = a.getValue(c, 0), y = b.getValue(c, 0);
			/* The reference is the extracted region: its positions are relative to the region */
			if(c.equals("X") || c.equals("XM") || c.equals("BX"))
				y += ox;
			if(c.equals("Y") || c.equals("YM") || c.equals("BY"))
				y += oy;
			if(Math.abs(x - y) <= 1e-6 * Math.max(1, Math.abs(y)))
				same++;
			else
				s.append(String.format(" %s %.6g vs %.6g;", c, x, y));
		}
		return same + "/" + n + " columns equal" + s;
	}

	static void run(Path file, Path dir) throws Exception {

		String name = file.getFileName().toString();
		long t0 = System.nanoTime();
		TiffPyramid tiff = TiffPyramid.open(file);
		int last = tiff.getLevelCount() - 1;
		ImagePlus imp = Tiff_Pyramid_Reader.open(tiff, last, true);
		imp.show();
		log.add(String.format("%s: %d x %d, %d levels; opened level %d (%d x %d) in %.2f s; pyramid view %b, pixel %.4f %s", name, tiff.getWidth(0), tiff.getHeight(0),
				tiff.getLevelCount(), last, imp.getWidth(), imp.getHeight(), (System.nanoTime() - t0) / 1e9, imp.getViewportProvider() != null,
				imp.getCalibration().pixelWidth * imp.getWidth() / tiff.getWidth(0), imp.getCalibration().getUnit()));
		Thread.sleep(1000);
		double s = (double)tiff.getWidth(0) / imp.getWidth();
		/* Regions in tissue: the darkest of a coarse grid (the background of a slide is bright) */
		ImageProcessor ov = imp.getProcessor().convertToByte(false);
		int best = 0;
		double bestMean = 999;
		int g = 8;
		for(int k = 0; k < g * g; k++) {
			ov.setRoi((k % g) * ov.getWidth() / g, (k / g) * ov.getHeight() / g, ov.getWidth() / g, ov.getHeight() / g);
			double m = ov.getStats().mean;
			if(m < bestMean) {
				bestMean = m;
				best = k;
			}
		}
		int cx = (int)(((best % g) + 0.5) * imp.getWidth() / g * s), cy = (int)(((best / g) + 0.5) * imp.getHeight() / g * s);
		/* Measure at level 0 versus ImageJ on the extracted full-resolution region */
		if(imp.getViewportProvider() != null) {
			int rw = Math.min(1800, tiff.getWidth(0) / 4), rh = Math.min(1300, tiff.getHeight(0) / 4);
			int x0 = Math.max(0, Math.min(tiff.getWidth(0) - rw, cx - rw / 2)), y0 = Math.max(0, Math.min(tiff.getHeight(0) - rh, cy - rh / 2));
			ImageProcessor full = PyramidView.readRegion(tiff, 0, 0, 0, 0, x0, y0, rw, rh, true);
			ImagePlus ref = new ImagePlus("ref", full);
			ref.getCalibration().pixelWidth = imp.getCalibration().pixelWidth / s;
			ref.getCalibration().pixelHeight = imp.getCalibration().pixelHeight * imp.getHeight() / tiff.getHeight(0);
			ref.getCalibration().setUnit(imp.getCalibration().getUnit());
			for(int kind = 0; kind < 2; kind++) {
				double sy = (double)tiff.getHeight(0) / imp.getHeight();
				Roi r = kind == 0 ? new Roi(x0 / s, y0 / sy, rw / s, rh / sy) : new OvalRoi(x0 / s, y0 / sy, rw / s, rh / sy);
				t0 = System.nanoTime();
				ResultsTable a = new ResultsTable();
				Pyramid_Measure.measure(imp, 0, r, M, a);
				double tm = (System.nanoTime() - t0) / 1e9;
				ResultsTable b = new ResultsTable();
				ref.setRoi(kind == 0 ? new Roi(0, 0, rw, rh) : new OvalRoi(0, 0, rw, rh));
				new Analyzer(ref, M, b).measure();
				log.add(String.format("  Measure level 0 %s %d x %d at %d,%d (%.2f s): %s; BX %.4f vs %.4f (+offset)", kind == 0 ? "rectangle" : "oval", rw, rh, x0, y0, tm,
						cmp(a, b, x0 * ref.getCalibration().pixelWidth, y0 * ref.getCalibration().pixelHeight), a.getValue("BX", 0), b.getValue("BX", 0) + x0 * ref.getCalibration().pixelWidth));
			}
			/* Process Pyramid with Macro on the RGB slide: 8-bit of level 1, compared with the direct conversion */
			if(tiff.getLevelCount() > 1) {
				Path out = dir.resolve("proc.ome.zarr");
				MakeTestData.deleteTree(out);
				t0 = System.nanoTime();
				Pyramid_Process.process(imp, 1, "run(\"8-bit\");", 0, 2048, out.toString(), false);
				double tp = (System.nanoTime() - t0) / 1e9;
				ZarrImage pz = ZarrImage.open(out.toString());
				int px = (int)(x0 / ((double)tiff.getWidth(0) / tiff.getWidth(1))), py = (int)(y0 / ((double)tiff.getWidth(0) / tiff.getWidth(1)));
				int pw = Math.min(500, tiff.getWidth(1) - px), ph = Math.min(500, tiff.getHeight(1) - py);
				ImageProcessor want = PyramidView.readRegion(tiff, 1, 0, 0, 0, px, py, pw, ph, false).convertToByte(false);
				ImageProcessor got = PyramidView.readRegion(pz, 0, 0, 0, 0, px, py, pw, ph, false);
				int diff = 0;
				for(int k = 0; k < want.getPixelCount(); k++)
					if(want.get(k) != got.get(k))
						diff++;
				log.add(String.format("  Process with Macro (8-bit) on level 1 %d x %d: %.1f s, %s, %d of %d pixels differ from the direct conversion", tiff.getWidth(1),
						tiff.getHeight(1), tp, pz.getDataTypeName(), diff, want.getPixelCount()));
				pz.close();
				MakeTestData.deleteTree(out);
			}
		}
		/* Save As OME-Zarr Pyramid from the full resolution */
		Path out = dir.resolve(name + ".ome.zarr");
		MakeTestData.deleteTree(out);
		t0 = System.nanoTime();
		/* The full resolution only if the output (estimated: 3 bytes per pixel, zstd about 1:2) fits easily */
		double estimate = (double)tiff.getWidth(0) * tiff.getHeight(0) * 3 / 2 * 1.34;
		boolean full = imp.getViewportProvider() != null && estimate < 0.3 * Files.getFileStore(dir).getUsableSpace();
		if(imp.getViewportProvider() != null && !full)
			log.add(String.format("  Save As: the full resolution would need about %.0f GB: the overview level is saved", estimate / 1e9));
		String res = Zarr_Writer.save(imp, out.toString(), full ? "full" : "image", "512", "false");
		double ts = (System.nanoTime() - t0) / 1e9;
		long disk = Files.walk(out).filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
		ZarrImage z = ZarrImage.open(out.toString());
		Random rnd = new Random(5);
		long diff = 0, n = 0;
		for(int i = 0; i < 20; i++) {
			int sl = full ? 0 : last;
			int w = Math.min(300, tiff.getWidth(sl)), h = Math.min(300, tiff.getHeight(sl));
			int x = rnd.nextInt(tiff.getWidth(sl) - w + 1), y = rnd.nextInt(tiff.getHeight(sl) - h + 1);
			if(i == 19) {
				x = tiff.getWidth(sl) - w;
				y = tiff.getHeight(sl) - h;
			}
			ColorProcessor o = (ColorProcessor)PyramidView.readRegion(tiff, sl, 0, 0, 0, x, y, w, h, false);
			for(int c = 0; c < 3; c++) {
				ImageProcessor b = PyramidView.readRegion(z, 0, 0, c, 0, x, y, w, h, false);
				ImageProcessor oo = o.getChannel(c + 1, null);
				for(int k = 0; k < oo.getPixelCount(); k++, n++)
					if(oo.get(k) != b.get(k))
						diff++;
			}
		}
		log.add(String.format("  Save As OME-Zarr (" + (full ? "full resolution" : "overview") + "): %.1f s (%.0f MP/s), %d levels, %s, %.2f GB on disk (TIFF %.2f GB); %d of %d values differ in 20 regions",
				ts, (double)tiff.getWidth(full ? 0 : last) * tiff.getHeight(full ? 0 : last) / ts / 1e6, z.getLevelCount(), z.getDataTypeName(), disk / 1e9, Files.size(file) / 1e9, diff, n));
		/* The result opened again with the pyramid view */
		int ovl = PyramidView.suggestOverview(z, 4);
		ImagePlus back = Zarr_Reader.open(z, ovl, false, true);
		log.add(String.format("  reopened: %s, %d channels, composite %b, LUTs %s, pixel %.4f %s, pyramid view %b", back.getTitle(), back.getNChannels(),
				back.isComposite(), back.isComposite() ? java.util.Arrays.stream(((ij.CompositeImage)back).getLuts()).map(l -> String.format("%06x", l.getRGB(255) & 0xffffff)).toList() : "-",
				back.getCalibration().pixelWidth * back.getWidth() / z.getWidth(0), back.getCalibration().getUnit(), back.getViewportProvider() != null));
		back.close();
		z.close();
		MakeTestData.deleteTree(out);
		/* Zoomed in on tissue for a screenshot */
		if(imp.getViewportProvider() != null) {
			Zoom.set(imp, 8, (int)(cx / s), (int)(cy / s));
			Thread.sleep(4000);
			Files.writeString(dir.resolve("ready_" + name), "x");
			Thread.sleep(6000);
		}
		imp.changes = false;
		imp.close();
		tiff.close();
	}
}
