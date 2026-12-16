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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import ij.IJ;
import ij.ImagePlus;
import ij.process.ImageProcessor;
import zarrswt.PyramidView;

/**
 * Compares FitsPyramid with ImageJ's FITS reader (all levels: level k must be every 2^k-th pixel
 * of ImageJ's image) and, for files ImageJ cannot read (an IMAGE extension), with a reference
 * written by astropy (raw little-endian float32, top row first: "name.ref").
 * Run inside ImageJ: call("fitsswt.FitsCheck.start", "dir", "file1;file2", "log").
 */
public class FitsCheck {

	public static String start(String dir, String files, String log) {

		new Thread(() -> {
			List<String> out = new ArrayList<>();
			try {
				while(IJ.macroRunning())
					Thread.sleep(100);
				boolean all = true;
				for(String name : files.split(";")) {
					try {
						all &= check(Path.of(dir, name), out);
					} catch(Throwable e) {
						out.add(name + ": ERROR " + e);
						all = false;
					}
					Files.write(Path.of(log), out);
				}
				out.add(all ? "ALL EQUAL" : "DIFFERENCES");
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

	static boolean check(Path file, List<String> out) throws Exception {

		String name = file.getFileName().toString();
		long t0 = System.nanoTime();
		FitsPyramid fits = FitsPyramid.open(file.toString());
		double tOpen = (System.nanoTime() - t0) / 1e6;
		ImageProcessor ref;
		Path refFile = Path.of(file.toString().replace(".fits", ".ref"));
		String refName;
		if(Files.exists(refFile)) {
			ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(refFile)).order(ByteOrder.LITTLE_ENDIAN);
			float[] px = new float[fits.getWidth(0) * fits.getHeight(0)];
			b.asFloatBuffer().get(px);
			ref = new ij.process.FloatProcessor(fits.getWidth(0), fits.getHeight(0), px);
			refName = "astropy";
		} else {
			ij.plugin.FITS_Reader r = new ij.plugin.FITS_Reader();
			r.run(file.toString());
			ref = r.getProcessor();
			refName = "ImageJ";
			boolean calOk = r.getCalibration().isSigned16Bit() == fits.isSigned16();
			if(!calOk)
				out.add(name + ": signed 16-bit calibration differs (ImageJ " + r.getCalibration().isSigned16Bit() + ")");
		}
		boolean ok = ref.getWidth() == fits.getWidth(0) && ref.getHeight() == fits.getHeight(0);
		StringBuilder s = new StringBuilder(String.format("%-14s BITPIX %3d, %d x %d, %d levels, header %.1f ms; vs %s:", name, fits.getBitpix(), fits.getWidth(0),
				fits.getHeight(0), fits.getLevelCount(), tOpen, refName));
		for(int level = 0; level < fits.getLevelCount() && ok; level++) {
			ImageProcessor ip = PyramidView.readLevel(fits, level, 0, 0, 0);
			int f = 1 << level;
			double maxDiff = 0;
			for(int y = 0; y < ip.getHeight(); y++)
				for(int x = 0; x < ip.getWidth(); x++) {
					double a = ip.getPixelValue(x, y), e = ref.getPixelValue(x * f, y * f);
					if(ip.getBitDepth() != 32) {
						a = ip.getPixel(x, y);
						e = ref.getPixel(x * f, y * f);
					}
					maxDiff = Math.max(maxDiff, Math.abs(a - e));
				}
			ok &= maxDiff == 0;
			s.append(String.format(" L%d %s", level, maxDiff == 0 ? "=" : "max diff " + maxDiff));
		}
		out.add(s + (ok ? "  EQUAL" : "  DIFFERENT"));
		fits.close();
		return ok;
	}
}
