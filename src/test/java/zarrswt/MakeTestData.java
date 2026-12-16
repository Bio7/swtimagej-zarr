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
import java.util.Arrays;
import java.util.List;

import dev.zarr.conventions.ome.metadata.Axis;
import dev.zarr.conventions.ome.metadata.MultiscalesEntry;
import dev.zarr.conventions.ome.metadata.OmeroChannel;
import dev.zarr.conventions.ome.metadata.OmeroMetadata;
import dev.zarr.conventions.ome.metadata.OmeroWindow;
import dev.zarr.conventions.ome.metadata.transform.CoordinateTransformation;
import dev.zarr.conventions.ome.metadata.transform.ScaleCoordinateTransformation;
import dev.zarr.zarrjava.core.Array;
import dev.zarr.zarrjava.store.FilesystemStore;
import dev.zarr.zarrjava.store.StoreHandle;
import ucar.ma2.DataType;

/**
 * Writes test images with zarr-java: an OME-Zarr v0.4 pyramid (Zarr v2, blosc, uint16,
 * c=3, z=4), an OME-Zarr v0.5 pyramid (Zarr v3, zstd, uint8, one channel, big) and a
 * plain Zarr v2 float32 array. Argument: the output folder.
 */
public class MakeTestData {

	public static void main(String[] args) throws Exception {

		Path out = Paths.get(args.length > 0 ? args[0] : "testdata");
		Files.createDirectories(out);
		omeV04(out.resolve("cells_v04.ome.zarr"), 2048, 1536, 3, 4, 4);
		omeV05(out.resolve("big_v05.ome.zarr"), 16384, 12288, 6);
		plain(out.resolve("plain_float.zarr"));
		System.out.println("Written to " + out.toAbsolutePath());
	}

	/* A synthetic pattern: rings and gradients per channel and z, at level 0 coordinates */
	static double value(double x, double y, int c, int z, double w, double h) {

		double cx = w * (0.3 + 0.2 * c), cy = h * (0.4 + 0.1 * z);
		double r = Math.hypot(x - cx, y - cy);
		double rings = 0.5 + 0.5 * Math.cos(r / (12.0 + 6 * c));
		double blobs = Math.exp(-((x % 256 - 128) * (x % 256 - 128) + (y % 256 - 128) * (y % 256 - 128)) / (800.0 * (c + 1)));
		return 0.55 * rings * (1 - r / Math.hypot(w, h)) + 0.45 * blobs;
	}

	static List<Axis> axes(boolean t, boolean c, boolean z) {

		List<Axis> a = new ArrayList<>();
		if(t)
			a.add(new Axis("t", "time", "second"));
		if(c)
			a.add(new Axis("c", "channel", null));
		if(z)
			a.add(new Axis("z", "space", "micrometer"));
		a.add(new Axis("y", "space", "micrometer"));
		a.add(new Axis("x", "space", "micrometer"));
		return a;
	}

	static List<CoordinateTransformation> scale(double... s) {

		List<Double> l = new ArrayList<>();
		for(double d : s)
			l.add(d);
		return List.of(new ScaleCoordinateTransformation(l, null));
	}

	static void omeV04(Path path, int w, int h, int nc, int nz, int levels) throws Exception {

		deleteTree(path);
		StoreHandle root = new FilesystemStore(path).resolve();
		var image = dev.zarr.conventions.ome.v0_4.MultiscaleImage.create(root, new MultiscalesEntry(axes(false, true, true), new ArrayList<>()));
		for(int l = 0; l < levels; l++) {
			int f = 1 << l, lw = w / f, lh = h / f;
			var meta = dev.zarr.zarrjava.v2.Array.metadataBuilder().withShape(nc, nz, lh, lw).withChunks(1, 1, 256, 256)
					.withDataType(dev.zarr.zarrjava.v2.DataType.UINT16).withBloscCompressor("lz4", "shuffle", 5).withFillValue(0).build();
			image.createScaleLevel(String.valueOf(l), meta, scale(1, 2.0, 0.325 * f, 0.325 * f));
			Array array = image.openScaleLevel(l);
			for(int c = 0; c < nc; c++) {
				for(int z = 0; z < nz; z++) {
					short[] px = new short[lw * lh];
					for(int y = 0; y < lh; y++)
						for(int x = 0; x < lw; x++)
							px[y * lw + x] = (short)(400 + 3000 * (c + 1) * value(x * f, y * f, c, z, w, h));
					ucar.ma2.Array a = ucar.ma2.Array.factory(DataType.USHORT, new int[]{1, 1, lh, lw}, px);
					array.write(new long[]{c, z, 0, 0}, a, true);
				}
			}
		}
		image.setOmeroMetadata(new OmeroMetadata(List.of(
				new OmeroChannel(true, 1.0, "FF00FF", "linear", false, "Nuclei", new OmeroWindow(0.0, 65535.0, 400.0, 3400.0)),
				new OmeroChannel(true, 1.0, "00FF00", "linear", false, "Actin", new OmeroWindow(0.0, 65535.0, 400.0, 6400.0)),
				new OmeroChannel(true, 1.0, "00A0FF", "linear", false, "Membrane", new OmeroWindow(0.0, 65535.0, 400.0, 9400.0))), null));
	}

