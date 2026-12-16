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

import ij.IJ;
import ij.ImagePlus;
import ij.gui.ViewportProvider;
import ij.process.ImageProcessor;

/**
 * A huge remote stack (http): open, pyramid view on a coarse level, a deep slice at full resolution;
 * writes level-0 regions for an independent check. call("zarrswt.RemoteStackCheck.start", url, dir, logFile)
 */
public class RemoteStackCheck {

	static final List<String> log = new ArrayList<>();

	public static String start(String url, String dir, String logFile) {

		new Thread(() -> {
			try {
				while(IJ.macroRunning())
					Thread.sleep(100);
				run(url, Path.of(dir));
			} catch(Throwable e) {
				log.add("ERROR " + e);
				for(StackTraceElement s : e.getStackTrace())
					if(s.getClassName().contains("zarr"))
						log.add("  " + s);
			}
			try {
				Files.write(Path.of(logFile), log);
			} catch(Exception e) {
			}
			System.exit(0);
		}).start();
		return "started";
	}

	static double secs(long t0) {

		return (System.nanoTime() - t0) / 1e9;
	}

	static void run(String url, Path dir) throws Exception {

		long t0 = System.nanoTime();
		ZarrImage z = ZarrImage.open(url);
		log.add(String.format("opened %s in %.2f s: %d levels, %s, units %s/%s", z.getName(), secs(t0), z.getLevelCount(), z.getDataTypeName(), z.getUnitXY(), z.getUnitZ()));
		for(int l = 0; l < z.getLevelCount(); l++) {
			ZarrImage.Level lv = z.getLevel(l);
			log.add(String.format("  level %d: %d x %d, z %d, c %d, t %d, chunks %d x %d x %d", l, lv.size(ZarrImage.X), lv.size(ZarrImage.Y), lv.size(ZarrImage.Z),
					lv.size(ZarrImage.C), lv.size(ZarrImage.T), lv.chunk(ZarrImage.X), lv.chunk(ZarrImage.Y), lv.chunk(ZarrImage.Z)));
		}
		int ovl = Math.min(z.getLevelCount() - 1, 3);
		for(boolean virtual : new boolean[]{true, false}) {
			long t1 = System.nanoTime();
			ImagePlus imp = Zarr_Reader.open(z, ovl, virtual, true);
			imp.show();
			log.add(String.format("%s: level %d, %d x %d x %d slices in %.2f s, pixel %.3f x %.3f x %.3f %s", virtual ? "virtual" : "in memory", ovl, imp.getWidth(),
					imp.getHeight(), imp.getNSlices(), secs(t1), imp.getCalibration().pixelWidth, imp.getCalibration().pixelHeight, imp.getCalibration().pixelDepth,
					imp.getCalibration().getUnit()));
			PyramidView view = PyramidTools.viewOf(imp, false);
			ViewportProvider vp = imp.getViewportProvider();
			double s = (double)z.getWidth(0) / imp.getWidth();
			int fx = z.getWidth(0) / 2, fy = z.getHeight(0) / 2;
			for(int k = 0; k < 2; k++) {
				int slice = k == 0 ? imp.getNSlices() * 3 / 5 + 3 : imp.getNSlices() / 7 + 5;
				t1 = System.nanoTime();
				imp.setSlice(slice);
				imp.getProcessor();
				double tOv = secs(t1);
				int z0 = view.levelZ(0, slice - 1);
				t1 = System.nanoTime();
				double[] pv = null;
				for(int i = 0; i < 1200; i++) {
					vp.getViewportPixels(0, slice - 1, 0, (int)(fx / s), (int)(fy / s), (int)(512 / s), (int)(512 / s), 512, 512);
					pv = vp.getPixelValue(0, slice - 1, 0, (fx + 100.5 + 37 * k) / s, (fy + 100.5) / s);
					if(pv != null && pv[3] >= s - 1e-9)
						break;
					Thread.sleep(50);
				}
				ImageProcessor one = PyramidView.readRegion(z, 0, 0, 0, z0, (int)pv[1], (int)pv[2], 1, 1, false);
				/* The overview plane shown: the plane of the level containing level-0 z */
				int zo = view.levelZ(ovl, slice - 1);
				log.add(String.format("  slice %d (overview %.2f s): level-0 plane %d, overview plane %d; full resolution in %.1f s; value at %.0f,%.0f: %.0f, level 0: %d -> %s",
						slice, tOv, z0, zo, secs(t1), pv[1], pv[2], pv[0], one.get(0), pv[0] == one.get(0) ? "equal" : "DIFFERENT"));
			}
			imp.close();
		}
		/* Level-0 regions for the independent check: raw bytes */
		int fx = z.getWidth(0) / 2, fy = z.getHeight(0) / 2;
		int[][] regions = {{fx, fy, 3820}, {100, 100, 0}, {z.getWidth(0) - 300, z.getHeight(0) - 300, z.getLevel(0).size(ZarrImage.Z) - 1}};
		for(int[] r : regions) {
			t0 = System.nanoTime();
			ImageProcessor ip = PyramidView.readRegion(z, 0, 0, 0, r[2], r[0], r[1], 300, 300, true);
			byte[] b = new byte[300 * 300];
			for(int k = 0; k < b.length; k++)
				b[k] = (byte)ip.get(k);
			Files.write(dir.resolve("remote_" + r[0] + "_" + r[1] + "_" + r[2] + ".raw"), b);
			log.add(String.format("level 0 region 300 x 300 at x %d y %d z %d read in %.1f s", r[0], r[1], r[2], secs(t0)));
		}
		log.add("done");
	}
}
