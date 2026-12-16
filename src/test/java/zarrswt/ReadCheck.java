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

/** Opens the test images with ZarrImage and prints the levels, a pixel and read times. */
public class ReadCheck {

	public static void main(String[] args) throws Exception {

		for(String loc : args) {
			long t0 = System.nanoTime();
			try(ZarrImage im = ZarrImage.open(loc)) {
				System.out.printf("%s: ome=%b type=%s bits=%d units=%s levels=%d open %.1f ms%n", im.getName(), im.isOme(), im.getDataTypeName(),
						im.getBitDepth(), im.getUnitXY(), im.getLevels().size(), (System.nanoTime() - t0) / 1e6);
				for(String s : im.describeLevels().values())
					System.out.println("  " + s);
				for(ZarrImage.Level l : im.getLevels())
					System.out.println("  level " + l.index + " scale " + java.util.Arrays.toString(l.scale) + " axes " + java.util.Arrays.toString(l.axis));
				for(ZarrImage.Channel c : im.getChannels())
					System.out.printf("  channel %s %06X %.0f-%.0f%n", c.label, c.color, c.start, c.end);
				int last = im.getLevels().size() - 1;
				t0 = System.nanoTime();
				Object p = im.readPlane(last, 0, 0, 0);
				System.out.printf("  plane of level %d: %s[%d] %.1f ms%n", last, p.getClass().getSimpleName(), java.lang.reflect.Array.getLength(p),
						(System.nanoTime() - t0) / 1e6);
				t0 = System.nanoTime();
				Tile t = im.readTile(0, 0, 0, 0, 1, 1);
				double a = (System.nanoTime() - t0) / 1e6;
				t0 = System.nanoTime();
				im.readTile(0, 0, 0, 0, 1, 1);
				System.out.printf("  tile (1,1) of level 0: %dx%d at %d,%d %.1f ms, cached %.3f ms; levelFor(0.1)=%d levelFor(1)=%d%n", t.width, t.height, t.x,
						t.y, a, (System.nanoTime() - t0) / 1e6, im.levelFor(0.1), im.levelFor(1));
			}
		}
	}
}
