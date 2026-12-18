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
package tiffswt;

/** Pixel helpers of the TIFF reader. */
final class PyramidPixels {

	private PyramidPixels() {

	}

	/** An empty tile (a tile without data in the file). */
	static Object empty(int bitDepth, int n) {

		switch(bitDepth) {
			case 8:
				return new byte[n];
			case 16:
				return new short[n];
			case 24:
				return new int[n];
			case 64:
				return new double[n];
			default:
				return new float[n];
		}
	}

	/** YCbCr (JPEG, ITU-R BT.601 full range) to RGB, in place: the components are in the R, G, B bytes. */
	static void ycbcrToRgb(int[] p) {

		for(int i = 0; i < p.length; i++) {
			int v = p[i];
			int y = (v >> 16) & 255, cb = ((v >> 8) & 255) - 128, cr = (v & 255) - 128;
			int r = clamp(y + 1.402 * cr), g = clamp(y - 0.344136 * cb - 0.714136 * cr), b = clamp(y + 1.772 * cb);
			p[i] = 0xff000000 | r << 16 | g << 8 | b;
		}
	}

	private static int clamp(double v) {

		int i = (int)Math.round(v);
		return i < 0 ? 0 : i > 255 ? 255 : i;
	}
}
