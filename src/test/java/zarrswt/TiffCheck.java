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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tiffswt.TiffPyramid;

/**
 * Compares pixels read with TiffPyramid with the values in checks.json (written by the
 * test file generator with tifffile): {"file": [[level, x, y, value], ...], ...}.
 * Arguments: the folder with the TIFFs and checks.json, the tolerance for JPEG.
 */
public class TiffCheck {

	public static void main(String[] args) throws Exception {

		Path dir = Paths.get(args[0]);
		double jpegTolerance = args.length > 1 ? Double.parseDouble(args[1]) : 8;
		String json = Files.readString(dir.resolve("checks.json"));
		Matcher files = Pattern.compile("\"([^\"]+)\": \\[(.*?)\\](?:, (?=\")|\\}\\s*$)").matcher(json);
		int failures = 0;
		while(files.find()) {
			String name = files.group(1);
			long t0 = System.nanoTime();
			try(TiffPyramid tiff = TiffPyramid.open(dir.resolve(name))) {
				System.out.printf("%s: %s, %d levels, %d-bit, open %.1f ms%n", name, tiff.isBigTiff() ? "BigTIFF" : "TIFF", tiff.getLevelCount(), tiff.getBitDepth(),
						(System.nanoTime() - t0) / 1e6);
				for(int l = 0; l < tiff.getLevelCount(); l++)
					System.out.println("  level " + l + ": " + tiff.getIfd(l));
				double[] ps = tiff.getPixelSize();
				if(ps != null)
					System.out.println("  pixel size " + ps[0] + " " + tiff.getUnit());
				boolean jpeg = tiff.getIfd(0).compression == 7;
				Matcher e = Pattern.compile("\\[(\\d+), (\\d+), (\\d+), (\\[[^\\]]*\\]|[-0-9.eE+]+)").matcher(files.group(2));
				int n = 0, bad = 0;
				double maxDiff = 0;
				while(e.find()) {
					int level = Integer.parseInt(e.group(1)), x = Integer.parseInt(e.group(2)), y = Integer.parseInt(e.group(3));
					String v = e.group(4);
					if(level >= tiff.getLevelCount())
						continue;
					int tw = tiff.getTileWidth(level), th = tiff.getTileHeight(level);
					Tile tile = tiff.readTile(level, 0, 0, 0, x / tw, y / th);
					int k = (y - tile.y) * tile.width + (x - tile.x);
					double diff;
					String got;
					if(tile.pixels instanceof int[] p) {
						int c = p[k];
						String[] parts = v.replaceAll("[\\[\\] ]", "").split(",");
						int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
						diff = Math.max(Math.abs(r - Integer.parseInt(parts[0])), Math.max(Math.abs(g - Integer.parseInt(parts[1])), Math.abs(b - Integer.parseInt(parts[2]))));
						got = "[" + r + "," + g + "," + b + "]";
					} else {
						double val;
						if(tile.pixels instanceof byte[] p)
							val = p[k] & 255;
						else if(tile.pixels instanceof short[] p)
							val = p[k] & 0xffff;
						else
							val = ((float[])tile.pixels)[k];
						diff = Math.abs(val - Double.parseDouble(v));
						got = String.valueOf(val);
					}
					maxDiff = Math.max(maxDiff, diff);
					n++;
					if(diff > (jpeg ? jpegTolerance : 1e-4)) {
						bad++;
						System.out.println("  MISMATCH level " + level + " (" + x + "," + y + "): expected " + v + " got " + got);
					}
				}
				System.out.printf("  %d points checked, max difference %.4g%s%n", n, maxDiff, bad == 0 ? " OK" : ", " + bad + " FAILED");
				failures += bad;
				/* Speed: all tiles of level 1 (or 0) */
				int l = Math.min(1, tiff.getLevelCount() - 1);
				t0 = System.nanoTime();
				PyramidView.readLevel(tiff, l, 0, 0, 0);
				System.out.printf("  level %d (%d x %d) read in %.0f ms%n", l, tiff.getWidth(l), tiff.getHeight(l), (System.nanoTime() - t0) / 1e6);
			} catch(Exception ex) {
				failures++;
				System.out.println(name + ": ERROR " + ex);
				ex.printStackTrace(System.out);
			}
		}
		System.out.println(failures == 0 ? "ALL OK" : failures + " FAILURES");
	}
}
