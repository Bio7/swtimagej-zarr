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

import ij.ImagePlus;
import ij.process.ImageProcessor;

/** Checks PyramidView.getPixelValue() (status bar) against the level-0 pixels. Argument: Zarr pyramid. */
public class StatusValueCheck {

	public static void main(String[] a) throws Exception {

		ZarrImage z = ZarrImage.open(a[0]);
		ImagePlus imp = Zarr_Reader.open(z, 4, false, true);
		PyramidView v = (PyramidView)imp.getViewportProvider();
		double x = 2050.37, y = 2051.81;
		double[] before = v.getPixelValue(0, 0, 0, x, y);
		int fx = (int)Math.floor(x * 16), fy = (int)Math.floor(y * 16);
		z.readTile(0, 0, 0, 0, fx / z.getTileWidth(0), fy / z.getTileHeight(0)); // as the viewer would load it
		double[] after = v.getPixelValue(0, 0, 0, x, y);
		ImageProcessor ref = PyramidView.readRegion(z, 0, 0, 0, 0, fx, fy, 1, 1, false);
		System.out.printf("before loading: value %.0f at (%.0f, %.0f), detail %.0f (overview value %d)%n", before[0], before[1], before[2], before[3],
				imp.getProcessor().getPixel(2050, 2051));
		System.out.printf("after loading:  value %.0f at (%.0f, %.0f), detail %.0f; level 0 at (%d, %d): %d -> %s%n", after[0], after[1], after[2], after[3], fx, fy,
				ref.getPixel(0, 0), after[0] == ref.getPixel(0, 0) && after[1] == fx && after[2] == fy && after[3] == 16 ? "OK" : "WRONG");
		System.exit(0);
	}
}
