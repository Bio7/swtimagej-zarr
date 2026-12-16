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

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ij.IJ;
import ij.ImagePlus;
import ij.gui.ViewportProvider;
import ij.measure.Calibration;
import ij.process.ShortProcessor;

/**
 * A large stack as pyramid: writes W x W x nc x nz (uint16, a known function of c, z, x, y), opens it
 * with the pyramid view (virtual and in memory) and checks full-resolution pixels of several planes.
 * call("zarrswt.StackCheck.start", dir, width, nc, nz, logFile)
 */
public class StackCheck {

	static final List<String> log = new ArrayList<>();

	static int f(int c, int z, int x, int y) {

		return ((x >> 4) + (y >> 4) + z * 517 + c * 9001 + ((x ^ y) & 7)) & 0xffff;
	}

	public static String start(String dir, String width, String nc, String nz, String logFile) {

		new Thread(() -> {
			try {
				while(IJ.macroRunning())
					Thread.sleep(100);
				run(Path.of(dir), Integer.parseInt(width), Integer.parseInt(nc), Integer.parseInt(nz));
			} catch(Throwable e) {
				log.add("ERROR " + e);
				for(StackTraceElement s : e.getStackTrace())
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

	static void run(Path dir, int w, int nc, int nz) throws Exception {

		Path out = dir.resolve("stack.ome.zarr");
		MakeTestData.deleteTree(out);
		long t0 = System.currentTimeMillis();
		Calibration cal = new Calibration();
		cal.pixelWidth = cal.pixelHeight = 0.5;
		cal.pixelDepth = 2;
		cal.setUnit("micron");
		int chunk = 512, levels = OmeZarrWriter.autoLevels(w, w, chunk);
		OmeZarrWriter wr = new OmeZarrWriter(out, w, w, nc, nz, 1, 16, false, chunk, levels, cal);
		ExecutorService pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors());
		int band = 2048;
		List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
		for(int c = 0; c < nc; c++)
			for(int z = 0; z < nz; z++)
				for(int by = 0; by < w; by += band)
					for(int bx = 0; bx < w; bx += band) {
						int cc = c, zz = z, x0 = bx, y0 = by;
						fs.add(pool.submit(() -> {
							ShortProcessor ip = new ShortProcessor(band, band);
							short[] p = (short[])ip.getPixels();
							for(int y = 0; y < band; y++)
								for(int x = 0; x < band; x++)
									p[y * band + x] = (short)f(cc, zz, x0 + x, y0 + y);
							wr.writeBlock(0, cc, zz, x0, y0, ip);
							return null;
						}));
					}
		for(var fu : fs)
			fu.get();
		wr.buildLevels(pool, null);
		pool.shutdown();
		double raw = (double)w * w * 2 * nc * nz;
		long disk = Files.walk(out).filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
		log.add(String.format("written %d x %d x %d c x %d z uint16 (%.1f GB raw, %.2f GB on disk), %d levels in %.1f s", w, w, nc, nz, raw / 1e9, disk / 1e9, levels,
				(System.currentTimeMillis() - t0) / 1000.0));
		ZarrImage z = ZarrImage.open(out.toString());
		int overview = Math.min(z.getLevelCount() - 1, 3);
		for(boolean virtual : new boolean[]{true, false}) {
			t0 = System.currentTimeMillis();
			ImagePlus imp = Zarr_Reader.open(z, overview, virtual, true);
			imp.show();
			log.add(String.format("%s: opened level %d (%d x %d, %d planes, c %d z %d, %s) in %.2f s, provider %b", virtual ? "virtual" : "in memory", overview,
					imp.getWidth(), imp.getHeight(), imp.getStackSize(), imp.getNChannels(), imp.getNSlices(), imp.getStack().isVirtual() ? "virtual stack" : "in memory",
					(System.currentTimeMillis() - t0) / 1000.0, imp.getViewportProvider() != null));
			ViewportProvider vp = imp.getViewportProvider();
			int bad = 0, checked = 0;
			java.util.Random rnd = new java.util.Random(7);
			for(int k = 0; k < 12; k++) {
				int c = rnd.nextInt(nc), zz = rnd.nextInt(nz);
				int x = rnd.nextInt(w - 64), y = rnd.nextInt(w - 64);
				imp.setPosition(c + 1, zz + 1, 1);
				/* Full resolution viewport of 64 x 64 pixels (the image is level 'overview') */
				double s = Math.pow(2, overview);
				ij.process.ImageProcessor ip = null;
				for(int tries = 0; tries < 100; tries++) {
					ip = vp.getViewportPixels(c, zz, 0, (int)(x / s), (int)(y / s), (int)(64 / s), (int)(64 / s), 64, 64);
					double[] pv = vp.getPixelValue(c, zz, 0, x / s, y / s);
					if(pv != null && pv[3] >= s - 1e-9)
						break;
					Thread.sleep(50);
				}
				double[] pv = vp.getPixelValue(c, zz, 0, (x + 0.5) / s, (y + 0.5) / s);
				checked++;
				int expected = f(c, zz, (int)pv[1], (int)pv[2]);
				if(pv[0] != expected) {
					bad++;
					log.add(String.format("  c %d z %d at %.0f,%.0f: %.0f expected %d (detail %.0f)", c, zz, pv[1], pv[2], pv[0], expected, pv[3]));
				}
			}
			/* Direct region reads of level 0 */
			for(int k = 0; k < 6; k++) {
				int c = rnd.nextInt(nc), zz = rnd.nextInt(nz), x = rnd.nextInt(w - 300), y = rnd.nextInt(w - 300);
				ij.process.ImageProcessor r = PyramidView.readRegion(z, 0, 0, c, zz, x, y, 300, 300, true);
				for(int yy = 0; yy < 300; yy += 7)
					for(int xx = 0; xx < 300; xx += 7) {
						checked++;
						if(r.get(xx, yy) != f(c, zz, x + xx, y + yy))
							bad++;
					}
			}
			Method st = ImagePlus.class.getDeclaredMethod("getProviderStatus", int.class, int.class);
			st.setAccessible(true);
			log.add("  " + checked + " checked, " + bad + " wrong; status: " + st.invoke(imp, 100, 100));
			imp.changes = false;
			imp.close();
		}
		MakeTestData.deleteTree(out);
		log.add("deleted the test stack; done");
	}
}