	static void omeV05(Path path, int w, int h, int levels) throws Exception {

		deleteTree(path);
		StoreHandle root = new FilesystemStore(path).resolve();
		var image = dev.zarr.conventions.ome.v0_5.MultiscaleImage.create(root, new MultiscalesEntry(axes(false, false, false), new ArrayList<>()));
		for(int l = 0; l < levels; l++) {
			int f = 1 << l, lw = w / f, lh = h / f;
			var meta = dev.zarr.zarrjava.v3.Array.metadataBuilder().withShape(lh, lw).withChunkShape(512, 512)
					.withDataType(dev.zarr.zarrjava.v3.DataType.UINT8).withDimensionNames("y", "x").withCodecs(c -> c.withZstd(3))
					.withFillValue(0).build();
			image.createScaleLevel(String.valueOf(l), meta, scale(0.5 * f, 0.5 * f));
			Array array = image.openScaleLevel(l);
			int band = 1024;
			for(int y0 = 0; y0 < lh; y0 += band) {
				int bh = Math.min(band, lh - y0);
				byte[] px = new byte[lw * bh];
				final int yy0 = y0;
				java.util.stream.IntStream.range(0, bh).parallel().forEach(y -> {
					for(int x = 0; x < lw; x++) {
						double gx = x * f, gy = (yy0 + y) * f;
						/* a grid with labels-like checker, visible at every level */
						boolean line = ((int)gx % 1024) < 8 * f || ((int)gy % 1024) < 8 * f;
						double v = line ? 1.0 : value(gx, gy, (int)(gx / 4096) % 3, (int)(gy / 4096) % 4, w, h);
						px[y * lw + x] = (byte)(30 + 220 * v);
					}
				});
				array.write(new long[]{y0, 0}, ucar.ma2.Array.factory(DataType.UBYTE, new int[]{bh, lw}, px), true);
			}
			System.out.println("v0.5 level " + l + ": " + lw + " x " + lh);
		}
	}

	static void plain(Path path) throws Exception {

		deleteTree(path);
		int nz = 3, h = 300, w = 400;
		var meta = dev.zarr.zarrjava.v2.Array.metadataBuilder().withShape(nz, h, w).withChunks(1, 128, 128)
				.withDataType(dev.zarr.zarrjava.v2.DataType.FLOAT32).withZlibCompressor().withFillValue(0).build();
		Array array = dev.zarr.zarrjava.v2.Array.create(new FilesystemStore(path).resolve(), meta);
		float[] px = new float[nz * h * w];
		for(int z = 0; z < nz; z++)
			for(int y = 0; y < h; y++)
				for(int x = 0; x < w; x++)
					px[(z * h + y) * w + x] = (float)(Math.sin(x / 20.0 + z) * Math.cos(y / 30.0) * 100);
		array.write(new long[]{0, 0, 0}, ucar.ma2.Array.factory(DataType.FLOAT, new int[]{nz, h, w}, px));
	}

	static void deleteTree(Path p) throws Exception {

		if(!Files.exists(p))
			return;
		try(var s = Files.walk(p)) {
			s.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(q -> q.toFile().delete());
		}
	}
}
