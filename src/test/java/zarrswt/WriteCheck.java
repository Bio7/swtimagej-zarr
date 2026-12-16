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

import java.nio.file.Path;
import java.util.Random;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.measure.Calibration;
import ij.process.ColorProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.ShortProcessor;
import tiffswt.TiffPyramid;
import tiffswt.Tiff_Pyramid_Reader;

/**
 * Checks Save As OME-Zarr Pyramid: images saved and read again (pixels, dimensions,
 * calibration, channel colors and ranges, the 2 x 2 mean levels) and pyramid conversions.
 * Arguments: scratch folder, [tiff pyramid], [zarr pyramid].
 */
public class WriteCheck {

	static boolean ok = true;

	public static void main(String[] a) throws Exception {

		Path dir = Path.of(a[0]);
		/* 1. 16-bit composite hyperstack c3 z4 t2 */
		int w = 1500, h = 1100;
		ImageStack st = new ImageStack(w, h);
		Random r = new Random(1);
		for(int i = 0; i < 24; i++) {
			short[] px = new short[w * h];
			for(int k = 0; k < px.length; k++)
				px[k] = (short)(r.nextInt(4000) + (k % w) * 10);
			st.addSlice("", new ShortProcessor(w, h, px, null));
		}
		ImagePlus hs = new ImagePlus("hyper", st);
		hs.setDimensions(3, 4, 2);
		CompositeImage ci = new CompositeImage(hs, IJ.COMPOSITE);
		ci.setChannelLut(LUT.createLutFromColor(java.awt.Color.magenta), 1);
		ci.setChannelLut(LUT.createLutFromColor(java.awt.Color.green), 2);
		ci.setChannelLut(LUT.createLutFromColor(java.awt.Color.cyan), 3);
		for(int c = 1; c <= 3; c++) {
			ci.setC(c);
			ci.setDisplayRange(100 * c, 9000 + 1000 * c);
		}
		Calibration cal = ci.getCalibration();
		cal.pixelWidth = cal.pixelHeight = 0.3;
		cal.pixelDepth = 1.5;
		cal.setUnit("µm");
		cal.frameInterval = 2;
		cal.setTimeUnit("sec");
		roundTrip(ci, dir.resolve("hyper.ome.zarr"));
		/* 2. RGB */
		ColorProcessor cp = new ColorProcessor(2000, 1500);
		int[] rgb = (int[])cp.getPixels();
		for(int k = 0; k < rgb.length; k++)
			rgb[k] = r.nextInt(0x1000000);
		roundTrip(new ImagePlus("rgb", cp), dir.resolve("rgb.ome.zarr"));
		/* 3. 32-bit */
		FloatProcessor fp = new FloatProcessor(1000, 700);
		float[] f = (float[])fp.getPixels();
		for(int k = 0; k < f.length; k++)
			f[k] = (float)(r.nextGaussian() * 100);
		roundTrip(new ImagePlus("float", fp), dir.resolve("float.ome.zarr"));
		/* 4. signed 16-bit */
		ImagePlus s16 = new ImagePlus("s16", st.getProcessor(1).duplicate());
		s16.getCalibration().setSigned16BitCalibration();
		roundTrip(s16, dir.resolve("s16.ome.zarr"));
		/* 5. Conversion of pyramids from the full resolution */
		if(a.length > 1)
			convert(Tiff_Pyramid_Reader.open(TiffPyramid.open(Path.of(a[1])), 2, true), dir.resolve("tiff.ome.zarr"));
		if(a.length > 2)
			convert(Zarr_Reader.open(ZarrImage.open(a[2]), 4, false, true), dir.resolve("huge.ome.zarr"));
		System.out.println(ok ? "ALL OK" : "DIFFERENCES");
		System.exit(0);
	}

	static void check(boolean b, String what) {

		if(!b) {
			ok = false;
			System.out.println("  WRONG: " + what);
		}
	}

