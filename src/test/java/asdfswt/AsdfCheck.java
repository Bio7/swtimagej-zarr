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
package asdfswt;

import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;

import ij.process.DoubleProcessor;
import ij.process.ImageProcessor;
import zarrswt.PyramidView;

/**
 * Compares AsdfPyramid with reference values read by the Python libraries asdf and roman_datamodels:
 * manifest.txt has a line "file, array, width, height, planes, reference" (tabs) for each array; the
 * reference is raw little-endian float64, the last row of the array first. All planes and levels
 * (level k must be every 2^k-th pixel), as 32-bit and 64-bit pixels. Arguments: the folder, optionally
 * the address of a server of the folder (then read from there).
 */
public class AsdfCheck {

	public static void main(String[] a) throws Exception {

		int failures = 0, n = 0;
		for(String line : Files.readAllLines(Path.of(a[0], "manifest.txt"))) {
			String[] m = line.split("\t");
			String result;
			try {
				result = check(Path.of(a[0]), a.length > 1 ? a[1] + "/" + m[0] : Path.of(a[0], m[0]).toString(), m);
			} catch(Throwable e) {
				result = "ERROR " + e;
			}
			n++;
			if(result != null) {
				failures++;
				System.out.println(m[0] + " " + m[1] + ": " + result);
			}
		}
		System.out.println(n + " arrays: " + (failures == 0 ? "ALL EQUAL" : failures + " FAILURES"));
		System.exit(0);
	}

	private static String check(Path dir, String location, String[] m) throws Exception {

		int w = Integer.parseInt(m[2]), h = Integer.parseInt(m[3]), d = Integer.parseInt(m[4]);
		try(FileChannel ch = FileChannel.open(dir.resolve(m[5])); AsdfFile f = AsdfFile.open(location)) {
			DoubleBuffer ref = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size()).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer();
			AsdfFile.Array array = f.getImage(m[1]);
			if(array == null)
				return "not found; " + f.getSkipped();
			AsdfPyramid p = new AsdfPyramid(f, array);
			if(p.getWidth(0) != w || p.getHeight(0) != h || p.getDepth(0) != d)
				return "size " + array;
			for(int pass = 0; pass < (p.has64BitData() ? 2 : 1); pass++) {
				p.set64Bit(pass == 1);
				for(int l = 0; l < p.getLevelCount(); l++)
					for(int z = 0; z < d; z++) {
						ImageProcessor ip = PyramidView.readLevel(p, l, 0, 0, z);
						for(int y = 0; y < ip.getHeight(); y++)
							for(int x = 0; x < ip.getWidth(); x++) {
								double e = ref.get((int)(((long)z * h + ((long)y << l)) * w + ((long)x << l)));
								double v = ip instanceof DoubleProcessor dp ? dp.getPixelValueDouble(x, y) : ip.getBitDepth() == 32 ? ip.getf(x, y) : ip.get(x, y) - (p.isSigned16() ? 32768 : 0);
								if(ip.getBitDepth() == 32)
									e = (float)e;
								if(v != e && !(Double.isNaN(v) && Double.isNaN(e)))
									return "level " + l + ", plane " + z + " (" + x + ", " + y + "): " + v + ", expected " + e;
							}
					}
			}
		}
		return null;
	}
}
