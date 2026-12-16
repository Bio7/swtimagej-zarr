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

import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.swt.widgets.Display;

import ij.IJ;
import ij.ImagePlus;
import ij.Undo;
import ij.gui.ImageCanvas;
import ij.gui.OvalRoi;
import ij.gui.Roi;
import ij.measure.Measurements;
import ij.measure.ResultsTable;
import ij.plugin.Zoom;

/**
 * Checks in a running SWTImageJ: sub-pixel selections, status values, the pyramid view
 * turned off by a change and on again by Undo (GUI undo/redo toggle), paused for a preview,
 * and the freed tiles. call("zarrswt.PyramidGuiCheck.start", zarr, logFile)
 */
public class PyramidGuiCheck {

	private static final List<String> log = new ArrayList<>();

	public static String start(String zarr, String logFile) {

		Thread t = new Thread(() -> {
			try {
				while(IJ.macroRunning())
					Thread.sleep(100);
				run(zarr);
			} catch(Throwable e) {
				java.io.StringWriter sw = new java.io.StringWriter();
				e.printStackTrace(new PrintWriter(sw));
				out("ERROR " + sw);
			}
			try {
				Files.write(Path.of(logFile), log);
			} catch(Exception e) {
			}
			System.exit(0);
		});
		t.start();
		return "started";
	}

	private static void out(String s) {

		log.add(s);
		System.out.println(s);
	}