	static void roundTrip(ImagePlus imp, Path out) throws Exception {

		MakeTestData.deleteTree(out);
		long t0 = System.nanoTime();
		Zarr_Writer.save(imp, out.toString(), "image", "512", "false");
		double ts = (System.nanoTime() - t0) / 1e9;
		ZarrImage z = ZarrImage.open(out.toString());
		ImagePlus back = Zarr_Reader.open(z, 0, false, false);
		boolean rgb = imp.getBitDepth() == 24;
		int nc = rgb ? 3 : imp.getNChannels();
		System.out.printf("%s: %d x %d, c %d z %d t %d -> %d levels %s, saved in %.2f s%n", imp.getTitle(), imp.getWidth(), imp.getHeight(), imp.getNChannels(), imp.getNSlices(),
				imp.getNFrames(), z.getLevelCount(), z.getDataTypeName(), ts);
		check(back.getWidth() == imp.getWidth() && back.getHeight() == imp.getHeight() && back.getNChannels() == nc && back.getNSlices() == imp.getNSlices()
				&& back.getNFrames() == imp.getNFrames(), "dimensions " + back);
		long diff = 0;
		for(int t = 1; t <= imp.getNFrames(); t++)
			for(int z1 = 1; z1 <= imp.getNSlices(); z1++)
				for(int c = 1; c <= nc; c++) {
					ImageProcessor b = back.getStack().getProcessor(back.getStackIndex(c, z1, t));
					ImageProcessor o = rgb ? ((ColorProcessor)imp.getProcessor()).getChannel(c, null) : imp.getStack().getProcessor(imp.getStackIndex(c, z1, t));
					for(int i = 0; i < o.getPixelCount(); i++)
						if(o.getf(i) != b.getf(i))
							diff++;
				}
		check(diff == 0, diff + " pixels differ");
		Calibration c0 = imp.getCalibration(), c1 = back.getCalibration();
		check(Math.abs(c0.pixelWidth - c1.pixelWidth) < 1e-9 && Math.abs(c0.pixelDepth - c1.pixelDepth) < 1e-9 && Math.abs(c0.frameInterval - c1.frameInterval) < 1e-9,
				"calibration " + c1.pixelWidth + " " + c1.pixelDepth + " " + c1.frameInterval + " " + c1.getUnit());
		if(c0.isSigned16Bit())
			check(c1.isSigned16Bit() && c1.getCValue(0) == c0.getCValue(0), "signed 16-bit");
		if(imp instanceof CompositeImage cio && back instanceof CompositeImage cib)
			for(int c = 1; c <= nc; c++) {
				LUT l0 = cio.getChannelLut(c), l1 = cib.getChannelLut(c);
				check(l0.getRGB(255) == l1.getRGB(255) && l0.min == l1.min && l0.max == l1.max,
						"channel " + c + " color/range " + Integer.toHexString(l1.getRGB(255)) + " " + l1.min + "-" + l1.max);
			}
		/* Level 1: the 2 x 2 mean of level 0 */
		if(z.getLevelCount() > 1 && !rgb && imp.getBitDepth() != 32) {
			ImageProcessor l0 = PyramidView.readLevel(z, 0, 0, 0, 0), l1 = PyramidView.readLevel(z, 1, 0, 0, 0);
			int bad = 0;
			for(int y = 0; y < l1.getHeight(); y += 37)
				for(int x = 0; x < l1.getWidth(); x += 29) {
					double m = (l0.getf(2 * x, 2 * y) + l0.getf(2 * x + 1, 2 * y) + l0.getf(2 * x, 2 * y + 1) + l0.getf(2 * x + 1, 2 * y + 1)) / 4;
					if(Math.abs(Math.round(m) - l1.getf(x, y)) > 0)
						bad++;
				}
			check(bad == 0, bad + " level-1 means differ");
		}
		z.close();
		System.out.println(ok ? "  ok" : "  (differences above)");
	}

	static void convert(ImagePlus imp, Path out) throws Exception {

		MakeTestData.deleteTree(out);
		PyramidView v = PyramidTools.viewOf(imp, false);
		TiledPyramid p = v.getPyramid();
		long t0 = System.nanoTime();
		Zarr_Writer.save(imp, out.toString(), "full", "512", "false");
		double ts = (System.nanoTime() - t0) / 1e9;
		ZarrImage z = ZarrImage.open(out.toString());
		System.out.printf("%s full resolution %d x %d -> %d levels, %s, in %.1f s (%.0f MP/s)%n", imp.getTitle(), p.getWidth(0), p.getHeight(0), z.getLevelCount(),
				z.getDataTypeName(), ts, (double)p.getWidth(0) * p.getHeight(0) / ts / 1e6);
		Random r = new Random(2);
		long diff = 0;
		for(int i = 0; i < 20; i++) {
			int x = r.nextInt(p.getWidth(0) - 300), y = r.nextInt(p.getHeight(0) - 300);
			ImageProcessor o = PyramidView.readRegion(p, 0, 0, 0, 0, x, y, 300, 300, false);
			if(o instanceof ColorProcessor oc) {
				for(int c = 0; c < 3; c++) {
					ImageProcessor b = PyramidView.readRegion(z, 0, 0, c, 0, x, y, 300, 300, false);
					ImageProcessor oo = oc.getChannel(c + 1, null);
					for(int k = 0; k < oo.getPixelCount(); k++)
						if(oo.getf(k) != b.getf(k))
							diff++;
				}
			} else {
				ImageProcessor b = PyramidView.readRegion(z, 0, 0, 0, 0, x, y, 300, 300, false);
				for(int k = 0; k < o.getPixelCount(); k++)
					if(o.getf(k) != b.getf(k))
						diff++;
			}
		}
		check(diff == 0, diff + " pixels differ in 20 random regions");
		System.out.println(ok ? "  ok (20 random 300 x 300 regions equal)" : "  (differences above)");
		z.close();
	}
}
