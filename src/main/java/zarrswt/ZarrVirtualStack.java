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

import ij.IJ;
import ij.VirtualStack;
import ij.process.ByteProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/**
 * The planes of one level of a Zarr image, read when they are shown. The slices are
 * in ImageJ's hyperstack order (channel, z, time).
 */
public class ZarrVirtualStack extends VirtualStack {

	private final ZarrImage image;
	private final int level, channels, slices, frames, levelSlices;

	public ZarrVirtualStack(ZarrImage image, int level) {

		this(image, level, image.getLevel(level).size(ZarrImage.Z));
	}

	/**
	 * With more slices than the level has planes (a pyramid reduced in z, shown with the planes
	 * of level 0): each slice shows the plane of the level that contains it.
	 */
	public ZarrVirtualStack(ZarrImage image, int level, int slices) {

		super(image.getLevel(level).size(ZarrImage.X), image.getLevel(level).size(ZarrImage.Y));
		this.image = image;
		this.level = level;
		ZarrImage.Level l = image.getLevel(level);
		this.channels = l.size(ZarrImage.C);
		this.levelSlices = l.size(ZarrImage.Z);
		this.slices = Math.max(slices, levelSlices);
		this.frames = l.size(ZarrImage.T);
		setBitDepth(image.getBitDepth());
	}

	public ZarrImage getZarrImage() {

		return image;
	}

	public int getLevel() {

		return level;
	}

	@Override
	public int getSize() {

		return channels * slices * frames;
	}

	@Override
	public ImageProcessor getProcessor(int n) {

		int i = n - 1;
		int c = i % channels;
		int z = (i / channels) % slices;
		int t = i / (channels * slices);
		if(slices != levelSlices)
			z = Math.min(levelSlices - 1, (int)((long)z * levelSlices / slices));
		int w = getWidth(), h = getHeight();
		try {
			Object pixels = image.readPlane(level, t, c, z);
			return processor(pixels, w, h);
		} catch(Exception e) {
			IJ.log("Zarr: " + e);
			return processor(null, w, h);
		}
	}

	static ImageProcessor processor(Object pixels, int w, int h) {

		if(pixels instanceof byte[])
			return new ByteProcessor(w, h, (byte[])pixels);
		if(pixels instanceof short[])
			return new ShortProcessor(w, h, (short[])pixels, null);
		if(pixels instanceof float[])
			return new FloatProcessor(w, h, (float[])pixels);
		if(pixels instanceof double[])
			return new ij.process.DoubleProcessor(w, h, (double[])pixels);
		return new ByteProcessor(w, h);
	}

	@Override
	public Object getPixels(int n) {

		return getProcessor(n).getPixels();
	}

	@Override
	public String getSliceLabel(int n) {

		int i = n - 1;
		int c = i % channels;
		if(channels > 1 && c < image.getChannels().size())
			return image.getChannels().get(c).label;
		return null;
	}

	@Override
	public void deleteSlice(int n) {

		throw new IllegalArgumentException("A Zarr virtual stack can't delete slices");
	}
}
