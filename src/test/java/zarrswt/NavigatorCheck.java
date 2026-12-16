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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.swt.widgets.Display;

import ij.IJ;
import ij.ImagePlus;
import ij.gui.ImageCanvas;
import ij.plugin.Zoom;

/**
 * In a running SWTImageJ: the navigator (drawn, click moves the view), Save As OME-Zarr Pyramid
 * from the menu command. call("zarrswt.NavigatorCheck.start", zarr, scratch)
 */
public class NavigatorCheck {

	static final List<String> log = new ArrayList<>();

	public static String start(String zarr, String scratch) {

		new Thread(() -> {
			try {
				while(IJ.macroRunning())
					Thread.sleep(100);
				run(zarr, Path.of(scratch));
			} catch(Throwable e) {
				log.add("ERROR " + e);
				for(StackTraceElement s : e.getStackTrace())
					log.add("  " + s);
			}
			try {
				Files.write(Path.of(scratch, "nav.txt"), log);
				Thread.sleep(10000); // time for a screenshot
			} catch(Exception e) {
			}
			System.exit(0);
		}).start();
		return "started";
	}

	static Object field(ImageCanvas ic, String name) throws Exception {

		Field f = ImageCanvas.class.getDeclaredField(name);
		f.setAccessible(true);
		return f.get(ic);
	}

	static void run(String zarr, Path dir) throws Exception {

		ImagePlus imp = Zarr_Reader.open(ZarrImage.open(zarr), 4, false, true);
		imp.show();
		Thread.sleep(1500);
		ImageCanvas ic = imp.getCanvas();
		log.add("navigator mode " + ImageCanvas.getNavigatorMode());
		Zoom.set(imp, 8, 1000, 3000);
		Thread.sleep(2500);
		Object nb = field(ic, "navigatorBounds");
		log.add("zoom " + IJ.d2s(ic.getMagnification() * 100, 0) + "%, srcRect " + ic.getSrcRect() + ", navigator " + nb);
		if(nb instanceof org.eclipse.swt.graphics.Rectangle r) {
			Method nav = ImageCanvas.class.getDeclaredMethod("navigateTo", int.class, int.class);
			nav.setAccessible(true);
			int sx = r.x + (int)(r.width * 0.75), sy = r.y + (int)(r.height * 0.25);
			Display.getDefault().syncExec(() -> {
				try {
					nav.invoke(ic, sx, sy);
				} catch(Exception e) {
					throw new RuntimeException(e);
				}
			});
			Thread.sleep(2500);
			java.awt.Rectangle s = ic.getSrcRect();
			log.add("after a click at 75%, 25% of the navigator: centre " + (s.x + s.width / 2) + ", " + (s.y + s.height / 2) + " (expected about 3072, 1024)");
		}
		/* Save As OME-Zarr Pyramid from the menu command (macro options) */
		Path out = dir.resolve("menu.ome.zarr");
		MakeTestData.deleteTree(out);
		IJ.run(imp, "OME-Zarr Pyramid...", "save=" + out + " source=[Full resolution (pyramid level 0)] chunk=512");
		log.add("menu command wrote " + Files.exists(out.resolve("zarr.json")) + "; levels " + (Files.exists(out) ? ZarrImage.open(out.toString()).getLevelCount() : 0));
		/* Navigator on a normal small image with mode "all" */
		ImageCanvas.setNavigatorMode(ImageCanvas.NAVIGATOR_ALL);
		ImagePlus small = IJ.createImage("small", "8-bit ramp", 800, 600, 1);
		small.show();
		Thread.sleep(1000);
		Zoom.set(small, 6, 400, 300);
		Thread.sleep(1500);
		log.add("small image, mode all: navigator " + field(small.getCanvas(), "navigatorBounds"));
		ImageCanvas.setNavigatorMode(ImageCanvas.NAVIGATOR_LARGE);
		small.draw();
		Thread.sleep(1000);
		log.add("small image, mode large: navigator " + field(small.getCanvas(), "navigatorBounds") + " (null: zoom indicator)");
		imp.getWindow().toFront();
		log.add("done");
	}
}
