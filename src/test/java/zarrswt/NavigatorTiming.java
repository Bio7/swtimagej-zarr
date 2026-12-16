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

/** Times the navigator: resampling the thumbnail and repaints with and without it. call(...start, zarr, composite zarr, logFile) */
public class NavigatorTiming {

	static final List<String> log = new ArrayList<>();

	public static String start(String zarr, String comp, String logFile) {

		new Thread(() -> {
			try {
				while(IJ.macroRunning())
					Thread.sleep(100);
				time(Zarr_Reader.open(ZarrImage.open(zarr), 4, false, true));
				time(Zarr_Reader.open(ZarrImage.open(comp), 0, false, false));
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

	static void time(ImagePlus imp) throws Exception {

		imp.show();
		Thread.sleep(1500);
		ImageCanvas ic = imp.getCanvas();
		Zoom.set(imp, 8, imp.getWidth() / 2, imp.getHeight() / 2);
		Thread.sleep(3000);
		Field changed = ImageCanvas.class.getDeclaredField("navigatorChanged");
		changed.setAccessible(true);
		Method get = ImageCanvas.class.getDeclaredMethod("getNavigatorImage", int.class, int.class);
		get.setAccessible(true);
		long[] ns = new long[1];
		Display.getDefault().syncExec(() -> {
			try {
				get.invoke(ic, 160, 160);
				long t0 = System.nanoTime();
				for(int i = 0; i < 20; i++) {
					changed.set(ic, true);
					get.invoke(ic, 160, 160);
				}
				ns[0] = (System.nanoTime() - t0) / 20;
			} catch(Exception e) {
				throw new RuntimeException(e);
			}
		});
		log.add(String.format("%s (%d x %d, %s): resampling the thumbnail %.2f ms", imp.getTitle(), imp.getWidth(), imp.getHeight(),
				imp.isComposite() ? imp.getNChannels() + " channels composite" : imp.getBitDepth() + "-bit", ns[0] / 1e6));
		for(int mode : new int[]{ImageCanvas.NAVIGATOR_OFF, ImageCanvas.NAVIGATOR_ALL, ImageCanvas.NAVIGATOR_OFF, ImageCanvas.NAVIGATOR_ALL}) {
			ImageCanvas.setNavigatorMode(mode);
			long[] t = new long[1];
			Display.getDefault().syncExec(() -> {
				ic.redraw();
				ic.update();
				long t0 = System.nanoTime();
				for(int i = 0; i < 50; i++) {
					ic.redraw();
					ic.update();
				}
				t[0] = (System.nanoTime() - t0) / 50;
			});
			log.add(String.format("  repaint, navigator %s: %.2f ms", mode == ImageCanvas.NAVIGATOR_OFF ? "off" : "on ", t[0] / 1e6));
		}
		ImageCanvas.setNavigatorMode(ImageCanvas.NAVIGATOR_LARGE);
		imp.close();
	}
}
