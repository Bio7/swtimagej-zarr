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

import java.awt.Graphics2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.eclipse.swt.widgets.Display;

import ij.IJ;
import ij.ImagePlus;
import ij.WindowManager;
import ij.gui.ImageCanvas;
import ij.gui.Line;
import ij.gui.OvalRoi;
import ij.gui.PolygonRoi;
import ij.gui.Roi;
import ij.gui.ShapeRoi;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.Zoom;
import ij.plugin.filter.Analyzer;
import ij.process.FloatPolygon;
import ij.process.ImageProcessor;

/**
 * Regression check of the SWTImageJ core on normal images (no pyramid): selections, measurements,
 * selections drawn with the mouse, zoom and Undo. Only API of the unchanged core is used, so the same
 * class runs on the original and on the changed core; the two outputs must be identical.
 * call("zarrswt.CoreRegressionCheck.start", outputFile)
 */
public class CoreRegressionCheck {

	static final List<String> out = new ArrayList<>();
	static final int ALL = Measurements.AREA | Measurements.MEAN | Measurements.STD_DEV | Measurements.MODE | Measurements.MIN_MAX | Measurements.CENTROID
			| Measurements.CENTER_OF_MASS | Measurements.PERIMETER | Measurements.RECT | Measurements.ELLIPSE | Measurements.SHAPE_DESCRIPTORS
			| Measurements.FERET | Measurements.INTEGRATED_DENSITY | Measurements.MEDIAN | Measurements.SKEWNESS | Measurements.KURTOSIS
			| Measurements.AREA_FRACTION;

	public static String start(String file) {

		new Thread(() -> {
			try {
				while(IJ.macroRunning())
					Thread.sleep(100);
				run();
			} catch(Throwable e) {
				out.add("ERROR " + e);
				for(StackTraceElement s : e.getStackTrace())
					out.add("  " + s);
			}
			try {
				Files.write(Path.of(file), out);
			} catch(Exception e) {
			}
			System.exit(0);
		}).start();
		return "started";
	}

	static void ui(Runnable r) {

		Display.getDefault().syncExec(r);
	}

	static Object call(Object o, String name, Class<?>[] types, Object... args) throws Exception {

		Method m = Roi.class.getDeclaredMethod(name, types);
		m.setAccessible(true);
		Object[] r = new Object[1];
		Exception[] ex = new Exception[1];
		ui(() -> {
			try {
				r[0] = m.invoke(o, args);
			} catch(Exception e) {
				ex[0] = e;
			}
		});
		if(ex[0] != null)
			throw ex[0];
		return r[0];
	}

	/* Deterministic test image with structure (gradient, blobs, noise) */
	static ImagePlus image(String type, int w, int h) {

		ImagePlus imp = IJ.createImage(type, type + " black", w, h, 1);
		ImageProcessor ip = imp.getProcessor();
		Random rnd = new Random(42);
		double max = type.equals("16-bit") ? 4000 : type.equals("32-bit") ? 1 : 255;
		for(int y = 0; y < h; y++)
			for(int x = 0; x < w; x++) {
				double v = 0.3 * x / w + 0.2 * y / h + 0.4 * Math.exp(-((x - w * 0.4) * (x - w * 0.4) + (y - h * 0.5) * (y - h * 0.5)) / (w * 8.0))
						+ 0.1 * rnd.nextDouble();
				if(type.equals("RGB"))
					ip.set(x, y, ((int)(v * 255) << 16) | ((int)(v * 180) << 8) | (int)((1 - v) * 255));
				else
					ip.setf(x, y, (float)(type.equals("32-bit") ? v : Math.round(v * max)));
			}
		ip.resetMinAndMax();
		return imp;
	}

	static String f(double v) {

		return Double.isNaN(v) ? "NaN" : String.format(java.util.Locale.ROOT, "%.9g", v);
	}

	static String hash(ImageProcessor ip) {

		long h = 1125899906842597L;
		for(int i = 0; i < ip.getPixelCount(); i++)
			h = 31 * h + Float.floatToIntBits(ip.getf(i));
		return Long.toHexString(h);
	}

	static String roiInfo(Roi r) {

		Rectangle2D b = r.getFloatBounds();
		StringBuilder s = new StringBuilder("bounds " + r.getBounds().x + "," + r.getBounds().y + "," + r.getBounds().width + "," + r.getBounds().height + " float "
				+ f(b.getX()) + "," + f(b.getY()) + "," + f(b.getWidth()) + "," + f(b.getHeight()) + " subpixel " + r.subPixelResolution());
		FloatPolygon fp = r.getFloatPolygon();
		double sx = 0, sy = 0;
		for(int i = 0; i < fp.npoints; i++) {
			sx += fp.xpoints[i] * (i + 1);
			sy += fp.ypoints[i] * (i + 1);
		}
		s.append(" polygon n=" + fp.npoints + " " + f(sx) + " " + f(sy));
		java.awt.Polygon p = r.getPolygon();
		s.append(" int polygon n=" + p.npoints);
		ImageProcessor m = r.getMask();
		long mh = 0, count = 0;
		if(m != null)
			for(int i = 0; i < m.getPixelCount(); i++)
				if(m.get(i) != 0) {
					mh = 31 * mh + i;
					count++;
				}
		s.append(" mask " + (m == null ? "none" : m.getWidth() + "x" + m.getHeight() + " n=" + count + " " + Long.toHexString(mh)));
		s.append(" length " + f(r.getLength()));
		return s.toString();
	}