	private static Object call(Object o, Class<?> c, String name, Class<?>[] types, Object... args) throws Exception {

		Method m = c.getDeclaredMethod(name, types);
		m.setAccessible(true);
		Object[] r = new Object[1];
		Exception[] ex = new Exception[1];
		Display.getDefault().syncExec(() -> {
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

	private static void run(String zarr) throws Exception {

		ZarrImage z = ZarrImage.open(zarr);
		ImagePlus imp = Zarr_Reader.open(z, 4, false, true);
		imp.show();
		Thread.sleep(1500);
		ImageCanvas ic = imp.getCanvas();
		Zoom.set(imp, 64, 2048, 2048);
		Thread.sleep(4000);
		out("zoom " + ic.getMagnification() * 100 + "%, srcRect " + ic.getSrcRect());
		/* Status value from level 0 now that the tiles are loaded */
		java.awt.Rectangle sr = ic.getSrcRect();
		int px = sr.x + sr.width / 2, py = sr.y + sr.height / 2;
		Method st = ImagePlus.class.getDeclaredMethod("getProviderStatus", int.class, int.class);
		st.setAccessible(true);
		out("status at " + px + "," + py + ": " + st.invoke(imp, px, py));
		/* 1. A rectangle drawn at 6400% (screen pixels -> 1/16 image pixel grid) */
		int sx0 = 101, sy0 = 77, sx1 = 437, sy1 = 389;
		Roi[] holder = new Roi[1];
		Display.getDefault().syncExec(() -> holder[0] = new Roi(sx0, sy0, imp));
		Roi r = holder[0];
		call(r, Roi.class, "grow", new Class<?>[]{int.class, int.class}, sx1, sy1);
		call(r, Roi.class, "handleMouseUp", new Class<?>[]{int.class, int.class}, sx1, sy1);
		imp.setRoi(r);
		double ex = ic.offScreenXD(sx0), ey = ic.offScreenYD(sy0), ex1 = ic.offScreenXD(sx1), ey1 = ic.offScreenYD(sy1);
		out(String.format("rectangle: bounds %s, sub-pixel %b; expected x %.4f-%.4f y %.4f-%.4f (on the 1/16 grid)", r.getFloatBounds(), r.subPixelResolution(), ex, ex1, ey,
				ey1));
		ResultsTable rt = new ResultsTable();
		Pyramid_Measure.measure(imp, 0, r, Measurements.AREA | Measurements.RECT, rt);
		double pw0 = imp.getCalibration().pixelWidth / 16;
		java.awt.geom.Rectangle2D b = r.getFloatBounds();
		out(String.format("measure level 0: area %.4f, expected %.4f; BX %.4f expected %.4f", rt.getValue("Area", 0), b.getWidth() * 16 * b.getHeight() * 16 * pw0 * pw0,
				rt.getValue("BX", 0), b.getX() * 16 * pw0));
		/* Move by a few screen pixels */
		java.awt.geom.Rectangle2D before = r.getFloatBounds();
		call(r, Roi.class, "handleMouseDown", new Class<?>[]{int.class, int.class}, 200, 200);
		call(r, Roi.class, "move", new Class<?>[]{int.class, int.class}, 213, 205);
		call(r, Roi.class, "handleMouseUp", new Class<?>[]{int.class, int.class}, 213, 205);
		java.awt.geom.Rectangle2D after = r.getFloatBounds();
		out(String.format("moved by (13, 5) screen px: dx %.4f dy %.4f (expected 0.1875 0.0625), size %.4f x %.4f", after.getX() - before.getX(), after.getY() - before.getY(),
				after.getWidth(), after.getHeight()));
		b = after;
		/* Resize with the bottom right handle */
		call(r, Roi.class, "mouseDownInHandle", new Class<?>[]{int.class, int.class, int.class}, 4, ic.screenXD(b.getMaxX()), ic.screenYD(b.getMaxY()));
		call(r, Roi.class, "moveHandle", new Class<?>[]{int.class, int.class}, 501, 450);
		call(r, Roi.class, "handleMouseUp", new Class<?>[]{int.class, int.class}, 501, 450);
		out(String.format("handle to (501, 450): bounds %s; expected right %.4f bottom %.4f", r.getFloatBounds(), Math.round(ic.offScreenXD(501) * 16) / 16.0,
				Math.round(ic.offScreenYD(450) * 16) / 16.0));
		/* Oval */
		Display.getDefault().syncExec(() -> holder[0] = new OvalRoi(sx0, sy0, imp));
		Roi o = holder[0];
		call(o, Roi.class, "grow", new Class<?>[]{int.class, int.class}, sx1, sy1);
		call(o, Roi.class, "handleMouseUp", new Class<?>[]{int.class, int.class}, sx1, sy1);
		imp.setRoi(o);
		rt = new ResultsTable();
		Pyramid_Measure.measure(imp, 0, o, Measurements.AREA, rt);
		java.awt.geom.Rectangle2D ob = o.getFloatBounds();
		ij.process.ImageProcessor lv = PyramidView.readRegion(z, 0, 0, 0, 0, (int)(ob.getX() * 16) - 2, (int)(ob.getY() * 16) - 2, (int)(ob.getWidth() * 16) + 4,
				(int)(ob.getHeight() * 16) + 4, false);
		ij.gui.OvalRoi ref = new ij.gui.OvalRoi(2 + ob.getX() * 16 - (int)(ob.getX() * 16), 2 + ob.getY() * 16 - (int)(ob.getY() * 16), ob.getWidth() * 16, ob.getHeight() * 16);
		lv.setRoi(ref);
		int count = lv.getStats().pixelCount;
		out(String.format("oval: bounds %s; level-0 area %.4f, ImageJ OvalRoi on level 0: %.4f, ellipse %.3f", ob, rt.getValue("Area", 0), count * pw0 * pw0,
				Math.PI / 4 * ob.getWidth() * 16 * ob.getHeight() * 16 * pw0 * pw0));
		imp.deleteRoi();
		/* 4. Preview pause */
		imp.pauseViewportProvider(true);
		out("paused: getViewportProvider " + (imp.getViewportProvider() != null) + ", hasViewportProvider " + imp.hasViewportProvider());
		imp.pauseViewportProvider(false);
		out("resumed: getViewportProvider " + (imp.getViewportProvider() != null));
		/* 7 and 6: a filter turns the view off and frees the tiles; GUI Undo toggles */
		int tx = (int)(px * 16) / 512, ty = (int)(py * 16) / 512;
		out("tile (0," + tx + "," + ty + ") cached before: " + (z.getCachedTile(0, 0, 0, 0, tx, ty) != null));
		IJ.run(imp, "Invert", "");
		Thread.sleep(500);
		out("after Invert: provider " + (imp.getViewportProvider() != null) + ", changes " + imp.changes + ", tile cached " + (z.getCachedTile(0, 0, 0, 0, tx, ty) != null)
				+ ", macroRunning " + IJ.macroRunning());
		WindowManagerHelper.select(imp);
		Undo.undo();
		Thread.sleep(300);
		out("Undo:  provider " + (imp.getViewportProvider() != null) + ", changes " + imp.changes + ", pixel " + imp.getProcessor().get(2048, 2048));
		Undo.undo();
		Thread.sleep(300);
		out("Redo:  provider " + (imp.getViewportProvider() != null) + ", changes " + imp.changes + ", pixel " + imp.getProcessor().get(2048, 2048));
		Undo.undo();
		Thread.sleep(300);
		out("Undo:  provider " + (imp.getViewportProvider() != null) + ", changes " + imp.changes + ", pixel " + imp.getProcessor().get(2048, 2048));
		IJ.run(imp, "32-bit", "");
		Thread.sleep(300);
		out("after 32-bit: provider " + (imp.getViewportProvider() != null) + ", bits " + imp.getBitDepth());
		Undo.undo();
		Thread.sleep(300);
		out("Undo:  provider " + (imp.getViewportProvider() != null) + ", bits " + imp.getBitDepth() + ", changes " + imp.changes);
		Thread.sleep(3000);
		out("status after Undo (tiles loaded again): " + st.invoke(imp, px, py));
	}

	static class WindowManagerHelper {

		static void select(ImagePlus imp) {

			ij.WindowManager.setTempCurrentImage(imp);
		}
	}
}
