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

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.DeflaterOutputStream;

import tiffswt.TiffPyramid;

/**
 * Zooming into a TIFF in strips without stored levels: the tiles of the computed levels and of
 * level 0 (also those kept while a coarser level is computed) against the exact values, for
 * strips that do not match the bands of the levels. Arguments: a scratch folder.
 */
public class StripZoomCheck {

	private static final int W = 9001, H = 7803;
	private static int failures;

	private static int value(int x, int y, int c) {

		return (x * 7 + y * 13 + (x * y >> 6) + c * 50) & 255;
	}

	public static void main(String[] a) throws Exception {

		TiffPyramid.computedLevelsPixels = 1L << 20;
		/* Levels 1 and 2 are computed in bands, not in memory */
		ComputedLevels.memoryLevelsBytes = ComputedLevels.largeMemoryLevelsBytes = 3L << 20;
		for(int spp : new int[]{1, 3})
			for(int rows : new int[]{1, 100, 128, 300, 1000}) {
				Path f = Path.of(a[0]).resolve("strips_" + spp + "_" + rows + ".tif");
				write(f, spp, rows);
				for(int level = 2; level >= 1; level--)
					check(f, spp, rows, level);
				/* Whole levels read by a parallel stream (the common ForkJoinPool): must not block */
				for(int level = 2; level >= 0; level--) {
					TiffPyramid p = TiffPyramid.open(f);
					var ip = PyramidView.readLevel(p, level, 0, 0, 0);
					compare(new Tile(0, 0, ip.getWidth(), ip.getHeight(), ip.getPixels()), level, spp);
					p.close();
				}
				Files.delete(f);
			}
		System.out.println(failures == 0 ? "ALL EQUAL" : failures + " FAILURES");
		System.exit(0);
	}

	private static void check(Path f, int spp, int rows, int level) throws Exception {

		TiffPyramid p = TiffPyramid.open(f);
		int vx = 3100, vy = 2050, vw = 2500, vh = 2300;
		int kept = 0;
		p.setView(vx, vy, vw, vh);
		/* The view at the level (its rows in parallel), then level 0 */
		for(int l : new int[]{level, 0}) {
			int lev = l, tw = p.getTileWidth(l), th = p.getTileHeight(l), f0 = 1 << l;
			int x0 = vx / f0 / tw, x1 = (vx + vw - 1) / f0 / tw, y0 = vy / f0 / th, y1 = (vy + vh - 1) / f0 / th, n = x1 - x0 + 1;
			if(l == 0)
				for(int y = y0; y <= y1; y++)
					for(int x = x0; x <= x1; x++)
						if(p.getCachedTile(0, 0, 0, 0, x, y) != null)
							kept++;
			Thread[] t = new Thread[n * (y1 - y0 + 1)];
			for(int i = 0; i < t.length; i++) {
				int tx = x0 + i % n, ty = y0 + i / n;
				t[i] = new Thread(() -> {
					try {
						compare(p.readTile(lev, 0, 0, 0, tx, ty), lev, spp);
					} catch(Exception e) {
						e.printStackTrace();
						fail(lev + ": " + e);
					}
				});
				t[i].start();
			}
			for(Thread x : t)
				x.join();
			if(l == 0)
				System.out.printf("%d samples, %d rows per strip, view at level %d: %d of %d tiles of level 0 kept, %s%n", spp, rows, level, kept, t.length,
						failures == 0 ? "equal" : "DIFFERENT");
			/* A tile outside of the view */
			compare(p.readTile(l, 0, 0, 0, 0, 0), l, spp);
			compare(p.readTile(l, 0, 0, 0, (p.getWidth(l) - 1) / tw, (p.getHeight(l) - 1) / th), l, spp);
		}
		if(kept == 0)
			fail("no tiles kept");
		p.close();
	}

	private static synchronized void fail(String s) {

		if(failures++ < 10)
			System.out.println("  " + s);
	}

	private static void compare(Tile t, int level, int spp) {

		int f = 1 << level;
		for(int j = 0; j < t.height; j += 3)
			for(int i = 0; i < t.width; i += 3) {
				int v = 0;
				for(int c = 0; c < spp; c++) {
					long sum = 0, n = 0;
					for(int y = (t.y + j) * f; y < Math.min(H, (t.y + j + 1) * f); y++)
						for(int x = (t.x + i) * f; x < Math.min(W, (t.x + i + 1) * f); x++, n++)
							sum += value(x, y, c);
					if(n == 0)
						return; // the padding at the edge
					v = v << 8 | (int)Math.round((double)sum / n);
				}
				int got = t.pixels instanceof byte[] b ? b[j * t.width + i] & 255 : ((int[])t.pixels)[j * t.width + i] & 0xffffff;
				if(got != v) {
					fail("level " + level + " (" + (t.x + i) + ", " + (t.y + j) + "): " + got + ", expected " + v);
					return;
				}
			}
	}

	/* An uncompressed header and Deflate strips (big endian) */
	private static void write(Path f, int spp, int rows) throws Exception {

		int n = (H + rows - 1) / rows;
		ByteArrayOutputStream data = new ByteArrayOutputStream();
		long[] off = new long[n], len = new long[n];
		for(int s = 0; s < n; s++) {
			off[s] = 8 + data.size();
			int h = Math.min(rows, H - s * rows);
			byte[] px = new byte[W * h * spp];
			for(int y = 0, k = 0; y < h; y++)
				for(int x = 0; x < W; x++)
					for(int c = 0; c < spp; c++)
						px[k++] = (byte)value(x, s * rows + y, c);
			try(DeflaterOutputStream z = new DeflaterOutputStream(data)) {
				z.write(px);
			}
			len[s] = 8 + data.size() - off[s];
		}
		if(data.size() % 2 != 0)
			data.write(0);
		long ext = 8 + data.size();
		try(DataOutputStream o = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(f)))) {
			o.writeInt(0x4d4d002a);
			o.writeInt((int)(ext + 8L * n + 8));
			data.writeTo(o);
			for(long v : off)
				o.writeInt((int)v);
			for(long v : len)
				o.writeInt((int)v);
			for(int i = 0; i < 4; i++)
				o.writeShort(8);
			o.writeShort(9);
			long[][] tags = {{256, 4, 1, W}, {257, 4, 1, H}, {258, 3, spp, spp == 1 ? 8 << 16 : ext + 8L * n}, {259, 3, 1, 8 << 16}, {262, 3, 1, (spp == 1 ? 1 : 2) << 16},
					{273, 4, n, ext}, {277, 3, 1, spp << 16}, {278, 4, 1, rows}, {279, 4, n, ext + 4L * n}};
			for(long[] t : tags) {
				o.writeShort((int)t[0]);
				o.writeShort((int)t[1]);
				o.writeInt((int)t[2]);
				o.writeInt((int)t[3]);
			}
			o.writeInt(0);
		}
	}
}
