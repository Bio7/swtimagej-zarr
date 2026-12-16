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

import zarrswt.Tile;

/**
 * Reads tiles of a remote FITS file (HTTP range requests) and writes them as raw little-endian
 * float32 files (dir/level_tx_ty.raw) for a comparison with an independent reader.
 * Arguments: URL, output directory, then level,tx,ty triples.
 */
public class RemoteFitsCheck {

	public static void main(String[] a) throws Exception {

		long t0 = System.nanoTime();
		FitsPyramid fits = FitsPyramid.open(a[0]);
		System.out.printf("header: BITPIX %d, %d x %d, %d levels, data at byte %s, %.2f s%n", fits.getBitpix(), fits.getWidth(0), fits.getHeight(0), fits.getLevelCount(),
				"", (System.nanoTime() - t0) / 1e9);
		double[] px = fits.getPixelSizeArcsec();
		System.out.printf("pixel %.4f x %.4f arcsec, BUNIT %s%n", px[0], px[1], fits.getKey("BUNIT"));
		for(int i = 2; i < a.length; i++) {
			String[] p = a[i].split(",");
			int level = Integer.parseInt(p[0]), tx = Integer.parseInt(p[1]), ty = Integer.parseInt(p[2]);
			t0 = System.nanoTime();
			Tile t = fits.readTile(level, 0, 0, 0, tx, ty);
			double s = (System.nanoTime() - t0) / 1e9;
			float[] v = (float[])t.pixels;
			ByteBuffer b = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
			b.asFloatBuffer().put(v);
			Files.write(Path.of(a[1], level + "_" + tx + "_" + ty + "_" + t.width + "_" + t.height + ".raw"), b.array());
			double sum = 0;
			for(float f : v)
				sum += f;
			int f = 1 << level;
			long bytes = (long)t.height * ((t.width - 1) * f + 1) * 8;
			System.out.printf("level %d tile %d,%d (%d x %d): %.1f s, %.1f MB read (%.2f MB/s), mean %.4f%n", level, tx, ty, t.width, t.height, s, bytes / 1e6, bytes / 1e6 / s,
					sum / v.length);
		}
		fits.close();
		System.exit(0);
	}
}
