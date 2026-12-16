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
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import dev.zarr.conventions.ome.metadata.Axis;
import dev.zarr.conventions.ome.metadata.MultiscalesEntry;
import dev.zarr.conventions.ome.metadata.transform.ScaleCoordinateTransformation;
import dev.zarr.zarrjava.core.Array;
import dev.zarr.zarrjava.store.FilesystemStore;
import ucar.ma2.DataType;

/**
 * Writes a large OME-Zarr v0.5 pyramid (Zarr v3, zstd, uint8) for testing the pyramid view:
 * level 0 is a pattern with detail at all scales, each further level the 2 x 2 mean of the
 * level below. Arguments: output folder, size (default 65536).
 */
public class MakeHugePyramid {

	public static void main(String[] args) throws Exception {

		Path out = Paths.get(args[0]);
		int size = args.length > 1 ? Integer.parseInt(args[1]) : 65536;
		MakeTestData.deleteTree(out);
		Files.createDirectories(out.getParent());
		List<Axis> axes = List.of(new Axis("y", "space", "micrometer"), new Axis("x", "space", "micrometer"));
		var image = dev.zarr.conventions.ome.v0_5.MultiscaleImage.create(new FilesystemStore(out).resolve(), new MultiscalesEntry(axes, new ArrayList<>()));
		int levels = 0;
		for(int s = size; s >= 256; s /= 2)
			levels++;
		long t0 = System.nanoTime();
		for(int l = 0; l < levels; l++) {
			int n = size >> l;
			var meta = dev.zarr.zarrjava.v3.Array.metadataBuilder().withShape(n, n).withChunkShape(512, 512).withDataType(dev.zarr.zarrjava.v3.DataType.UINT8)
					.withDimensionNames("y", "x").withCodecs(c -> c.withZstd(3)).withFillValue(0).build();
			image.createScaleLevel(String.valueOf(l), meta, List.of(new ScaleCoordinateTransformation(List.of(0.25 * (1 << l), 0.25 * (1 << l)), null)));
			Array array = image.openScaleLevel(l);
			Array finer = l > 0 ? image.openScaleLevel(l - 1) : null;
			int band = 1024;
			for(int y0 = 0; y0 < n; y0 += band) {
				int bh = Math.min(band, n - y0);
				byte[] px = new byte[n * bh];
				final int yy = y0;
				if(l == 0) {
					IntStream.range(0, bh).parallel().forEach(j -> {
						for(int x = 0; x < n; x++)
							px[j * n + x] = (byte)pattern(x, yy + j, size);
					});
				} else {
					byte[] src = (byte[])finer.read(new long[]{2L * y0, 0}, new long[]{2L * bh, 2L * n}).get1DJavaArray(DataType.UBYTE);
					int fw = 2 * n;
					IntStream.range(0, bh).parallel().forEach(j -> {
						int r0 = 2 * j * fw, r1 = r0 + fw;
						for(int x = 0; x < n; x++) {
							int s = (src[r0 + 2 * x] & 255) + (src[r0 + 2 * x + 1] & 255) + (src[r1 + 2 * x] & 255) + (src[r1 + 2 * x + 1] & 255);
							px[j * n + x] = (byte)((s + 2) >> 2);
						}
					});
				}
				array.write(new long[]{y0, 0}, ucar.ma2.Array.factory(DataType.UBYTE, new int[]{bh, n}, px), true);
			}
			System.out.printf("level %d: %d x %d (%.0f s)%n", l, n, n, (System.nanoTime() - t0) / 1e9);
		}
	}

	/* Detail at all scales: large rings, a grid of "cells" every 1024 px with nuclei, a fine texture every 32 px */
	static int pattern(int x, int y, int size) {

		double c = size / 2.0;
		double r = Math.hypot(x - c, y - c);
		double rings = 0.5 + 0.5 * Math.cos(r / 1500.0);
		int cx = x >> 10, cy = y >> 10;
		int h = hash(cx, cy);
		double ox = (x & 1023) - 512 - ((h & 255) - 128), oy = (y & 1023) - 512 - (((h >> 8) & 255) - 128);
		double cell = Math.exp(-(ox * ox + oy * oy) / (2 * 220.0 * 220.0));
		double nucleus = Math.exp(-(ox * ox + oy * oy) / (2 * 60.0 * 60.0));
		int fx = x >> 5, fy = y >> 5;
		int g = hash(fx, fy);
		double gx = (x & 31) - 16, gy = (y & 31) - 16;
		double grain = ((g & 3) == 0 ? 1 : 0) * Math.exp(-(gx * gx + gy * gy) / 18.0);
		boolean line = (x & 8191) < 6 || (y & 8191) < 6;
		double v = line ? 1.0 : 0.18 + 0.22 * rings + 0.25 * cell + 0.35 * nucleus * (0.6 + 0.4 * ((h >> 16) & 1)) + 0.3 * grain * cell;
		return (int)Math.max(0, Math.min(255, 20 + 230 * v));
	}

	static int hash(int a, int b) {

		int h = a * 0x27d4eb2d ^ b * 0x165667b1;
		h ^= h >>> 15;
		h *= 0x85ebca6b;
		h ^= h >>> 13;
		return h;
	}
}