	static String measure(ImagePlus imp, Roi roi) {

		imp.setRoi(roi, false);
		ResultsTable rt = new ResultsTable();
		new Analyzer(imp, ALL, rt).measure();
		StringBuilder s = new StringBuilder();
		for(String c : rt.getHeadings())
			if(rt.columnExists(c) && !c.equals(" ") && !c.equals("Label"))
				s.append(c).append('=').append(f(rt.getValue(c, 0))).append(' ');
		return s.toString();
	}

	/* The outline of the selection as drawn on the canvas (pixel hash of an offscreen image) */
	static String drawn(ImagePlus imp, Roi roi) {

		BufferedImage bi = new BufferedImage(1000, 800, BufferedImage.TYPE_INT_RGB);
		ui(() -> {
			Graphics2D g = bi.createGraphics();
			roi.setImage(imp);
			roi.draw(g);
			g.dispose();
		});
		long h = 7;
		int n = 0;
		for(int y = 0; y < bi.getHeight(); y++)
			for(int x = 0; x < bi.getWidth(); x++) {
				int v = bi.getRGB(x, y) & 0xffffff;
				if(v != 0) {
					h = 31 * h + (y * 1000L + x) * 31 + v;
					n++;
				}
			}
		return "drawn " + n + " px " + Long.toHexString(h);
	}

	static List<Roi> rois() {

		List<Roi> l = new ArrayList<>();
		l.add(new Roi(10, 20, 100, 50));
		l.add(new Roi(10.5, 20.25, 100.5, 50.75));
		Roi rr = new Roi(40, 30, 120, 80);
		rr.setCornerDiameter(20);
		l.add(rr);
		l.add(new OvalRoi(30, 40, 77, 55));
		l.add(new OvalRoi(30.4, 40.6, 77.3, 55.2));
		l.add(new OvalRoi(150.75, 60.125, 40.5, 90.25));
		l.add(new PolygonRoi(new FloatPolygon(new float[]{20.5f, 140.25f, 160f, 60.75f}, new float[]{30.5f, 20f, 120.5f, 140.25f}), Roi.POLYGON));
		l.add(new PolygonRoi(new int[]{200, 260, 280, 210}, new int[]{30, 40, 110, 100}, 4, Roi.POLYGON));
		l.add(new ShapeRoi(new OvalRoi(30, 40, 77, 55)).or(new ShapeRoi(new Roi(90, 60, 60, 40))));
		l.add(new ShapeRoi(new Roi(20, 20, 200, 150)).not(new ShapeRoi(new OvalRoi(60.5, 50.5, 80, 60))));
		l.add(new Line(5.5, 6.5, 120.25, 90.75));
		l.add(new PolygonRoi(new float[]{10, 50.5f, 90, 140.25f}, new float[]{10, 80, 30.5f, 100}, 4, Roi.POLYLINE));
		return l;
	}

	static void run() throws Exception {

		/* 1. Selections and all measurements, 8/16/32-bit and RGB, at 100% and 400% zoom (sub-pixel above 150%) */
		for(String type : new String[]{"8-bit", "16-bit", "32-bit", "RGB"}) {
			ImagePlus imp = image(type, 320, 240);
			imp.show();
			Thread.sleep(800);
			for(double zoom : new double[]{1, 4}) {
				Zoom.set(imp, zoom, 100, 80);
				Thread.sleep(400);
				List<Roi> rs = rois();
				for(int i = 0; i < rs.size(); i++) {
					Roi r = rs.get(i);
					imp.setRoi(r, false);
					String tag = type + " zoom " + zoom + " roi " + i + " " + r.getTypeAsString();
					out.add(tag + ": " + roiInfo(r));
					out.add(tag + ": " + measure(imp, r));
					if(type.equals("8-bit"))
						out.add(tag + ": " + drawn(imp, r));
				}
			}
			imp.changes = false;
			imp.close();
		}
		/* 2. Selections drawn, moved and resized with the mouse at 100%, 400% and 1200% */
		ImagePlus imp = image("8-bit", 400, 300);
		imp.show();
		Thread.sleep(800);
		ImageCanvas ic = imp.getCanvas();
		for(double zoom : new double[]{1, 4, 12}) {
			Zoom.set(imp, zoom, 200, 150);
			Thread.sleep(500);
			for(int kind = 0; kind < 2; kind++) {
				Roi[] h = new Roi[1];
				int k = kind;
				ui(() -> h[0] = k == 0 ? new Roi(31, 27, imp) : new OvalRoi(31, 27, imp));
				Roi r = h[0];
				call(r, "grow", new Class<?>[]{int.class, int.class}, 237, 189);
				call(r, "handleMouseUp", new Class<?>[]{int.class, int.class}, 237, 189);
				imp.setRoi(r);
				String tag = "mouse zoom " + zoom + " " + r.getTypeAsString();
				out.add(tag + " drawn: " + roiInfo(r));
				call(r, "handleMouseDown", new Class<?>[]{int.class, int.class}, 100, 100);
				call(r, "move", new Class<?>[]{int.class, int.class}, 113, 105);
				call(r, "handleMouseUp", new Class<?>[]{int.class, int.class}, 113, 105);
				out.add(tag + " moved: " + roiInfo(r));
				Rectangle2D b = r.getFloatBounds();
				call(r, "mouseDownInHandle", new Class<?>[]{int.class, int.class, int.class}, 4, ic.screenXD(b.getMaxX()), ic.screenYD(b.getMaxY()));
				call(r, "moveHandle", new Class<?>[]{int.class, int.class}, 301, 250);
				call(r, "handleMouseUp", new Class<?>[]{int.class, int.class}, 301, 250);
				out.add(tag + " resized: " + roiInfo(r));
				out.add(tag + " " + measure(imp, r));
				out.add(tag + " " + drawn(imp, r));
			}
		}
		imp.deleteRoi();
		/* 3. Zoom steps and limits */
		Zoom.set(imp, 1, 200, 150);
		Thread.sleep(300);
		StringBuilder z = new StringBuilder("zoom in:");
		for(int i = 0; i < 12; i++) {
			ui(() -> ic.zoomIn(ic.screenX(200), ic.screenY(150)));
			z.append(' ').append(f(ic.getMagnification()));
		}
		out.add(z.toString());
		Zoom.set(imp, 64, 200, 150);
		Thread.sleep(300);
		out.add("zoom set 6400%: " + f(ic.getMagnification()) + " srcRect " + ic.getSrcRect());
		z = new StringBuilder("zoom out:");
		for(int i = 0; i < 14; i++) {
			ui(() -> ic.zoomOut(ic.screenX(200), ic.screenY(150)));
			z.append(' ').append(f(ic.getMagnification()));
		}
		out.add(z.toString());
		imp.setRoi(new Roi(50, 40, 60, 30));
		IJ.run(imp, "To Selection", "");
		Thread.sleep(300);
		out.add("zoom to selection: " + f(ic.getMagnification()) + " srcRect " + ic.getSrcRect());
		imp.deleteRoi();
		Zoom.set(imp, 1, 200, 150);
		/* 4. Undo and Redo (Edit > Undo toggles) after filters, conversions and transforms */
		String[][] ops = {{"Invert", ""}, {"Gaussian Blur...", "sigma=2"}, {"Convolve...", "text1=[1 2 1\n2 4 2\n1 2 1] normalize"}, {"Flip Horizontally", ""},
				{"Add...", "value=25"}, {"32-bit", ""}, {"16-bit", ""}, {"Rotate 90 Degrees Right", ""}, {"Scale...", "x=0.5 y=0.5 interpolation=Bilinear average"},
				{"Enhance Contrast...", "saturated=1 normalize"}};
		for(String[] op : ops) {
			ImagePlus u = image("8-bit", 200, 150);
			u.show();
			Thread.sleep(500);
			WindowManager.setTempCurrentImage(u);
			String h0 = hash(u.getProcessor());
			IJ.run(u, op[0], op[1]);
			Thread.sleep(200);
			ImagePlus cur = WindowManager.getCurrentImage();
			String h1 = hash(cur.getProcessor()) + " " + cur.getWidth() + "x" + cur.getHeight() + " " + cur.getBitDepth() + "-bit changes " + cur.changes;
			IJ.run(cur, "Undo", "");
			Thread.sleep(200);
			cur = WindowManager.getCurrentImage();
			String h2 = hash(cur.getProcessor()) + " " + cur.getWidth() + "x" + cur.getHeight() + " " + cur.getBitDepth() + "-bit changes " + cur.changes;
			IJ.run(cur, "Undo", "");
			Thread.sleep(200);
			cur = WindowManager.getCurrentImage();
			String h3 = hash(cur.getProcessor()) + " " + cur.getBitDepth() + "-bit changes " + cur.changes;
			out.add("undo " + op[0] + ": original " + h0 + " | after " + h1 + " | undo " + h2 + " (restored " + h2.startsWith(h0) + ") | again " + h3);
			WindowManager.setTempCurrentImage(null);
			for(ImagePlus x : new ImagePlus[]{cur, u}) {
				x.changes = false;
				x.close();
			}
		}
		/* 5. Undo inside a macro (ip.reset path) */
		ImagePlus mu = image("8-bit", 200, 150);
		mu.show();
		Thread.sleep(400);
		String m0 = hash(mu.getProcessor());
		WindowManager.setTempCurrentImage(mu);
		IJ.runMacro("run(\"Gaussian Blur...\", \"sigma=3\"); run(\"Undo\");");
		WindowManager.setTempCurrentImage(null);
		out.add("macro undo: restored " + m0.equals(hash(mu.getProcessor())) + " changes " + mu.changes);
		mu.changes = false;
		mu.close();
		imp.changes = false;
		imp.close();
		out.add("done");
	}
}
